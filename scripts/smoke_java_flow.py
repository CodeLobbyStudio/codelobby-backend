"""Run the Java lobby happy path against a local backend and its configured Runner."""

import argparse
import concurrent.futures
import json
from pathlib import Path
import urllib.error
import urllib.request
import uuid


def request(base_url, path, expected, *, token=None, body=None, post=False):
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        headers["Content-Type"] = "application/json"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    method = "POST" if post or body is not None else "GET"
    req = urllib.request.Request(base_url + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=75) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    if status not in expected:
        reply = json.loads(raw) if raw else {}
        raise AssertionError(f"{method} {path}: expected {expected}, got {status} {reply.get('code', '')}")
    return status, json.loads(raw) if raw else None


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    args = parser.parse_args()
    base_url = args.base_url.rstrip("/")
    seed = uuid.uuid4().hex
    demo_password = "LocalSmoke123!"

    def new_user(role):
        body = {"email": f"{seed}-{role}@example.test", "password": demo_password}
        request(base_url, "/api/auth/register", (201,), body=body)
        _, response = request(base_url, "/api/auth/login", (200,), body=body)
        return response["accessToken"]

    host = new_user("host")
    candidates = {new_user(role): f"{seed}-{role}" for role in ("participant", "waiting")}
    fixture = Path(__file__).resolve().parents[1] / "docs/examples/create-java-task.json"
    task_body = json.loads(fixture.read_text())
    task_ids = [
        request(base_url, "/api/tasks", (201,), token=host,
                body={**task_body, "title": f"{task_body['title']} {number}"})[1]["id"]
        for number in range(1, 4)
    ]
    task_id, second_task_id, _ = task_ids

    _, lobby = request(base_url, "/api/lobbies", (201,), token=host, body={
        "name": "Java flow smoke test", "taskIds": task_ids, "allowedLanguages": ["JAVA"],
        "maxParticipants": 2, "durationMinutes": 5,
    })
    lobby_path = f"/api/lobbies/{lobby['id']}"
    task_path = f"{lobby_path}/tasks/{task_id}"
    workspace_path = task_path + "/workspace?language=JAVA"
    join_body = {"code": " " + lobby["joinCode"].lower() + " "}

    def join(token):
        status, response = request(base_url, "/api/lobbies/join", (200, 409), token=token, body=join_body)
        return token, status, response

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        joins = list(executor.map(join, candidates))

    require(sorted(status for _, status, _ in joins) == [200, 409], "One participant must win the last seat")
    participant, _, joined = next(result for result in joins if result[1] == 200)
    outside, _, rejected = next(result for result in joins if result[1] == 409)
    require(joined["role"] == "PARTICIPANT" and rejected["code"] == "LOBBY_FULL", "Unexpected join response")
    require("participantProgress" not in joined, "Participant responses must omit private progress and email IDs")
    require(join(participant)[1] == 200, "Repeating join must succeed")
    request(base_url, workspace_path, (409,), token=participant, post=True)
    request(base_url, lobby_path + "/start", (403,), token=participant, post=True)
    _, started = request(base_url, lobby_path + "/start", (200,), token=host, post=True)
    require(started["status"] == "ACTIVE" and len(started["members"]) == 2, "Invalid active lobby state")
    require(started["startedAt"] and started["endsAt"], "Session timestamps must be returned")
    request(base_url, workspace_path, (403,), token=outside, post=True)
    require(started["participantProgress"] == [{
        "userId": next(member["userId"] for member in joined["members"] if member["role"] == "PARTICIPANT"),
        "emailId": candidates[participant],
        "tasks": {},
    }], "The host must see the email ID and initially empty progress")

    def progress():
        _, details = request(base_url, lobby_path, (200,), token=host)
        return details["participantProgress"][0]["tasks"]

    request(base_url, workspace_path, (200,), token=participant)
    request(base_url, workspace_path, (200,), token=host, post=True)
    require(progress() == {}, "Read-only requests and the host must not change participant progress")
    _, workspace = request(base_url, workspace_path, (200,), token=participant, post=True)
    request(base_url, workspace_path, (200,), token=participant, post=True)
    request(base_url, f"{lobby_path}/tasks/{second_task_id}/workspace", (200,), token=participant, post=True)
    require(progress() == {str(task_id): "OPENED", str(second_task_id): "OPENED"},
            "The host must see each opened task without changing unopened tasks")
    require(all(file["type"] in {"EDITABLE", "READ_ONLY"} for file in workspace["files"]),
            "The workspace must contain only editable and read-only sources")
    require(workspace["publicTests"] == [{"testId": "public-1"}], "Missing public test metadata")
    require(workspace["canSubmit"], "The participant must be able to submit an active task")

    solution = [{"path": "src/Solution.java", "content": (
        "public class Solution { public static int countVowels(String text) { "
        "return Helpers.count(text); } }"
    )}]

    def payload(files):
        return {"taskVersionId": workspace["taskVersionId"], "language": "JAVA", "files": files}

    def run(files, expected):
        _, response = request(base_url, task_path + "/run", (200,), token=participant, body=payload(files))
        result = response["result"]
        require(result["status"] == expected, f"Expected {expected}, got {result['status']}")
        require(result["testResults"][0]["testId"] == "public-1", "Unexpected result test IDs")

    run([], "WRONG_ANSWER")
    run(solution, "ACCEPTED")
    run([{"path": "src/Solution.java", "content": "public class Solution { broken }"}],
        "COMPILATION_ERROR")

    submission_path = task_path + "/submission"
    archive = lobby_path + "/submissions"
    request(base_url, archive, (409,), token=host)
    request(base_url, submission_path, (403,), token=host, body=payload(solution))
    request(base_url, submission_path, (400,), token=participant, body=payload([]))

    def submit(_):
        return request(base_url, submission_path, (201, 409, 429), token=participant, body=payload(solution))

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        submissions = dict(executor.map(submit, range(2)))

    require(len(submissions) == 2 and 201 in submissions, "Exactly one concurrent submission must succeed")
    rejected = next(status for status in submissions if status != 201)
    expected_error = {409: "TASK_ALREADY_SUBMITTED", 429: "RATE_LIMIT_EXCEEDED"}[rejected]
    require(submissions[rejected]["code"] == expected_error, "Unexpected concurrent submission rejection")
    _, repeated = request(base_url, submission_path, (409,), token=participant, body=payload(solution))
    require(repeated["code"] == "TASK_ALREADY_SUBMITTED", "Submitting twice must be blocked")
    _, locked = request(base_url, workspace_path, (409,), token=participant, post=True)
    require(locked["code"] == "TASK_ALREADY_SUBMITTED", "Opening a submitted task must be blocked")
    _, blocked_run = request(base_url, task_path + "/run", (409,), token=participant, body=payload(solution))
    require(blocked_run["code"] == "TASK_ALREADY_SUBMITTED", "Running a submitted task must be blocked")
    _, participant_lobby = request(base_url, lobby_path, (200,), token=participant)
    require(participant_lobby["tasks"][0]["submitted"], "Lobby must return the participant's submitted state")
    require("participantProgress" not in participant_lobby, "Participant must not see the host's progress table")

    _, finished = request(base_url, lobby_path + "/finish", (200,), token=host, post=True)
    require(finished["status"] == "FINISHED", "Host must be able to finish the session")
    require(finished["participantProgress"][0]["tasks"] == {
        str(task_id): "SUBMITTED", str(second_task_id): "OPENED",
    }, "The host must still see submitted, opened and unopened tasks after finish")
    request(base_url, task_path + "/workspace", (409,), token=participant)
    request(base_url, archive, (403,), token=participant)
    _, entries = request(base_url, archive, (200,), token=host)
    require(len(entries) == 1 and entries[0]["taskId"] == task_id, "Archive must list exactly one submission")
    saved_path = f"{archive}/{entries[0]['id']}"
    request(base_url, saved_path, (403,), token=participant)
    _, saved_files = request(base_url, saved_path, (200,), token=host)
    require(saved_files == solution, "Host must be able to read the submitted code")

    review_path = saved_path + "/review"
    evaluation_path = saved_path + "/evaluation"
    request(base_url, review_path, (403,), token=participant)
    request(base_url, evaluation_path, (403,), token=participant, post=True)
    _, before = request(base_url, review_path, (200,), token=host)
    require(before == {"files": solution, "publicEvaluation": None},
            "Existing submissions must be reviewable before they are graded")
    _, grading = request(base_url, evaluation_path, (200,), token=host, post=True)
    require(grading["status"] == "ACCEPTED" and grading["passedTests"] == grading["totalTests"] == 1,
            "Public grading must run the exact submitted code")
    require(isinstance(grading["sandboxCpuTimeMs"], (int, float)) and grading["sandboxCpuTimeMs"] >= 0,
            "A successful run must report measured CPU time")
    _, reviewed = request(base_url, review_path, (200,), token=host)
    require(reviewed == {"files": solution, "publicEvaluation": grading},
            "Review must preserve the saved code and measured result")
    _, cached = request(base_url, evaluation_path, (200,), token=host, post=True)
    require(cached == grading, "Repeating a completed evaluation must return the saved result")
    print(f"Java lobby {lobby['id']}: session, Run outcomes, host progress, submission and archive review passed")


if __name__ == "__main__":
    main()

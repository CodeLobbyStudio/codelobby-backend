"""Run four authenticated Java participants concurrently against a local CodeLobby stack."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
from pathlib import Path
import secrets
from threading import Barrier
import time
import uuid

from smoke_java_flow import request, require


FIXTURE = Path(__file__).resolve().parents[1] / "docs/examples/shortest-subarray"
VARIANTS = [
    ("Anna", "array-deque", "ACCEPTED"),
    ("Bartek", "collections-deque", "ACCEPTED"),
    ("Celina", "wrong-sliding-window", "WRONG_ANSWER"),
    ("Dawid", "too-slow", "TIME_LIMIT_EXCEEDED"),
]


def build_task():
    roles = {
        "src/Solution.java": "EDITABLE",
        "src/InputGuide.java": "READ_ONLY",
        "src/example/ExampleData.java": "READ_ONLY",
        "tests/PublicTests.java": "VISIBLE_TEST",
        "tests/HiddenTests.java": "HIDDEN_TEST",
    }
    return {
        "title": "Najkrótszy fragment tablicy — 48 testów",
        "description": (FIXTURE / "statement.txt").read_text(encoding="utf-8-sig"),
        "difficulty": "HARD",
        "languages": [{
            "language": "JAVA",
            "files": [{"path": path, "type": role,
                       "content": (FIXTURE / "starter" / path).read_text(encoding="utf-8-sig")}
                      for path, role in roles.items()],
            "javaPublicTests": {"method": {'className': 'Solution', 'methodName': 'shortestSubarray', 'parameterTypes': ['int[]', 'long'], 'returnType': 'int'}, "mainClass": "PublicTests", "testIds": [f"public-{i:02}" for i in range(1, 9)]},
            "javaHiddenTests": {"method": {'className': 'Solution', 'methodName': 'shortestSubarray', 'parameterTypes': ['int[]', 'long'], 'returnType': 'int'}, "mainClass": "HiddenTests", "testIds": [f"hidden-{i:02}" for i in range(1, 41)]},
        }],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--session-file", type=Path, help="Private local demo credentials; do not share this file")
    parser.add_argument("--task-json", type=Path)
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    started = time.monotonic()
    report = {"startedAt": datetime.now(timezone.utc).isoformat(), "checks": [], "events": []}

    def check(name, condition=True):
        require(condition, name)
        report["checks"].append(name)
        print("PASS " + name, flush=True)

    def save():
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    def api(path, expected=(200,), *, token=None, body=None, post=False):
        return request(base, path, expected, token=token, body=body, post=post)[1]

    task_body = build_task()
    if args.task_json:
        args.task_json.parent.mkdir(parents=True, exist_ok=True)
        args.task_json.write_text(json.dumps(task_body, ensure_ascii=False, indent=2), encoding="utf-8")
    seed = uuid.uuid4().hex[:10]
    password = secrets.token_urlsafe(18)

    def account(label):
        credentials = {"email": f"demo-{seed}-{label.lower()}@example.test", "password": password}
        api("/api/auth/register", (201,), body=credentials)
        login = api("/api/auth/login", body=credentials)
        profile = api("/api/users/me", token=login["accessToken"])
        return {"label": label, **credentials, "token": login["accessToken"], "id": profile["id"]}

    host = account("Prowadzacy")
    students = [account(label) for label, _, _ in VARIANTS]
    outsider = account("Obserwator")
    if args.session_file:
        args.session_file.parent.mkdir(parents=True, exist_ok=True)
        args.session_file.write_text(json.dumps({"host": host, "students": students, "outsider": outsider},
                                               ensure_ascii=False, indent=2), encoding="utf-8")
    api("/api/users/me", (401,))
    api("/api/auth/login", (401,), body={"email": host["email"], "password": "incorrect-password"})
    check("authentication and rejected invalid credentials")

    task_id = api("/api/tasks", (201,), token=host["token"], body=task_body)["id"]
    report["taskId"] = task_id
    task_details = api(f"/api/tasks/{task_id}", token=host["token"])
    check("custom task difficulty and statement", task_details["difficulty"] == "HARD")
    api(f"/api/tasks/{task_id}/edit", (403,), token=students[0]["token"])
    own = api("/api/tasks/mine", token=host["token"])
    check("author catalog contains the new task", any(task["id"] == task_id for task in own["content"]))

    lobby = api("/api/lobbies", (201,), token=host["token"], body={
        "name": "Próba równoległa — 4 uczestników / 48 testów", "taskIds": [task_id],
        "allowedLanguages": ["JAVA"], "maxParticipants": 5, "durationMinutes": 30,
    })
    report["lobbyId"] = lobby["id"]
    path = f"/api/lobbies/{lobby['id']}"
    task_path = f"{path}/tasks/{task_id}"
    for student in students:
        joined = api("/api/lobbies/join", token=student["token"], body={"code": lobby["joinCode"].lower()})
        require("participantProgress" not in joined, "Private participant progress leaked")
    api("/api/lobbies/join", (409,), token=outsider["token"], body={"code": lobby["joinCode"]})
    api(path, (403,), token=outsider["token"])
    api(task_path + "/workspace", (409,), token=students[0]["token"], post=True)
    api(path + "/start", (403,), token=students[0]["token"], post=True)
    api(path + "/start", token=host["token"], post=True)
    check("capacity, membership, start permissions and session lifecycle")

    for student, (_, variant, _) in zip(students, VARIANTS):
        workspace = api(task_path + "/workspace", token=student["token"], post=True)
        require(len(workspace["publicTests"]) == 8, "Missing public cases")
        require(all(file["type"] in ("EDITABLE", "READ_ONLY") for file in workspace["files"]), "Test sources leaked")
        student["snapshot"] = {
            "taskVersionId": workspace["taskVersionId"], "language": "JAVA",
            "files": [{"path": "src/Solution.java", "content": (FIXTURE / "solutions" / variant / "Solution.java").read_text(encoding="utf-8-sig")}],
        }
    progress = api(path, token=host["token"])["participantProgress"]
    check("host sees four opened workspaces", all(row["tasks"].get(str(task_id)) == "OPENED" for row in progress))
    first = students[0]
    api(task_path + "/run", (400,), token=first["token"], body={**first["snapshot"],
        "files": [{"path": "tests/HiddenTests.java", "content": "override"}]})
    api(task_path + "/run", (409,), token=first["token"], body={**first["snapshot"], "taskVersionId": "stale"})
    compile_error = api(task_path + "/run", token=first["token"], body={**first["snapshot"],
        "files": [{"path": "src/Solution.java", "content": "public class Solution { syntax error }"}]})
    check("source authority, version validation and compilation errors", compile_error["result"]["status"] == "COMPILATION_ERROR")

    def simultaneous(operation):
        barrier = Barrier(4)
        def execute(index):
            student = students[index]
            barrier.wait(timeout=10)
            begin = time.monotonic()
            response = api(task_path + "/" + operation, (201,) if operation == "submission" else (200,),
                           token=student["token"], body=student["snapshot"])
            return {"participant": student["label"], "dispatchSeconds": begin - started,
                    "elapsedMs": round((time.monotonic() - begin) * 1000, 2), "response": response}
        with ThreadPoolExecutor(max_workers=4) as pool:
            outcomes = list(pool.map(execute, range(4)))
        spread = (max(row["dispatchSeconds"] for row in outcomes) - min(row["dispatchSeconds"] for row in outcomes)) * 1000
        report[operation + "DispatchSpreadMs"] = round(spread, 3)
        return outcomes

    runs = simultaneous("run")
    report["runs"] = runs
    for row, (_, _, expected) in zip(runs, VARIANTS):
        check("concurrent Run " + row["participant"] + ": " + expected, row["response"]["result"]["status"] == expected)
    submitted = simultaneous("submission")
    report["submissions"] = [{key: value for key, value in row.items() if key != "response"}
                             | {"submissionId": row["response"]["id"]} for row in submitted]
    check("four concurrent durable submissions")
    save()

    remaining = set(range(4))
    final = {}
    last_state = {}
    deadline = time.monotonic() + 300
    while remaining:
        for index in list(remaining):
            submission_id = submitted[index]["response"]["id"]
            grade = api(f"{path}/submissions/{submission_id}/grading", token=students[index]["token"])
            if grade["state"] != last_state.get(index):
                event = {"participant": students[index]["label"], "state": grade["state"],
                         "elapsedMs": round((time.monotonic() - started) * 1000)}
                report["events"].append(event)
                print(json.dumps(event), flush=True)
                last_state[index] = grade["state"]
                save()
            if grade["state"] in ("FINISHED", "FAILED"):
                require(grade["state"] == "FINISHED", f"Infrastructure failure: {grade.get('error')}")
                require(grade["result"]["status"] == VARIANTS[index][2], "Incorrect final verdict")
                require(grade["result"]["publicTests"]["total"] == 8 and grade["result"]["hiddenTests"]["total"] == 40,
                        "Incomplete suite counts")
                if VARIANTS[index][2] == "ACCEPTED":
                    require(grade["result"]["publicTests"]["passed"] == 8 and grade["result"]["hiddenTests"]["passed"] == 40,
                            "Accepted solution did not pass all 48 cases")
                    require(grade["result"]["benchmark"]["state"] == "SUCCEEDED", "Missing accepted benchmark")
                final[students[index]["label"]] = grade
                remaining.remove(index)
        require(time.monotonic() < deadline, "Timed out waiting for final grades")
        if remaining:
            time.sleep(1)
    report["grades"] = final
    save()
    check("four final grades, 48 cases and accepted benchmarks")

    for index, student in enumerate(students):
        submission_id = submitted[index]["response"]["id"]
        api(task_path + "/submission", (409,), token=student["token"], body=student["snapshot"])
        api(task_path + "/workspace", (409,), token=student["token"])
        api(f"{path}/submissions/{submission_id}/grading", (403,), token=students[(index + 1) % 4]["token"])
    api(path + "/submissions", (409,), token=host["token"])
    api(path + "/finish", (403,), token=first["token"], post=True)
    api(path + "/finish", token=host["token"], post=True)
    archive = api(path + "/submissions", token=host["token"])
    check("immutable submission, grade ownership, finish permissions and four archived solutions", len(archive) == 4)
    for index, student in enumerate(students):
        submission_id = submitted[index]["response"]["id"]
        review = api(f"{path}/submissions/{submission_id}/review", token=host["token"])
        require(review["files"] == student["snapshot"]["files"], "Archived source changed")
    first_id = submitted[0]["response"]["id"]
    public = api(f"{path}/submissions/{first_id}/evaluation", token=host["token"], post=True)
    cached = api(f"{path}/submissions/{first_id}/evaluation", token=host["token"], post=True)
    check("on-demand public review and cached result", public == cached and public["passedTests"] == 8)
    report["elapsedMs"] = round((time.monotonic() - started) * 1000)
    report["status"] = "PASSED"
    save()
    print(f"PASSED: lobby {lobby['id']}, four participants, 48 cases, {len(report['checks'])} checks", flush=True)


if __name__ == "__main__":
    main()

"""Exercise the durable backend Submit flow against a real Runner/Judge0 instance."""

import argparse
import json
import time
import uuid

from smoke_java_flow import request, require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")
    seed = uuid.uuid4().hex

    def account(role):
        credentials = {"email": f"{seed}-{role}@example.test", "password": "SubmitSmoke123!"}
        request(base, "/api/auth/register", (201,), body=credentials)
        return request(base, "/api/auth/login", (200,), body=credentials)[1]["accessToken"]

    host = account("host")
    students = [account(str(index)) for index in range(4)]

    def test_source(name, test_id, text, expected):
        return f'''import java.nio.file.*;
public class {name} {{
    public static void main(String[] args) throws Exception {{
        int actual = Solution.countVowels("{text}");
        String status = actual == {expected} ? "ACCEPTED" : "WRONG_ANSWER";
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")),
            "{{\\"testId\\":\\"{test_id}\\",\\"status\\":\\"" + status
            + "\\",\\"actualOutput\\":" + actual + "}}\\n");
    }}
}}'''

    starter = "public class Solution { public static int countVowels(String text) { return 0; } }"
    correct = starter.replace("return 0;", "return Helpers.count(text);")
    body = {
        "title": "Submit integration check", "description": "Count lowercase vowels", "difficulty": "EASY",
        "languages": [{"language": "JAVA", "javaPublicTests": {"mainClass": "PublicTests", "testIds": ["public-1"]},
                       "javaHiddenTests": {"mainClass": "HiddenTests", "testIds": ["hidden-1"]}, "files": [
            {"path": "src/Solution.java", "type": "EDITABLE", "content": starter},
            {"path": "src/Helpers.java", "type": "READ_ONLY", "content": '''public class Helpers {
                public static int count(String text) { int n = 0;
                    for (char c : text.toCharArray()) if ("aeiou".indexOf(c) >= 0) n++; return n; }
            }'''},
            {"path": "tests/PublicTests.java", "type": "VISIBLE_TEST",
             "content": test_source("PublicTests", "public-1", "codelobby", 3)},
            {"path": "tests/HiddenTests.java", "type": "HIDDEN_TEST",
             "content": "// HIDDEN_SOURCE_MUST_NOT_LEAK\n" + test_source("HiddenTests", "hidden-1", "aeiou", 5)},
        ]}],
    }
    task = request(base, "/api/tasks", (201,), token=host, body=body)[1]["id"]
    lobby = request(base, "/api/lobbies", (201,), token=host, body={
        "name": "Real Submit smoke", "taskIds": [task], "allowedLanguages": ["JAVA"],
        "maxParticipants": 6, "durationMinutes": 15,
    })[1]
    path = f"/api/lobbies/{lobby['id']}"
    for student in students:
        request(base, "/api/lobbies/join", (200,), token=student, body={"code": lobby["joinCode"]})
    request(base, path + "/start", (200,), token=host, post=True)
    task_path = f"{path}/tasks/{task}"
    workspaces = [request(base, task_path + "/workspace", (200,), token=student, post=True)[1] for student in students]
    require("HIDDEN_SOURCE_MUST_NOT_LEAK" not in json.dumps(workspaces), "Workspace leaked test source")

    def snapshot(index, code):
        return {"taskVersionId": workspaces[index]["taskVersionId"], "language": "JAVA",
                "files": [{"path": "src/Solution.java", "content": code}]}

    for code, verdict in [(starter, "WRONG_ANSWER"), (correct, "ACCEPTED")]:
        run = request(base, task_path + "/run", (200,), token=students[0], body=snapshot(0, code))[1]
        require(run["result"]["status"] == verdict, "Public Run returned an incorrect verdict")
        require(run["result"]["totalTests"] == 1, "Public Run included hidden cases")
    print("Run: WRONG_ANSWER -> ACCEPTED", flush=True)

    cases = [("wrong", starter, "WRONG_ANSWER", 0, 0),
             ("public-only", starter.replace("return 0;", "return 3;"), "WRONG_ANSWER", 1, 0),
             ("accepted", correct, "ACCEPTED", 1, 1),
             ("compilation", "public class Solution { syntax error }", "COMPILATION_ERROR", 0, 0)]
    outcomes = []
    for index, (name, code, verdict, public, hidden) in enumerate(cases):
        student = students[index]
        submitted = request(base, task_path + "/submission", (201,), token=student, body=snapshot(index, code))[1]
        review_path = f"{path}/submissions/{submitted['id']}"
        request(base, task_path + "/submission", (409,), token=student, body=snapshot(index, code))
        request(base, review_path + "/grading", (403,), token=students[(index + 1) % 4])
        deadline = time.monotonic() + 240
        while True:
            grade = request(base, review_path + "/grading", (200,), token=student)[1]
            if grade["state"] in ("FINISHED", "FAILED"):
                break
            require(time.monotonic() < deadline, "Timed out waiting for durable grade")
            time.sleep(1)
        require(grade["state"] == "FINISHED", f"{name}: {grade.get('error')}")
        result = grade["result"]
        require(result["status"] == verdict, f"{name}: incorrect verdict {result['status']}")
        require(result["publicTests"]["passed"] == public, f"{name}: public count mismatch")
        require(result["hiddenTests"]["passed"] == hidden, f"{name}: hidden count mismatch")
        require("HIDDEN_SOURCE_MUST_NOT_LEAK" not in json.dumps(grade), "Grade leaked source")
        if verdict == "ACCEPTED":
            require(result["benchmark"]["state"] == "SUCCEEDED", "Accepted benchmark did not complete")
            require(result["benchmark"]["runtimeMs"] >= 0, "Missing measured runtime")
        outcomes.append({"case": name, "submissionId": submitted["id"], **grade})
        print(f"Submit {name}: {verdict} (public {public}/1, hidden {hidden}/1)", flush=True)

    request(base, path + "/finish", (200,), token=host, post=True)
    require(len(request(base, path + "/submissions", (200,), token=host)[1]) == 4, "Missing archived submissions")
    for outcome in outcomes:
        review_path = f"{path}/submissions/{outcome['submissionId']}"
        require(request(base, review_path + "/grading", (200,), token=host)[1]["result"] == outcome["result"],
                "Host archive differs from the persisted grade")
    print(json.dumps({"lobbyId": lobby["id"], "outcomes": outcomes}, indent=2))


if __name__ == "__main__":
    main()

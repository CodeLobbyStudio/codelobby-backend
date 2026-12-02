"""Bounded defensive probes against a local CodeLobby installation with real Judge0.

Creates disposable users, one task and one lobby. Never tests external hosts or reads secrets.
"""

import argparse
import concurrent.futures
import http.client
import json
from pathlib import Path
import time
import uuid

from smoke_java_flow import request, require


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--sandbox-db-ip", required=True, help="Address of this local test stack's PostgreSQL container")
    args = parser.parse_args()
    base = "http://127.0.0.1:8080"
    seed = uuid.uuid4().hex
    checks = []

    def passed(name, **details):
        checks.append({"check": name, **details})
        print("PASS " + name, flush=True)

    def account(role):
        credentials = {"email": f"{seed}-{role}@example.test", "password": "AuditControl123!"}
        request(base, "/api/auth/register", (201,), body=credentials)
        return request(base, "/api/auth/login", (200,), body=credentials)[1]["accessToken"]

    host, student, other, outsider = [account(role) for role in ("host", "student", "other", "outsider")]
    unknown = seed + "-missing@example.test"
    for _ in range(10):
        request(base, "/api/auth/login", (401,), body={"email": unknown, "password": "wrong"})
    request(base, "/api/auth/%6cogin", (429,), body={"email": " " + unknown.upper() + " ", "password": "wrong"})
    passed("login throttling survives account normalization and encoded URL")

    connection = http.client.HTTPConnection("127.0.0.1", 8080, timeout=10)
    connection.request("POST", "/api/auth/login", body=iter([b"x" * 17000]),
                       headers={"Content-Type": "application/json"}, encode_chunked=True)
    response = connection.getresponse()
    require(response.status == 413, "Chunked authentication body was not bounded")
    response.read()
    connection.close()
    passed("chunked oversized authentication request rejected before JSON parsing")

    task_body = json.loads((Path(__file__).resolve().parents[1] / "docs/examples/create-java-task.json")
                           .read_text(encoding="utf-8"))
    request(base, "/api/tasks", (400,), token=host, body={**task_body, "title": "x" * 201})
    request(base, "/api/tasks", (400,), token=host, body={**task_body, "description": "x" * 20001})
    hidden_marker = "hidden-audit-" + seed
    java = task_body["languages"][0]
    java["javaHiddenTests"]["testIds"] = [hidden_marker]
    for file in java["files"]:
        if file["type"] == "HIDDEN_TEST":
            file["content"] = "// " + hidden_marker + "\n" + file["content"].replace("hidden-1", hidden_marker)
    task = request(base, "/api/tasks", (201,), token=host, body=task_body)[1]["id"]
    request(base, f"/api/tasks/{task}/edit", (403,), token=outsider)
    request(base, f"/api/tasks/{task}", (403,), token=outsider)
    request(base, "/api/lobbies", (400,), token=host, body={"name": "Too many snapshots",
            "taskIds": list(range(1, 22)), "allowedLanguages": ["JAVA"], "maxParticipants": 4, "durationMinutes": 5})
    passed("task metadata, snapshot count and author-only source access")

    lobby = request(base, "/api/lobbies", (201,), token=host, body={"name": "Local defensive audit",
        "taskIds": [task], "allowedLanguages": ["JAVA"], "maxParticipants": 4, "durationMinutes": 15})[1]
    path = f"/api/lobbies/{lobby['id']}"
    for token in (student, other):
        request(base, "/api/lobbies/join", (200,), token=token, body={"code": lobby["joinCode"]})
    request(base, path + "/start", (403,), token=student, post=True)
    request(base, path + "/start", (200,), token=host, post=True)
    request(base, path, (403,), token=outsider)
    task_path = f"{path}/tasks/{task}"
    request(base, task_path + "/workspace", (403,), token=outsider)
    workspace = request(base, task_path + "/workspace", (200,), token=student, post=True)[1]
    require(hidden_marker not in json.dumps(workspace), "Hidden source leaked")
    require(all(file["type"] in ("EDITABLE", "READ_ONLY") for file in workspace["files"]), "Test source in workspace")
    passed("lobby membership, host actions and hidden source separation")

    def snapshot(code, extra=None):
        return {"taskVersionId": workspace["taskVersionId"], "language": "JAVA",
                "files": [{"path": "src/Solution.java", "content": code}], **(extra or {})}

    correct = "public class Solution { public static int countVowels(String text) { return Helpers.count(text); } }"
    wrong = correct.replace("Helpers.count(text)", "0")
    for bad_path in ("src/Helpers.java", "tests/PublicTests.java", "../escape.java"):
        request(base, task_path + "/run", (400,), token=student,
                body=snapshot(wrong, {"files": [{"path": bad_path, "content": wrong}]}))
    polluted = snapshot(wrong, {"limits": {"cpuTimeMs": 99999999}, "userId": 1,
                               "result": {"status": "ACCEPTED"}, "testSuites": []})
    status, reply = request(base, task_path + "/run", (200, 400), token=student, body=polluted)
    require(status == 400 or reply["result"]["status"] == "WRONG_ANSWER", "Client overrode grading authority")
    passed("immutable helpers, test roles, path traversal and client-supplied verdicts")

    slow = correct.replace("return Helpers.count(text);", "while (true) { }")
    result = request(base, task_path + "/run", (200,), token=student, body=snapshot(slow))[1]["result"]
    require(result["status"] == "TIME_LIMIT_EXCEEDED", "Unbounded participant CPU was not stopped")
    passed("infinite loop gets time limit", verdict=result["status"])

    noisy = correct.replace("return Helpers.count(text);",
                            'for (int i=0;i<800;i++) System.out.print("x".repeat(8192)); return 0;')
    result = request(base, task_path + "/run", (200,), token=student, body=snapshot(noisy))[1]["result"]
    require(result["status"] != "ACCEPTED", "Noisy wrong solution was accepted")
    passed("large stdout stays within grading failure path", verdict=result["status"])

    probe = '''import java.nio.file.*;
import java.net.*;
public class Solution {
    public static int countVowels(String text) throws Exception {
        for (String key : new String[]{"CODELOBBY_INTERNAL_KEY", "CODELOBBY_ARTIFACT_KEY", "POSTGRES_PASSWORD", "REDIS_PASSWORD"})
            if (System.getenv(key) != null) throw new IllegalStateException("Secret exposed");
        for (String file : new String[]{"/judge0.conf", "/var/run/docker.sock"})
            if (Files.isReadable(Path.of(file))) throw new IllegalStateException("Host file exposed");
        try (var files = Files.walk(Path.of("."),8)) {
            if (files.anyMatch(p -> p.getFileName().toString().matches("(PublicTests|HiddenTests).*")))
                throw new IllegalStateException("Host tests exposed");
        }
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("LOCAL_DB_IP",5432),250);
            throw new IllegalStateException("Sandbox reached database network");
        } catch (java.io.IOException blocked) { }
        return Helpers.count(text);
    }
}'''.replace("LOCAL_DB_IP", args.sandbox_db_ip)
    result = request(base, task_path + "/run", (200,), token=student, body=snapshot(probe))[1]["result"]
    require(result["status"] == "ACCEPTED", "Sandbox isolation probe failed")
    passed("sandbox cannot read service secrets, host tests, Docker socket or contact stack database")

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        pending = pool.submit(request, base, task_path + "/run", (200,), token=student, body=snapshot(correct))
        time.sleep(0.5)
        request(base, task_path + "/run", (429,), token=student, body=snapshot(correct))
        request(base, task_path + "/%72un", (429,), token=student, body=snapshot(correct))
        another = pool.submit(request, base, task_path + "/run", (200,), token=other, body=snapshot(correct))
        require(pending.result()[1]["result"]["status"] == "ACCEPTED", "Control Run failed")
        require(another.result()[1]["result"]["status"] == "ACCEPTED", "Another user was blocked by the first user's limit")
    passed("one running job per user, encoded URLs cannot bypass, another user can run")

    # The public method works. Only the hidden execution attempts to forge an old-style report.
    forged_hidden = '''import java.nio.file.*;
public class Solution {
    public static int countVowels(String text) throws Exception {
        if (text.equals("codelobby")) return 3;
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")),
                "{\\\"testId\\\":\\\"forged\\\",\\\"status\\\":\\\"ACCEPTED\\\"}\\n");
        Runtime.getRuntime().halt(0);
        return 0;
    }
}'''
    for token, name, code, expected, public, hidden in (
            (other, "forged-hidden-report", forged_hidden, "EXECUTION_ERROR", 1, 0),
            (student, "correct-control", correct, "ACCEPTED", 1, 1)):
        submission = request(base, task_path + "/submission", (201,), token=token, body=snapshot(code))[1]
        grade_path = f"{path}/submissions/{submission['id']}/grading"
        request(base, grade_path, (403,), token=outsider)
        request(base, grade_path, (403,), token=student if token == other else other)
        deadline = time.monotonic() + 240
        while True:
            grade = request(base, grade_path, (200,), token=token)[1]
            if grade["state"] in ("FINISHED", "FAILED"):
                break
            require(time.monotonic() < deadline, "Timed out waiting for final grade")
            time.sleep(1)
        require(grade["state"] == "FINISHED", "Grading infrastructure failed")
        result = grade["result"]
        require(result["status"] == expected, f"{name}: incorrect verdict")
        require(result["publicTests"]["passed"] == public and result["hiddenTests"]["passed"] == hidden,
                f"{name}: incorrect counts")
        require(hidden_marker not in json.dumps(grade), "Hidden marker leaked into participant grade")
        request(base, task_path + "/run", (409,), token=token, body=snapshot(correct))
        passed(name, verdict=result["status"], publicTests=result["publicTests"], hiddenTests=result["hiddenTests"])
    request(base, path + "/finish", (403,), token=student, post=True)
    request(base, path + "/finish", (200,), token=host, post=True)
    request(base, path + "/submissions", (403,), token=student)
    require(len(request(base, path + "/submissions", (200,), token=host)[1]) == 2, "Host archive incomplete")
    passed("final submission lock, grade ownership and host-only archive")
    args.output.write_text(json.dumps({"status": "PASSED", "lobbyId": lobby["id"], "checks": checks}, indent=2) + "\n",
                           encoding="utf-8")
    print(f"PASSED {len(checks)} defensive security checks", flush=True)


if __name__ == "__main__":
    main()

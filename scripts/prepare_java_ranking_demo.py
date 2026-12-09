"""Create a Java lobby with isolated test cases for a browser ranking demo."""

import argparse
import json
from getpass import getpass
from pathlib import Path

from smoke_java_flow import request, require


FIXTURE = Path(__file__).resolve().parents[1] / "docs/examples/create-java-task.json"


def create_demo(base_url, email, password):
    _, session = request(base_url, "/api/auth/login", (200,), body={"email": email, "password": password})
    token = session["accessToken"]
    _, task = request(base_url, "/api/tasks", (201,), token=token, body=json.loads(FIXTURE.read_bytes()))
    _, lobby = request(base_url, "/api/lobbies", (201,), token=token, body={
        "name": "Demo rankingu Java",
        "taskIds": [task["id"]],
        "allowedLanguages": ["JAVA"],
        "maxParticipants": 4,
        "durationMinutes": 20,
    })
    _, rankings = request(base_url, f"/api/lobbies/{lobby['id']}/speed-rankings", (200,), token=token)
    require(any(row["taskId"] == task["id"] and row["status"] == "UNCONFIGURED" for row in rankings),
            "The backend did not expose a ranking. Check CODELOBBY_SPEED_RANKING_RUNNER_URL.")
    return lobby["id"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("email", help="Email of an existing local CodeLobby account")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--web-url", default="http://localhost:5173")
    args = parser.parse_args()
    lobby_id = create_demo(args.base_url.rstrip("/"), args.email, getpass("CodeLobby password: "))
    print(f"{args.web_url.rstrip('/')}/lobbies/{lobby_id}")


if __name__ == "__main__":
    main()

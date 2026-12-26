# Backend integration and remaining work

## Current contract

The integrated flow supports Java task creation, official catalog search, configured
lobbies, authenticated joining, host start/finish, source snapshots, public Run and
one final Submit per participant/task. The backend persists the complete editable
solution and evaluation request, then reconciles the asynchronous Runner result.
Public and hidden suites contribute separate counters; hidden source and individual
hidden-case details are never exposed to participants. Hosts can review saved
solutions after the session.

Workspace responses contain EDITABLE/READ_ONLY files and public test IDs. Both
VISIBLE_TEST and HIDDEN_TEST source files stay on the services. The task author
can read their own original files through the separate author-only edit endpoint.
A lobby is created with 2–20 members including the host and 5–120 minutes; the host may add
time to a running session, up to 240 minutes in all. The join code also works while the
session runs, as long as there is a free seat.

Java is the only language supported through Run and Submit. The data model and
lobby validation support independent language variants; available Judge0 compilers
alone do not add C++ or Python to the application integration.

See [session API](JAVA_LOBBY_FLOW.md), [Submit API](JAVA_SUBMIT.md) and the
[48-case fixture](examples/shortest-subarray/README.md).

## Verification

`mvnw clean verify` runs isolated PostgreSQL 17/Testcontainers tests, including JWT
filters, Flyway migrations, catalog access, file boundaries, atomic lobby creation,
concurrent joins/submissions, immutable snapshots, grading recovery and redaction.
These tests never execute submitted programs on the backend.

With the real local Runner and engine started, run:

```powershell
py -3 scripts/smoke_java_flow.py
py -3 scripts/smoke_java_submit.py
py -3 scripts/stress_java_lobby.py --report local-stress-report.json
```

The last check synchronizes four participants against 48 cases. Two correct
solutions must be accepted, the deliberately incorrect solution must fail and the
quadratic solution must time out. Reports contain observed results, not estimates.
Do not publish a file supplied through `--session-file`: it contains local logins.

If 8081 belongs to another application, keep it running and configure Runner on
18081 with `RUNNER_BASE_URL=http://127.0.0.1:18081` on the backend. Preserve the
environment's existing internal keys and engine volumes.

## Remaining issues

The following requirements are beyond the integrated final-submit workflow and
remain open. Completing the MVP does not mark them as delivered.

| Issue | Remaining work |
| --- | --- |
| [#23](https://github.com/CodeLobbyStudio/codelobby-backend/issues/23) | Authenticated WebSocket events and online presence. REST polling currently refreshes the UI. |
| [#24](https://github.com/CodeLobbyStudio/codelobby-backend/issues/24) | Multiple immutable attempts, attempt numbering/history and submission events. Current submission is deliberately final and one-shot. |
| [#25](https://github.com/CodeLobbyStudio/codelobby-backend/issues/25) | A separate Finish action, attempt history and a review combining participant code with pinned helper files. Current host review exposes submitted editable files. |
| [#26](https://github.com/CodeLobbyStudio/codelobby-backend/issues/26) | The complete dashboard status/attempt/result contract and WebSocket updates. Current lobby details expose host-only OPENED/SUBMITTED progress. |
| [#27](https://github.com/CodeLobbyStudio/codelobby-backend/issues/27) | RESULT_AVAILABLE events after durable result storage; result reconciliation and persistence are implemented. |
| [#28](https://github.com/CodeLobbyStudio/codelobby-backend/issues/28) | E2E coverage of multiple attempts and a separate Finish after those features exist. Final-submit flow already has isolated integration coverage. |
| [#32](https://github.com/CodeLobbyStudio/codelobby-backend/issues/32) | Author-only PUT/update of tasks and files. GET edit data and immutable lobby snapshots already exist. |
| [#33](https://github.com/CodeLobbyStudio/codelobby-backend/issues/33) | Backend draft storage/readback and cross-device recovery. Browser sessionStorage restoration is not server autosave. |

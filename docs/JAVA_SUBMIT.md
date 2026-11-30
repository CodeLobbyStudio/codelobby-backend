# Java Submit integration

This integration follows Runner `f07714c` (PRs #40–42) and the frontend contract in
[web PR #32](https://github.com/CodeLobbyStudio/codelobby-web/pull/32). Java is the
only language supported end to end. C++ and Python toolchains in Judge0 do not
imply backend/Runner support for those languages.

## Task configuration

`docs/examples/create-java-task.json` contains a complete runnable example. Each
Java language entry declares `javaPublicTests: {mainClass, testIds}` and optionally
`javaHiddenTests: {mainClass, testIds}`. IDs are unique across both suites; their
combined limit is 50. All VISIBLE_TEST files belong to the public suite and all
HIDDEN_TEST files belong to the hidden suite. Both use JAVA_MAIN execution.

The lobby snapshots the sources, description and suite configuration when it is
created. Changing the catalog later cannot change an already submitted attempt.
Browser requests supply only the version, language and complete EDITABLE file
contents. The backend supplies tests, roles, entry points and execution limits.

A legacy task with HIDDEN_TEST files but no hidden configuration can still use
public Run. Its final grade reports HIDDEN_TESTS_NOT_CONFIGURED; it never silently
grades only the public portion. Create a new task and lobby with a complete
manifest to evaluate both suites.

## Public backend API

All routes below require the application's JWT, never the Runner internal key.
Paths are relative to `/api/lobbies/{lobbyId}`.

| Method and path | Behavior |
| --- | --- |
| POST `/tasks/{taskId}/submission` | Saves the one final solution and queues its frozen evaluation in the same DB transaction. Returns the existing submission summary (201). |
| GET `/submissions/{id}/grading` | Read-only persisted state. Available to the submission's owner or the host; other participants are denied. A legacy submission without a job has no grade yet. |
| POST `/submissions/{id}/grading` | Host after session end: initializes grading of a legacy submission, or returns its existing state (202). |
| POST `/submissions/{id}/grading/retry` | Host after session end: explicitly retries a retryable infrastructure failure with a new Runner ID and the same frozen sources (202). |

States are QUEUED, RUNNING, FINISHED and FAILED. FINISHED means the evaluation
completed; its verdict may be ACCEPTED, WRONG_ANSWER, COMPILATION_ERROR, etc.
FAILED means infrastructure/configuration failure, not an incorrect solution.
The DTO contains only suite counters, verdict, external CPU/memory aggregates,
benchmark state/metrics and backend-owned error codes. It contains no hidden
source, case IDs, inputs, outputs, compiler output or engine diagnostics.

The existing synchronous `/run`, `/review`, `/evaluation` and saved-source
endpoints remain compatible with web PR #32. `/evaluation` is a separate,
public-only on-demand Run; it must not be presented as a complete Submit grade.

## Durability and retry

The worker reads persisted jobs independently of the browser. POST admission and
polling each have a five-second HTTP timeout. It handles up to four due jobs per
tick and does not hold a DB transaction open during network calls. Atomic leases
using SKIP LOCKED prevent parallel workers from owning the same job; a token
prevents a delayed response overwriting a recovered/retried attempt. Expired
30-second leases are reclaimed after a backend crash.

An uncertain POST, 429 (Retry-After bounded to 1–30 seconds), transport failure or
5xx is retried using the same persisted ID and payload. After acknowledgment the
worker uses GET. A lost Runner job (404) becomes a retryable durable failure;
it is never silently recomputed. The host can explicitly retry. A job that cannot
complete within the backend's ten-minute reconciliation window becomes
GRADING_TIMEOUT. Runner's own execution deadline remains 180 seconds.

Terminal grades stay in PostgreSQL and are never repolled. Restarting Runner or
expiring its 30-minute RAM cache cannot erase a saved grade. ACCEPTED with a
failed benchmark remains ACCEPTED, with measurement unavailable; no metrics are
invented. A measured zero is retained exactly as reported by Runner.

## Local setup and verification

Start Runner from its current main with `./dev/start-runner.sh`; this supplies the
packaged Judge0 1.2.0 image and separate internal/artifact keys. The backend needs
RUNNER_BASE_URL and CODELOBBY_INTERNAL_KEY. It never needs the artifact key.
When 8081 is occupied, use RUNNER_PORT=18081 and
RUNNER_BASE_URL=http://127.0.0.1:18081. Do not stop unrelated services.

Flyway applies V13–V17 automatically. Do not edit checksums or rewrite migrations
already applied in a shared database. The grading worker can be disabled with
`app.runner.grading-enabled=false`; persisted pending jobs resume when enabled.

```powershell
.\mvnw.cmd verify
py -3 scripts/smoke_java_flow.py
py -3 scripts/smoke_java_submit.py
```

The smoke scripts create dedicated test users, tasks and lobbies on the selected
local backend. The Submit check verifies public Run, public-only hardcoding that
fails hidden tests, a fully accepted solution with benchmark, compilation errors,
repeat-submit rejection, ownership checks and the host's archived result.

Unit/integration tests cover response validation and redaction, backpressure,
immutable snapshots, complete submissions, concurrent submits, lease recovery,
stale response fencing, uncertain POST replay and explicit retry after job loss.

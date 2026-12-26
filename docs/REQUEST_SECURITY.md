# Request abuse controls

Public JSON mutations are bounded before binding, BCrypt, persistence and Runner admission.
Authentication bodies are limited to 16 KiB, other API bodies to 8 MiB, including requests
without Content-Length. Compressed and non-UTF-8 request bodies are rejected. Jackson also
rejects duplicate keys, trailing documents, nesting above 100 and individual strings above
256 KiB. File and project limits still apply independently.

Each backend instance applies these one-minute limits:

| Scope | Identity | Requests | Concurrent requests |
| --- | --- | ---: | ---: |
| Login | Remote peer address | 120 | 8 |
| Registration | Remote peer address | 60 | 4 |
| Login to one account | Remote peer and normalized email hash | 10 | 2 |
| Run, Submit and public archive evaluation, combined | Signed JWT subject | 20 | 1 |
| Join lobby | Signed JWT subject | 20 | 2 |
| Other POST and all DELETE requests | Signed JWT subject | 60 | 4 |
| API reads | Signed JWT subject | 600 | 8 |

Admission returns 429 with `RATE_LIMIT_EXCEEDED` and `Retry-After: 60`. A failed request
still consumes an attempt. Active work retains its slot when the time window rolls over;
the slot is released on completion and exceptions. Identity storage is capped at 10,000
counters, idle counters expire after five minutes, and a full table rejects new identities.
No passwords, tokens or request contents are logged by this filter. It reads no
X-Forwarded-For or Forwarded headers.

The durable Submit dispatcher also orders unfinished submissions per user across all
lobbies. Only the earliest unfinished submission of a user can be dispatched or polled.
A queued or running job prevents later jobs from that account filling Runner capacity,
while other users' jobs remain eligible. Claims and lease fencing remain atomic across
backend instances. This is separate from the HTTP concurrency limit: a Submit request
returns before background grading finishes.

For deployment, configure a trusted reverse proxy explicitly. With several backend replicas,
enforce shared limits at the gateway or in a shared store; these counters are per process and
reset on restart. A campus NAT shares the authentication peer limit. These controls do not
replace upstream request timeouts, bandwidth limits, storage quotas or protection against
distributed abuse and mass account creation.

Task metadata is limited to 200 title characters and 20,000 description characters. A task
has at most three language manifests; a lobby snapshots at most twenty tasks. Hidden test
sources and grades remain protected by server-side ownership checks. Browser navigation
locks and tab visibility are not an authority for judging or access control.

The exact generated source paths `codelobby/testing/Cases.java` and
`codelobby/internal/MethodMain.java` are reserved, case-insensitively. Task creation
and Runner request validation reject them before constructing archives. This prevents
user-supplied manifests from colliding with grader files and turning an invalid task
into a server-side archive error.

The Java grader compares typed results outside the participant sandbox; see
[isolated grading](ISOLATED_GRADING.md). Production workers still need a separate machine
or VM trust boundary: the local Judge0 worker uses privileged containers. Publishing the
development Docker stack directly is not a production deployment strategy.

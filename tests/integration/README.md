# SciServer integration tests

Imported from the SciServer integration-test repository. The runner exposes a
versioned catalog, dependency plan, and structured JSON report for the CLI and
manually launched pods. The dashboard also provides a lightweight fixed-image
harness: account lifecycle or full suite, status/logs and the final report from
pod logs. Catalog discovery and dependency previews remain CLI features.

## Provenance

Imported from [sciserver/sciserver-integ-tests](https://github.com/sciserver/sciserver-integ-tests)
at commit [`5c4a039a379a6e06ee752bcac04698599880b4e5`](https://github.com/sciserver/sciserver-integ-tests/commit/5c4a039a379a6e06ee752bcac04698599880b4e5).
The import into `tests/integration/` preserves the original Git history and
authorship through a non-squashed Git subtree merge.

## Required test infrastructure

A reachable test-service with its account broker configured is required for all
execution. See [service setup](../../components/java/test-service/README.md#account-broker).
There is no fallback that registers unmanaged accounts. Discovery and planning
remain offline and need no broker or deployment credentials.

Broker reservations are independent of execution Jobs. CLI execution stays on
your machine and needs no Kubernetes access. The broker keeps durable ownership
in separate suspended Jobs, which never run pods. It holds dedicated cleanup
administrator credentials; runners receive only temporary account credentials
and a run-scoped capability. Retain the broker records and stable signing key.

The deployment must permit registration without email verification. Fileservice
tests additionally expect Storage/persistent and Temporary/scratch user volumes;
compute execution requires an accessible domain and notebook image. Missing
capabilities produce failures rather than silently skipped tests.

## Current test claims

The deployment-facing tests reside here in `test_preflight.py`, `test_register.py`,
`test_api.py` and `test_logout.py`. The [catalog](contract/catalog.json) defines
17 selectable test IDs and their dependencies. The table below states the
assertions made by the current implementations; a pass establishes these checks
for that run, not general service correctness. HTTP requests follow redirects
unless a row explicitly says otherwise.

| Test ID | Implementation (file → class.method) | What a passing test establishes |
| --- | --- | --- |
| `preflight.login` | [test_preflight.py](test_preflight.py) → `TestPreflight.test_login_portal` | GET `/login-portal/` ultimately returns HTTP 200. |
| `preflight.dashboard` | [test_preflight.py](test_preflight.py) → `TestPreflight.test_dashboard` | GET `/dashboard/` ultimately returns HTTP 200. |
| `preflight.compute` | [test_preflight.py](test_preflight.py) → `TestPreflight.test_compute` | GET `/compute/` ultimately returns HTTP 200. |
| `identity.register` | [test_register.py](test_register.py) → `TestRegister.test_register` | Normal registration of a reserved account returns HTTP 302 without following redirects, supplies a nonempty `portalCookie`, and broker ownership recording succeeds. |
| `identity.token` | [test_register.py](test_register.py) → `TestRegister.test_token` | GET `/racm/rest/resources` with the session fixture token returns HTTP 200. It does not inspect resource contents. |
| `fileservice.volumes` | [test_api.py](test_api.py) → `TestApi.test_fileservice_basic_volumes` | The volumes response contains a `Storage` root with a `persistent` user volume and a `Temporary` root with a `scratch` user volume. It does not assert their permissions or contents. |
| `fileservice.upload` | [test_api.py](test_api.py) → `TestApi.test_fileservice_upload_file` | PUT of a unique file under the user's persistent volume returns HTTP 200; GET returns HTTP 200 and exactly the uploaded text. |
| `fileservice.tree` | [test_api.py](test_api.py) → `TestApi.test_fileservice_tree` | GET of the persistent volume's JSON tree returns HTTP 200 with root name `persistent`. It does not check child entries. |
| `racm.user` | [test_api.py](test_api.py) → `TestApi.test_racm_user` | The current-user endpoint returns HTTP 200, the fixture username and visibility `PUBLIC`. |
| `racm.create-group` | [test_api.py](test_api.py) → `TestApi.test_racm_create_group` | Creating a uniquely named group returns HTTP 200; it appears in collaborations with exactly one member, the test user with role `OWNER`. |
| `racm.public-privacy` | [test_api.py](test_api.py) → `TestApi.test_racm_public_no_info_leak` | Every group returned by `/racm/ugm/rest/users/public` has no `owner` or `description` fields and has empty `memberUsers` and `memberGroups` lists. This request is authenticated; an empty groups list also satisfies these assertions. |
| `identity.public-privacy` | [test_api.py](test_api.py) → `TestApi.test_login_portal_public_user_endpoints_no_info_leak` | Unauthenticated username lookup, user-ID lookup and the proxied Keystone user endpoint omit `email` or return it as an empty string for the fixture user. It checks email only, not every personal field. |
| `identity.validate` | [test_api.py](test_api.py) → `TestApi.test_token_validation` | Token validation returns the fixture username/email and a nonempty string `user_id`. It does not compare that ID to the broker's recorded ID. |
| `compute.create-container` | [test_api.py](test_api.py) → `TestApi.test_compute_create_container` | An accessible domain and image exist; requesting a `NOTEBOOK` container without volume mounts returns HTTP 200 and an integer container ID. It does not wait for readiness, execute code or test domain isolation. |
| `identity.logout` | [test_logout.py](test_logout.py) → `TestLogout.test_logout` | Logout using an isolated fixture's cookie returns HTTP 302 with exactly the login-portal login URL as its Location, without following redirects. |
| `identity.revoked-token` | [test_logout.py](test_logout.py) → `TestLogout.test_post_logout_token` | After that logout, GET `/racm/resources` with the same token returns HTTP 401. It does not test revocation at every service. |
| `identity.lifecycle` | [test_register.py](test_register.py) → `TestRegister.test_account_lifecycle` | The detailed creation/deletion checks below pass for a dedicated broker-owned identity. |

### Account lifecycle claims

`identity.lifecycle` is the dashboard's **Run account lifecycle** action and is
also included in the full suite. It requires RACM cleanup enabled and normal
registration without approval/email verification. It checks:

1. Registration returns HTTP 302 without following redirects and a nonempty
   session cookie; the broker records the identity's ownership.
2. Authenticated RACM current-user lookup returns HTTP 200 and the reserved username.
3. Before deletion, the broker confirms the recorded Keystone user and project
   exist, and SQL inspection reports a deletable RACM profile with at least one
   public-group membership.
4. Releasing this account scope reports `deleted`.
5. A subsequent broker state query confirms the exact recorded Keystone user and
   project IDs are absent and SQL inspection reports the RACM user profile absent
   (including a check against conflicting reuse of its username).

The post-delete query uses administrator access and SQL inspection, rather than
using the deleted user's session against RACM and potentially recreating its
profile. A cleanup hook repeats account release even after an assertion failure.
That repeat must succeed, but there is no separate state query after the repeat.
The test does not independently query every RACM membership/base-entity row after
removal, assert token revocation, or prove removal of audit history or unrelated
application data.

### Cleanup claims and limits

File, group and container tests register cleanup hooks before assertions where
possible. The hooks run on ordinary test failures; forced termination can prevent
them. Their success criteria are narrower than the lifecycle test's independent
post-delete checks:

- File deletion accepts HTTP 200, 204 or 404, without a follow-up GET.
- Group cleanup discovers the unique name, verifies the fixture user is an owner,
  and accepts DELETE HTTP 200, 204 or 404; an already absent group is accepted.
  There is no follow-up absence query after DELETE.
- Container cleanup accepts a validated same-origin redirect from the ownership-
  checked deletion endpoint. It does not poll for container disappearance.
- The runner releases broker account reservations after execution. Cleanup errors
  affect the run outcome; unexpected RACM references can block account cleanup.
  A passing individual test is not, by itself, a claim that the entire run left
  no persistent state. Inspect the report's overall outcome and cleanup status.

The fake-API checks in `runner_checks/` and Java test-service tests validate runner,
broker and harness behavior separately; they are not additional live-deployment
test IDs. See [Focused checks](#focused-checks).

## Service and test-data dependencies

The dependency maps live in separate documents so the graphs and lifecycle
details can grow without obscuring these runner instructions:

- [Service dependencies](service-dependencies.md): core APIs,
  databases, UI dependencies, optional integrations and chart startup ordering.
- [Toy-data dependencies and lifecycle](toydata/README.md):
  accounts, groups, memberships, permissions, volumes, files and execution;
  population/cleanup order; ownership tracking; existing API cleanup gaps; and
  an inventory of what each current test creates.

The [concrete toy-data plan](toydata/README.md#proposed-concrete-toy-data-layers)
has three layers: RACM users/groups, NFS-backed fileservice volumes and known
content, and two compute domains on the deployment's existing Kubernetes cluster
for testing access separation.

The [managed RACM dataset](toydata/README.md#managed-racm-dataset) supports
population, inspection and depopulation of users, groups and memberships.
Fileservice/compute population remains planned.
Logout and deletion of a Kubernetes Job do not remove application data. In
particular, deleting a login account does not cascade across RACM, fileservice
and compute; cleanup must preserve owner access until its dependent operations
finish. See the lifecycle document before designing new data-creating tests.

## CLI

Install runner dependencies and discover tests:

```sh
python3 -m pip install -r tests/integration/requirements.txt
python3 tests/integration/runner.py --list
python3 tests/integration/runner.py --plan --test fileservice.upload
```

Put your current SciServer administrator session token in a protected file, then
run locally against the account broker:

```sh
export TEST_REPORT_PATH="$PWD/results/report.json"
python3 tests/integration/runner.py \
  --broker-url https://sciserver.example.org/test/test-service \
  --admin-token-file /path/to/protected-session-token \
  --test racm.user
```

Omit `--test` for the full suite, or repeat it to select multiple cases. `TEST_IDS`
is a JSON array alternative. An explicit empty selection is invalid. Use this
runner rather than invoking nose2 directly: it owns fixtures, ordering and cleanup.
The broker assigns the run ID and target base URL; an explicitly configured
`SCISERVER_BASE_URL` must match it.

## Dependencies and fixtures

Catalog entries declare `fixtures` independently of `dependsOn`:

- Ordinary authenticated tests use a brokered `session` fixture.
- Registration tests reserve their own identity and exercise the normal API.
- Logout/revoked-token tests use a separate `logout` fixture, preserving its
  invalidated token without affecting other tests.
- Fileservice upload/tree depend on volume discovery; revoked-token depends on
  logout; compute creation also depends on compute preflight.

Selecting `racm.user` runs that test with its fixture, without running registration
or token tests first. Failed hard prerequisites block dependents; fixture errors
are reported on tests that need them. Independent tests continue.

## Pod execution

The dashboard can launch runner Jobs directly. To launch the manual Job template,
first reserve an independent run through the same admin API (requires curl, jq and envsubst):

```sh
export BROKER_SERVICE_URL=https://sciserver.example.org/test/test-service
reservation=$(curl --fail-with-body -sS -X POST \
  -H "X-Auth-Token: $(cat /path/to/protected-session-token)" \
  "$BROKER_SERVICE_URL/api/broker/runs")
export TEST_RUN_ID=$(printf '%s' "$reservation" | jq -r .runId)
export TEST_ACCOUNT_BROKER_TOKEN=$(printf '%s' "$reservation" | jq -r .token)
export TEST_ACCOUNT_BROKER_URL="$BROKER_SERVICE_URL/account-broker/$TEST_RUN_ID"
export SCISERVER_BASE_URL=$(printf '%s' "$reservation" | jq -r .baseUrl)
export TEST_IMAGE=YOUR_REGISTRY/integration-tests:YOUR_TAG

envsubst '${TEST_IMAGE} ${SCISERVER_BASE_URL} ${TEST_RUN_ID} ${TEST_ACCOUNT_BROKER_URL} ${TEST_ACCOUNT_BROKER_TOKEN}' \
  < tests/integration/k8s/job.yaml | kubectl -n YOUR_NAMESPACE create -f -
```

The generated Job name is not the broker run ID. Pods need network access to the
broker and deployment; desktop `/etc/hosts` entries are not inherited. HTTPS
certificates must be trusted by both runner and service. Rebuild the runner and
test-service images together when changing the contract. The root Makefile's
`images` and `publish-images` targets include the runner image.

## Reports and cleanup

Reports default to `/results/report.json`. Exit codes: 0 passed, 1 test failure,
2 test/runner/cleanup error, 3 reporting delivery failure. The test-service reporting callback has been removed. For a separately supplied
receiver, optional runner callback reporting uses `TEST_REPORT_CALLBACK_URL` and `TEST_REPORT_CALLBACK_TOKEN`; it is
independent of the required fixture broker and preserves the underlying outcome.
See the [contract](contract/README.md) and [broker protocol](contract/account-broker.md).

The runner releases all account reservations after execution, including failures.
The broker retries abandoned/expired runs. Files, groups and containers have
per-test cleanup hooks that also run on assertion failures. Forced pod termination
can prevent those hooks. RACM records, provisioned volumes and audit history are
not erased by account deletion; this is not yet a zero-impact suite. Partial
registration that creates a project without a verifiable user remains pending
for manual ownership review rather than risking deletion of unrelated resources.

## Focused checks

```sh
python3 -m pip install -r tests/integration/runner_checks/requirements.txt
python3 -m unittest discover -s tests/integration/runner_checks -p 'check_*.py'
```

These use fake APIs and never mutate a live deployment.

## Account lifecycle check and lightweight UI

The dashboard's **Admin → Integration Tests** page can launch the dedicated account
check or full suite using the configured image, then render the report collected
from pod logs. Enable RACM cleanup and configure the broker first; see
[test-service setup](../../components/java/test-service/README.md#lightweight-dashboard-harness).

To run the same account check locally:

```sh
python3 tests/integration/runner.py \
  --broker-url https://sciserver.example.org/test/test-service \
  --admin-token-file /path/to/protected-session-token --test identity.lifecycle
```

It uses a dedicated `lifecycle` reservation, checks account/project/profile presence
and public membership, deletes the fixture, then confirms exact record absence
using the broker's read-only checks. It does not call authenticated RACM endpoints
after deletion, which could recreate the profile. Cleanup is attempted again on
assertion failure. It is included in the full catalog too and fails explicitly if
RACM cleanup is disabled. Normal registration must not require approval or email
verification. `TEST_LOG_REPORT=true` enables the bounded final JSON log record;
see the [log record contract](contract/README.md#reports-in-pod-logs).

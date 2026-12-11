# Administrator test service

The Java 17 Spring Boot service is being narrowed to toy-data generation and
unwinding. Account brokerage and administrator authorization remain. Dataset
operations and the operation journal are implemented. Guarded RACM
profile deletion is available as an opt-in broker cleanup step. See the [toy-data design](../../../tests/integration/toydata/README.md).

Generalized catalog discovery, dependency planning and report callbacks/storage
remain deferred. A lightweight dashboard harness launches a fixed image and reads
its final report from pod logs. The same runner also works from the CLI or manually
launched pods using the account broker.

## Account broker

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/broker/runs` | Administrator creates a reservation. |
| GET | `/account-broker/{id}` | Retrieve its run context. |
| POST | `/account-broker/{id}/accounts/{scope}` | Reserve a session, registration, logout or lifecycle identity. |
| POST | `/account-broker/{id}/accounts/{scope}/registered` | Record the registered identity's ownership. |
| DELETE | `/account-broker/{id}` | Release accounts and request cleanup. |

The admin endpoint requires an explicit `X-Auth-Token` and accepted/owned membership
in RACM's exact `admin` group, checked through the existing RACM client. Cookies
and broker capabilities cannot authorize it. Broker endpoints instead require the
run-scoped Bearer capability. Invalid sessions return 401, non-admins 403, and
upstream availability or malformed responses 503. Use HTTPS outside local development.

Ownership survives restarts in suspended Kubernetes Jobs that never start pods.
The broker retries expired/abandoned reservations and deletes verified, recorded
identities. Retain these Jobs and the stable signing key until cleanup completes.
Unverifiable partial registration remains pending for review. This does not erase
files, volumes or history. RACM profiles are removed only when guarded SQL
cleanup is enabled and no unexpected references remain. Keep a single service replica while
cleanup coordination is process-local.

Helm enables the account broker by default and uses `admin` with the existing
release Keystone Secret's `admin-password` key and internal Keystone v3 URL.
For a dedicated Keystone administrator, override `testService.accountBroker.adminUser`,
`passwordSecret` and `passwordKey`; `keystoneUrl` supports an external endpoint.
Set `testService.accountBroker.enabled=false` to disable account operations (test
launches then cannot reserve accounts). Outside Helm, supply
`TEST_ACCOUNT_BROKER_ENABLED`, `TEST_ACCOUNT_ADMIN_USER`, `TEST_ACCOUNT_ADMIN_PASSWORD`
and `TEST_ACCOUNT_KEYSTONE_URL` explicitly. RACM admin membership alone is insufficient.
Runners receive
only temporary fixture credentials and run-scoped capabilities. Other services
remain unchanged. See the [broker protocol](../../../tests/integration/contract/account-broker.md)
and [CLI instructions](../../../tests/integration/README.md).

## Helm and configuration

`testService.enable` controls deployment. Helm supplies namespace, target URL,
internal RACM URL, ledger image and broker signing key. Ownership Jobs use the
service image as a required Kubernetes template field; the harness uses a separately configured runner image. Its Role permits Jobs get/list/create/patch, plus pod get/list and pod-log get for the harness. RBAC cannot restrict Job creation by label; protect the service account.

`testService.accountLeaseSeconds` defaults to 1,980, matching the former runner
lease duration. It bounds legacy reservations, not future datasets. The historical
`testService.reportingSecret` value and default `*-reporting` Secret name remain
to preserve existing signing keys. Helm reuses the key on upgrades and retains
the Secret on uninstall. Offline rendering should use an explicitly managed
Secret because it cannot look up the deployed key. No PVC is currently required;
the future durable dataset journal is separate work.

For local development configure `TEST_NAMESPACE`, `TEST_LEDGER_IMAGE`,
`TEST_BASE_URL`, `TEST_RACM_URL`, and `TEST_BROKER_SIGNING_KEY` (base64 text encoding
at least 32 random bytes). The latter replaces `TEST_REPORT_SIGNING_KEY`; Helm
supplies the new name. Optional settings include `TEST_ACCOUNT_LEASE_SECONDS`,
`TEST_OWNER`, `TEST_KUBERNETES_URL`, `TEST_TOKEN_FILE`, `TEST_CA_FILE`, and
`TEST_SERVICE_CONTEXT_PATH`.

## Build and test

Use JDK 17 and build the shared client's models JAR first:

```sh
cd components/java
./gradlew :racm:modelJar :test-service:clean :test-service:build
```

Tests fake RACM, Keystone and Kubernetes. They cover authorization, ownership,
cleanup retries/restarts, fixed runner manifests and validated pod-log reports without
mutating a deployment. The runner report schema is copied from `tests/integration/contract`.

From the repository root:

```sh
export SOURCE_REPOSITORY=https://github.com/OWNER/REPOSITORY
make test-service.image REPO=YOUR_REGISTRY/YOUR_PROJECT VTAG=YOUR_TAG
```

CI supplies the source URL. Existing Java/image build targets include the service.

## Guarded RACM profile cleanup

Enable `testService.racmCleanup.enabled` to remove dependency-free, broker-owned
RACM profiles during account release. It is disabled by default and requires
explicit SQL Server credentials (Helm can reference the existing database Secret).
The admin preview is `GET /api/broker/runs/{id}/accounts/{scope}/racm-deletion`.
It reports blockers without deleting data; release rechecks inside a transaction.
See the [dependency investigation and configuration](../../../tests/integration/toydata/racm-deletion.md)
for limits, credential settings, and the required SQL Server rehearsal. There is
no arbitrary-user delete endpoint and no automatic cascade through owned groups,
volumes, jobs or grants.

## Lightweight dashboard harness

**Admin → Integration Tests** (`/<prefix>/dashboard/admin/integration-tests`)
provides Run account lifecycle, Run full suite, recent runs, status, cancel,
per-test results/failure details and raw logs. The default lifecycle check creates
a broker-owned identity, materializes its RACM profile/public membership, releases
that fixture and verifies Keystone user/project and RACM profile absence. It fails
before creating anything when RACM cleanup is disabled. It requires normal
registration without email verification/approval and working broker credentials.
No fileservice or compute fixtures are needed for this check.

The full suite retains its existing fileservice/compute prerequisites and cleanup
limitations. It is a separate explicit choice, not the default lifecycle check.

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/test-runs` | `{ "suite": "account-lifecycle" }` (default) or `{ "suite": "full" }`. |
| GET | `/api/test-runs` | List the most recent 20 service-created Jobs. |
| GET | `/api/test-runs/{id}` | Poll execution, exit code, cleanup, bounded logs and validated report. |
| DELETE | `/api/test-runs/{id}` | Suspend the Job; cleanup waits for the pod to stop. |

All require the administrator's current explicit `X-Auth-Token`. Requests cannot
choose images, commands, deployment targets or namespaces. Pods receive a narrow
broker capability, never the administrator's session or database credentials.
The service verifies Job ownership and pod owner UID before reading logs. Report
schema comes from the runner contract at build time. A completed Job without a
valid report is never displayed as passing. Reports survive service restart only
through retained pod logs; pod deletion/log rotation can lose them. Operators own
Job/log retention. The UI escapes report/log text and stops polling on navigation.

`testService.runnerImage.repository/tag` selects the fixed runner image;
`testService.harnessDeadlineSeconds` defaults to 600 and must leave at least 60
seconds before the account lease expires. Keep one service replica: admission
allows one nonterminal execution Job and is serialized within that replica.
Independent broker ownership Jobs survive runner Job deletion. Runner cleanup
runs in `finally`; service-side polling/scheduled cleanup also retries after
execution ends, including cancellation. Neither is an atomic cross-service
transaction, and unexpected references can keep cleanup pending.

For local configuration use `TEST_HARNESS_IMAGE`, `TEST_HARNESS_BROKER_URL` (service
root reachable from runner pods), `TEST_HARNESS_DEADLINE_SECONDS`, and optionally
`TEST_HARNESS_PULL_SECRET`. Helm supplies these automatically. Rebuild/deploy
both test-service and integration-tests images plus the dashboard-build image.
Enable `testService.racmCleanup.enabled` and preserve the broker credentials/key.

Focused UI checks: `cd components/ui/dashboard && npm run check:integration-tests`.

## Managed test data

The Integration Tests dashboard now has Tests and Test Data tabs. The data tab
manages one declarative RACM dataset through `/api/test-data`: GET inspection,
POST `/populate`, DELETE teardown, GET `/definition`, and explicit GET
`/credentials`. All require server-verified administrator access and use no-store
responses. The service generates and reuses passwords in its own Kubernetes
Secret, independent of temporary runner leases; no PVC or supplied Secret is
needed for dataset credentials.

See the [declaration, CLI, ownership and teardown contract](../../../tests/integration/toydata/README.md#managed-racm-dataset).
Rebuild test-service and dashboard-build, and upgrade Helm to grant the narrowly
scoped dataset Secret permissions. Existing services and runner images do not
need changes for this feature. Keep a single replica; retain the dataset Secret
until Depopulate succeeds.

### Toy fileservice deployment

The Test Data pane also deploys/resumes and removes a separate fileservice with
its own ephemeral NFS server. Namespace-scoped resource ownership, generated
registration credentials and pod UID reset detection are retained in the dataset
Secret. Mount failures appear in pod-event diagnostics. Teardown stops the
fileservice before unregistering it, then removes its Kubernetes resources; user
teardown is blocked until storage removal completes.

Update Helm plus test-service and dashboard-build to enable the controls and
permissions. Existing fileservice images are reused through `fileservice.image`;
`testService.toyNfsImage` selects the pinned public NFS image. See the
[API, prerequisites and lifecycle contract](../../../tests/integration/toydata/fileservice/README.md).
This adds deployment/registration only; user-volume contents and sharing tests
remain follow-up work.

### Managed fileservice tests

The harness accepts `{"suite":"fileservice"}` or an individual selection such as
`{"suite":"fileservice","test":"toy-fileservice.owner-crud"}` after toy identities and storage
are ready. It grants only that run access to the ordinary toy fixture through
`GET /account-broker/{id}/toy-fileservice`; credentials are never placed in Job
specifications or ordinary status responses. An account-only run cannot use this
endpoint. Authorization checks the capability, run expiry/open state and the
explicit storage-generation grant. CLI runners opt in with admin-authorized
`POST /api/broker/toy-runs`. Grant expiry prevents new fixture retrieval; it does
not revoke already retrieved toy-user passwords. Treat the fixed runner image as
trusted, as with the existing admin-only credential reveal.

See the [suite claims and CLI commands](../../../tests/integration/README.md#managed-toy-fileservice-suite).
Individual fileservice IDs are validated against the packaged runner catalog;
identity selection accepts `identity.lifecycle`. Dependency expansion remains in
the runner, and run history records the selected ID.
The imported `full` run keeps its existing targets and excludes these toy checks.

The fileservice tests use its public `/api/volumes` endpoint for listings and
allowed actions. RACM's `/storem/fileservice/{id}/...` contents API additionally
requires the fileservice service token and must not be called directly by a
runner. The fixed `POST /account-broker/{id}/toy-root-create-check` probe uses that
token only server-side with the verified run-owned `session` account. It attempts
one deterministic registration on the managed Storage root, verifies the specific
root-create denial, and unwinds/verifies absence even if creation unexpectedly
succeeds or its response is lost. It accepts no URL, username, volume name or
request body from the caller, and does not create filesystem paths.

New broker and dataset usernames fit RACM's 32-character SQL permission-query
limit: `test_user_` plus 22 hexadecimal characters. Cleanup and durable broker
records also accept the legacy 32-hex suffix, so old accounts remain removable.
Existing datasets need removal/repopulation to adopt the shorter login names;
credentials and ownership are not silently rewritten.

## Managed toy compute

Test Data provides read-only discovery plus deploy/resume, inspect and remove for
one fixture-owned compute domain. `GET /api/test-data/compute/preflight` returns
API statuses/counts; `/api/test-data/compute` supports GET/POST/DELETE and
`POST /api/test-data/compute/probe` advances a fixed ordinary-user lifecycle check.
All require administrator authorization and return safe, non-cached views.

Enable `testService.toyCompute.enabled` and `testService.computeCleanup.enabled`
alongside RACM cleanup. The chart supplies a dedicated namespace and scoped
credentials; no existing service/client modifications are needed. Compute/RACM
registration uses existing APIs, with SQL discovery and guarded transactional
unwinding. Exact ownership survives errors/restarts in the toy dataset Secret.

The Compute test suite runs the same fixed probe through an expiring broker grant:
`POST /api/broker/compute-runs`, then capability-protected
`GET /account-broker/{id}/toy-compute` and
`POST /account-broker/{id}/toy-compute/probe`. These routes accept no arbitrary
pod names, SQL, account names or executable commands, and expose no admin/DB/API
credentials. Grants are bound to the compute generation and cannot be substituted
for fileservice grants. Expired probes are reconciled for cleanup every 30 seconds.

See [deployment steps, exact test claims, cluster assumptions and teardown](../../../tests/integration/toydata/compute/README.md).

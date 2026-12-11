# Toy-data dependencies and lifecycle

Standalone storage experiment: [ephemeral Ganesha NFS smoke test](nfs-smoke/README.md),
with separate server and two-client manifests. Apply it on the test cluster to
verify the storage backing before integrating its lifecycle into test-service.

Managed storage deployment: [toy fileservice and ephemeral NFS](fileservice/README.md)
can now be created and removed from the Test Data pane after identity population.
The [managed fileservice suite](../README.md#managed-toy-fileservice-suite) checks
file operations and sharing with temporary data. Persistently seeded contents remain a later step. The
[managed compute fixture and suite](compute/README.md) now cover the first
ordinary-user create/execute/delete lifecycle on the existing cluster.

## Managed RACM dataset

The test-service now implements the accounts/groups/memberships layer. Managed fileservice deployment is described above; the first compute domain and
lifecycle suite are described in [the compute guide](compute/README.md). Persistently
seeded file contents remain planned. The dashboard's **Admin →
Integration Tests → Test Data** tab offers Populate, Inspect, Depopulate and an
explicit Reveal credentials action. The Tests tab retains the test harness. Existing tests continue using independent
broker fixtures; the opt-in managed fileservice suite consumes this dataset.

The starter declaration is [dataset.json](dataset.json): logical users `alice`,
`bob`, `carol`, and two private groups with different owners and an overlapping
member. Logical names are stable selectors; actual usernames/group names have
random suffixes to avoid colliding with existing accounts. Users are ordinary
users, not administrators. Owners become group owners automatically; listed
members are invited and accept as themselves with role `MEMBER`.

Actual usernames are `test_user_` plus 22 hexadecimal characters (32 characters
in total), fitting RACM's existing SQL permission-query parameters. Earlier
versions generated 42-character names, which those queries truncate. Existing
accounts retain their recorded names and can still be cleaned up safely. After
upgrading an affected dataset, remove toy fileservice/storage, depopulate the
identities, then populate and deploy toy fileservice again. Do not rename saved
accounts or edit their ownership Secret to shorten them.

A declaration has `name`, `users` (1–6 distinct logical names), and `groups`
(0–4 entries with `name`, `owner`, `members`). Names are lowercase letters/digits
and hyphens, beginning with a letter, at most 32 characters. Owners and members
must refer to declared users; omit the owner from `members`. Only one dataset is
supported per deployment, and its declaration is fixed until complete teardown.

```sh
export TEST_SERVICE_URL=https://sciserver.example.org/test/test-service
curl --fail-with-body -X POST \
  -H "X-Auth-Token: $(cat /path/to/protected-session-token)" \
  -H 'Content-Type: application/json' \
  --data-binary @tests/integration/toydata/dataset.json \
  "$TEST_SERVICE_URL/api/test-data/populate"
curl --fail-with-body \
  -H "X-Auth-Token: $(cat /path/to/protected-session-token)" \
  "$TEST_SERVICE_URL/api/test-data"
curl --fail-with-body -X DELETE \
  -H "X-Auth-Token: $(cat /path/to/protected-session-token)" \
  "$TEST_SERVICE_URL/api/test-data"
```

All endpoints require the current SciServer admin session. GET
`/api/test-data/definition` supplies the starter declaration; GET
`/api/test-data/credentials` explicitly reveals generated usernames/passwords.
Responses use `Cache-Control: no-store`. Credentials are hidden by default and
cleared when leaving the dashboard data pane; they are never in ordinary status
responses or test reports. Reveal grants access to all dataset accounts, so use it
only on trusted admin devices. There is no operator-supplied password override.

### Persistence, reconciliation and unwinding

The service creates one Kubernetes Secret named `<test-service-owner>-toy-data`
(e.g. `sciserver-test-service-toy-data`). It contains random per-user passwords,
immutable provider IDs, the declaration, and a bounded journal of recent logical
operations and their unwinder names. Intent is persisted before creation. The
Secret survives service/pod restarts and is independent of broker leases and
runner Jobs. This is not a database snapshot or a full immutable audit log.
Kubernetes Secret values are base64 encoded, not automatically encrypted at rest;
protect access using the cluster's normal Secret controls.

Repeated Populate reuses credentials and existing accounts/groups, verifies
ownership, and completes pending invitations or missing memberships. Generated passwords satisfy the login portal's character and sequence rules.
An unused legacy password is upgraded only after confirming that neither its
Keystone user nor project exists; existing account passwords are never reset. It does not
reset passwords, adopt accounts by name alone, or overwrite unexpected roles,
ownership or extra memberships. Missing owned resources may be recreated;
remaining state from a partially deleted account blocks recreation. An interrupted
registration with only a project and no provable user requires manual review.
An interrupted group creation is reconciled using its random name, persisted
marker and verified owner, then its recorded ID. Conflicts retain the Secret for
inspection and retry. Inspect uses provider reads and SQL, avoiding toy-user
sessions that might recreate deleted profiles. Recorded state and current
observations are shown separately; `ready` records the last successful Populate,
not continuous reconciliation.

Depopulate removes owned groups (including their memberships and the shares RACM's
group-delete API removes), verifies their SQL absence, then removes exact owned
Keystone users/projects and guarded RACM profiles and verifies absence. Unexpected
account references block deletion; no arbitrary dependency cascade is added.
It removes the Secret only after complete success. If cleanup stops, retry
Depopulate after resolving the blocker. Keep the Secret until then: deleting it
manually loses ownership evidence and passwords. There is no expiry-based cleanup
of datasets, so long-lived downstream tests can reuse them.

Operations are synchronous and serialized within the single test-service replica.
A timeout can leave an operation still running; Inspect before retrying. This is
not an atomic cross-service transaction, and it does not roll back unrelated
platform mutations. Teardown can be blocked once fileservice/compute fixtures or
other resources refer to these accounts. Those resources must unwind first.

Helm supplies broker credentials and RACM SQL cleanup settings. Both must be
enabled. The service account receives create access for Secrets (Kubernetes RBAC
cannot constrain create by resource name), but get/update/delete access is limited
to its managed dataset Secret. The service exposes no arbitrary Secret API.


This is the resource-level companion to the [service dependency map](../service-dependencies.md).
It describes the APIs and code on this branch, then derives a provisioning and
cleanup plan. **The remaining cross-service plan is documentation, not an implemented population tool or
a guarantee of complete cleanup.** No existing service changes are assumed.

The baseline toy-data plan assumes registration approval is disabled. Testing
approval is a separate, low-priority scenario, not a prerequisite for population.
For this baseline, the service foundation is Keystone/database, then login-portal,
then RACM; the conditional login-portal-to-RACM approval dependency is inactive.

The [integration tests README](../README.md) describes how to
run the imported tests. Their current mutations are inventoried below.

## Proposed concrete toy-data layers

The main test targets are RACM, fileservice and compute. Login-portal/Keystone
provide identities and sessions, with registration approval disabled. Populate
the layers in the order below; unwind execution before storage, and storage
and access relationships before identities. This is the proposed dataset, not
a description of fixtures the current tests already provide.

### 1. RACM: users, groups and memberships

Establish test identities through login-portal, then make authenticated RACM
requests to materialize their profiles. Create two ordinary user-owned groups,
`toy-group-a` and `toy-group-b`, and wire memberships to provide these personas:

| Persona | Group A | Group B | Purpose |
| --- | --- | --- | --- |
| A-only user | Member | None | Allowed in A, denied in B. |
| B-only user | None | Member | Allowed in B, denied in A. |
| Both user | Member | Member | Allowed in both. |
| Neither user | None | None | Denied in both despite being authenticated. |

Track group owners separately from these access personas; ownership can confer
additional rights and must not accidentally invalidate a denied-access scenario.
The names above are logical labels; actual created names should identify their
dataset instance. Record accounts, RACM profiles, owner/member relationships and
implicit public memberships in the operation journal.

This layer supplies fixtures for RACM membership and permission checks and the
identities used by the next two layers. Its unwinders remove owned grants,
membership links and groups while retaining owner access until cleanup finishes.
Account/profile cleanup remains subject to the API gaps documented below;
designated reusable test accounts are an option, not a requirement already chosen.

### 2. Fileservice: NFS-backed dummy volumes and content

Use a dedicated toy-data directory on a deployment host (which may itself be a
VM), exported over NFS. Configure fileservice and compute to access that same
backing storage. No separate ephemeral container storage is needed for this
plan, and no particular storage provider such as Ceph is required beneath it.

Separate backing setup from dataset population:

- **Backing setup:** establish the host directory/export, fileservice mount and
  root-volume configuration, and the compute mount mappings. Reuse a suitable
  existing root volume where possible; if a dedicated root is needed, configure
  it explicitly. Exact paths, export settings and registration parameters are
  deployment inputs still to be specified.
- **Dataset population:** create explicit dummy user volumes owned by test users,
  backed by distinct directories beneath the toy-data area. Add private volumes
  and volumes shared with group A or group B. Record every created registration,
  directory and access grant; do not treat all content on the export as owned.
- **Known content:** populate a small, deterministic directory tree with text
  files whose paths and contents can be asserted. These fixtures support listing,
  read/write and denied-access tests and later compute mount checks. Exact file
  names and the read/write sharing matrix remain to be defined.

Volume unwinders remove the dataset's bytes and registrations through the owning
APIs and reconcile both. Default-volume side effects are tracked separately.
The NFS export and dedicated backing directory can remain for subsequent runs;
retaining that infrastructure is distinct from leaving toy volume content behind.

### 3. Compute: two domains on the existing Kubernetes cluster

See [compute prerequisites and implementation status](compute/README.md) for
cluster assumptions, backend conventions, API discovery and the registration
teardown gap.

Configure two dedicated toy compute domains, A and B, using the same Kubernetes
cluster that hosts SciServer. A domain is logical configuration; neither domain
requires a separate cluster. The existing compute code has Kubernetes execution
backends and NFS volume support, but domain setup is not implied by installing
the compute service's Helm workload.

- Grant access to domain A through group A and domain B through group B. Verify
  effective permissions, including any inherited/public grants, so the neither
  and single-group personas actually lack the intended access.
- Initially expose the same suitable container image in both domains, reducing
  differences unrelated to authorization. Image choice and exact domain settings
  remain deployment inputs.
- Configure Kubernetes API access/permissions, workload placement/routing as
  needed, and mappings to the toy NFS-backed volumes. Use different volume access
  in A and B to exercise permitted and forbidden storage combinations.
- Launch disposable containers as the access personas. Check domain discovery
  and creation permissions, container lifecycle, selected volume mounts, and
  access to known content. Include denied creation attempts, not only hidden UI
  entries. Shared-cluster domains test SciServer authorization boundaries; they
  do not by themselves establish Kubernetes or host-level isolation.

Keep domain/image registrations and backend configuration as reusable fixture
setup, distinct from each scenario's containers. Record whether each setup object
was created or borrowed. Scenario unwinders delete containers and associated
execution resources before storage cleanup. Full fixture teardown additionally
removes toy-owned domain configuration/grants after all execution has ended;
the exact registration and teardown operations still need implementation-specific
verification. Batch jobs/COMPM are a later extension, not required for this initial
interactive-container dataset.

### Journal and unwinder boundary

Each layer consists of logical operations, each represented by one durable
journal entry with a single unwinder entry point. For example: establish an
identity, create a group, populate a volume, configure a domain, or launch a
container. An operation records partial API progress and implicit resources,
so its unwinder can resume after failure. Cross-layer dependencies are recorded
explicitly rather than inferred only from the layer number. See the
[ownership and journal design](#ownership-record-for-a-future-population-tool).

## Reading the graphs

`A --> B` means A requires or references B. Create prerequisites first, working
against the arrows; remove dependents first, working with the arrows. These are
logical/API relationships, not a complete SQL foreign-key diagram. A dependency
does not imply automatic cascading deletion.

Solid edges describe resource relationships; dashed edges describe credentials
or execution prerequisites. Shared deployment configuration is normally borrowed,
not created or deleted by a toy-data run.

## Identity, groups and access

```mermaid
flowchart TD
    TOKEN[Authenticated session token] --> ACCOUNT[Keystone user account]
    ASSIGN[Keystone user role assignment] --> ACCOUNT
    ASSIGN --> PROJECT[Per-user Keystone project]
    ASSIGN --> ROLE[Existing Keystone user role]
    PROFILE[RACM user profile] --> ACCOUNT
    PUBLICMEM[Automatic public-group membership] --> PROFILE
    PUBLICMEM --> PUBLIC[Existing public group]
    GROUP[Toy group] --> OWNER[Owner RACM profile]
    OWNER --> ACCOUNT
    MEMBER[Membership or invitation] --> GROUP
    MEMBER --> ENTITY[Member user or group]
    GRANT[Resource privilege or role assignment] --> ENTITY
    GRANT --> RESOURCE[Registered RACM resource]
    GRANT --> DEFINITION[Existing action or role definition]
    RESOURCE --> CONTEXT[Resource context]
    RESOURCE --> TYPE[Resource type]
    CONTEXT --> CLASS[Context class]
    TYPE --> CLASS
    DEFINITION --> TYPE
```

Registration through login-portal creates a Keystone project, user and role
assignment. A subsequent authenticated RACM request can lazily create the RACM
profile and add it to the existing `public` group. Record both the Keystone user
ID and RACM profile ID: they identify different records.

A group's owner must already exist. Membership/invitation records require both
the group and the member; the member can itself be a group. Create all toy groups
before linking them, and remove membership links before deleting referenced
groups. This separates object creation from graph wiring even when a dataset
contains nested groups. Do not assume arbitrary membership cycles are accepted.

Privileges and role assignments connect a principal to a resource and an action
or role. They are relationship objects, not ownership of the underlying resource.
In particular, granting access to a shared deployment resource never makes that
resource eligible for toy-data deletion. Resource-owned groups and service
volumes have additional service-token checks; use their owning service rather
than treating them as ordinary user-owned objects.

## Storage and execution

```mermaid
flowchart TD
    ROOT[Existing root volume registration] --> FS[Existing fileservice registration]
    FS --> RC[Existing RACM resource context]
    UV[Toy user volume metadata] --> ROOT
    UV --> USER[Owner RACM profile and Keystone identity]
    CONTENT[Toy files and directories] --> UV
    CONTENT --> MOUNT[Configured filesystem and volume directory]
    SHARE[Volume access grant] --> UV
    SHARE --> PRINCIPAL[User or group]
    CONTAINER[Toy compute container] --> USER
    CONTAINER --> IMAGE[Existing image in compute domain]
    IMAGE --> DOMAIN[Existing compute domain]
    CONTAINER -. execution .-> BACKEND[Working execution backend]
    CONTAINER -. selected mounts .-> UV
    JOB[Toy batch job] --> USER
    JOB --> DOMAIN
    JOB -. execution .-> WORKER[Configured COMPM and backend]
    JOB -. selected inputs and outputs .-> CONTENT
```

The domain/image branches are prerequisites to be selected for a particular
scenario; a batch job does not necessarily use the same domain as an interactive
container. Containers may also select data volumes or volume containers beyond
the user-volume subset shown here.

Volume metadata and filesystem content are separate state. RACM's unregister
operations do not remove bytes. Fileservice's user-volume deletion first removes
the directory (or asks a configured quota manager to do so), then unregisters the
volume in RACM. Failure between those operations requires reconciliation.

Fileservice also creates configured default user volumes/directories lazily.
Even the user-volume delete handler calls `createDefaultUserVolumes` before
deleting its target. Deleting one default volume and then accessing fileservice
again can recreate it; deleting several defaults sequentially is therefore not
a reliable way to reach an empty account. Empty parent directories can remain
as well. Prefer explicit toy volumes or a dedicated subtree in an existing
volume for repeatable datasets, and inventory implicit defaults separately.

Stop and delete toy compute containers, and confirm batch work has stopped,
before removing their files, volumes or access grants. Cancellation is a request,
not evidence that a worker has stopped using its inputs or producing outputs.

## Solving the population order

Treat each row as a phase; independent objects within a phase can be populated
in parallel. Skip branches the dataset does not use. For the concrete dataset
above, NFS backing and the two toy domains are established as explicit fixture
setup before scenarios borrow them; setup itself must track created resources.

| Phase | Populate / establish | Required evidence before continuing |
| --- | --- | --- |
| 0 | Check the service foundation and resolve borrowed prerequisites: public group, fileservice/root volumes, resource definitions, domains/images and backends as needed. | Registration approval is disabled, APIs are reachable and selected prerequisites exist; do not create replacement deployment infrastructure implicitly. |
| 1 | Create toy accounts through login-portal and authenticate them. | Keystone user IDs and project identities recorded; usable owner credentials available. |
| 2 | Materialize RACM profiles through authenticated requests. | RACM IDs recorded separately from Keystone IDs; implicit public memberships accounted for. |
| 3 | Create toy groups and explicit volumes/resources using the appropriate existing APIs. | Stable returned IDs and ownership recorded, including discovered default volumes. |
| 4 | Add memberships, invitations and resource grants; write toy files/directories. | Relationship endpoints and created paths recorded; intended access checked. |
| 5 | Launch optional containers/jobs referencing the populated resources. | Execution IDs recorded and resulting state observed. |

Groups and volumes do not depend on one another until a share/grant links them.
This is a partial order, not a requirement to serialize every API call.

## Solving the depopulation order

Cleanup needs two graphs: resource references and **the credentials needed to
delete those resources**. Preserve owner access until its last dependent cleanup
operation succeeds. An administrator in RACM is not automatically a Keystone
administrator, and a service token is a different capability again.

1. Quiesce the dataset: prevent further population, stop/delete containers and
   request job cancellation. Observe execution termination before proceeding.
2. Remove toy content or explicit toy volumes through fileservice while owner
   credentials and needed access remain valid. Reconcile bytes and metadata.
3. Revoke remaining toy grants/shares and remove memberships/invitations,
   including links from other groups to toy groups. A parent deletion may cascade
   its own children; verify the resulting state rather than assuming every link
   in another object disappeared.
4. Delete toy groups and any other toy-owned resource registrations through their
   owning APIs. Never delete borrowed root volumes, service registrations,
   domains/images, built-in groups or resource definitions.
5. Reconcile remaining account-level state, including default volumes, RACM
   profiles, public memberships and job history. The API gaps below mean this
   phase cannot currently promise a complete reset.
6. End owner sessions only after owner-dependent cleanup is complete. Delete toy
   login accounts with the separate Keystone-admin-authorized login-portal API
   if account deletion is part of the dataset policy. Verify the per-user project
   is gone too; account/project deletion is sequential, not one transaction.

On any failure, retain unresolved records and the credentials needed to retry.
Do not report success merely because the login account or Kubernetes Job is gone.

## Existing API capabilities and cleanup gaps

Paths below are relative to the deployment base URL. Authorization must be
checked for the actual operation; this table is not a proposal to add privileges
to existing services.

| Resource | Existing cleanup path / implementation | Constraint |
| --- | --- | --- |
| Login account and per-user project | `DELETE /login-portal/api/users/{userId}`; `ApiControllerV2.usersDelete`, `KeystoneService.unregisterUser` | Requires a token passing Keystone `isAdmin`; optional CasJobs deletion runs first. Does not invoke RACM/fileservice/compute cleanup. |
| RACM profile and automatic public membership | `UserProfileSource.getOrCreateUserProfile` creates them lazily. | RACM still has no user-profile deletion endpoint. Test-service now supports opt-in, broker-scoped cleanup of dependency-free profiles; see [RACM deletion](racm-deletion.md). |
| Ordinary user-owned group | `DELETE /racm/ugm/rest/groups/{groupid}`; `UsersAndGroupsManager.deleteGroup` | Implementation requires the owner; built-in `public`/`admin` groups are protected. Resource-owned groups also check the service token. Group-owned membership rows have ORM cascade/orphan removal; external references still need verification. |
| File or directory | `DELETE /fileservice/api/data/{topVolume}/...`; `ApiController.deleteData` | Requires access to the target; use the returned/recorded volume identity and exact toy path. File upload uses `/api/file/...`, but deletion uses `/api/data/...`. |
| Ordinary user volume, including bytes | `DELETE /fileservice/api/volume/{rootVolume}/{ownerName}/{userVolume}`; `ApiController.deleteUserVolume` | Handler requires the authenticated username to equal the owner and RACM's delete action. Default-volume creation can occur during deletion. |
| User-volume metadata only | RACM STOREM `FileServiceUserRequiredController.deleteUserVolume` and `FileServiceRepository.deleteUserVolume` | Does not delete bytes; resource-owned volumes require the service-volume path. Removing metadata first can make byte cleanup harder. |
| Container | Compute `ApiController.deleteContainer` or `UiController.delete` | API deletion checks `X-Service-Auth-ID`; UI deletion uses the owner's authenticated session. The UI path also handles an attached Dask cluster. These paths are not interchangeable credentials or behavior. |
| Batch job | `POST /racm/jobm/rest/jobs/{jobId}/cancel`; `JOBMRESTController.cancelJob` | Cancellation is asynchronous. No general job-history deletion endpoint was found in the inspected JOBM controllers; terminal history may remain. |
| Audit/history and external integrations | Component-specific retention and administration. | Logging, email, CasJobs and external SSO can create additional state; no cross-service rollback exists. |

Complete account-level erasure is therefore **not solved by a reverse topological
sort alone**. With existing services unchanged, a practical first dataset can
reuse designated test accounts and clean up its explicitly owned groups, paths
and volumes. Strict return-to-baseline, including profiles/defaults/history,
needs a separately agreed administrative reset strategy or an isolated disposable
deployment. Guarded, broker-scoped SQL profile cleanup is now implemented in test-service;
see the [deletion dependency investigation](racm-deletion.md).

## Ownership record for a future population tool

The managed RACM dataset above implements a small first version of this design;
the complete cross-service contract remains proposed:

- Maintain a durable operation journal. Each entry represents one logical
  population operation (not each HTTP request) and identifies a single unwinder
  function as its compensation entry point. An operation may involve several
  API calls and resources; record their progress and returned IDs incrementally
  in that entry. The unwinder uses the recorded state, handles partial completion
  and repeated invocation, and reports any unresolved resources. Cleanup follows
  operation dependencies while preserving required owner credentials. This is
  compensating cleanup, not an atomic cross-service transaction or a guarantee
  of an exact inverse. The RACM implementation stores its bounded operation journal in the managed Secret.
  Storage for a larger cross-service journal remains undecided.
- Give each dataset instance an ID. Record logical names, returned service IDs,
  owner IDs, dependency IDs, cleanup operation and state for every created object
  and relationship. Use names as labels, not as the sole proof of ownership.
- Distinguish **created**, **borrowed** and **implicitly created** resources. Only
  created or explicitly attributable implicit resources are cleanup candidates.
  A share on a borrowed resource can be owned by the dataset even when the
  resource itself is not.
- Record intent before mutation and reconcile ambiguous responses/timeouts before
  retrying creation. Save each successful result immediately so partial population
  still has a cleanup plan. Do not infer absence from permission or network errors.
- Keep credentials in protected session state, separate from a shareable ownership
  manifest. Record which credential is required without publishing its secret.
- Cleanup resumes from recorded state, checks postconditions, and reports residuals
  explicitly. Use targeted checks that do not recreate the resource being checked;
  fileservice access can materialize defaults.

## What the imported tests currently create

These describe the merged broker/runner tests, not the proposed toy-data tool.
The broker tracks account ownership and retries abandoned account cleanup;
tests register in-process cleanup hooks, which forced termination can prevent.
A bounded logical-operation journal is implemented for the managed RACM dataset.
Complete cross-service cleanup remains planned.

| File and function | Created or potentially materialized state | Current teardown |
| --- | --- | --- |
| `test_register.py`: `TestRegister.test_register` | Broker-reserved identity registered through login-portal, per-user project/role assignment and session token. | Runner releases the reservation; broker handles verified account cleanup and retries. Partial creation may require reconciliation/manual review. |
| `test_register.py`: `TestRegister.test_token` and subsequent authenticated RACM calls | RACM profile and public membership on first access. | None. |
| `test_api.py`: `TestApi.test_fileservice_basic_volumes`, `test_fileservice_tree`, `test_fileservice_upload_file` | Default volumes/directories can materialize on fileservice access. Upload creates a randomly named file under `Storage/{user}/persistent`. | Upload registers `deleteCreatedFile` before mutation. Default volumes/directories are not comprehensively removed. |
| `test_api.py`: `TestApi.test_racm_create_group` | Random group and owner membership. | Registers `deleteCreatedGroup` before creation. |
| `test_api.py`: `TestApi.test_compute_create_container` | Container in a selected existing domain/image, with `X-Description: NOTEBOOK`. | Registers `deleteCreatedContainer` after a successful response with a parsed ID. Ambiguous creation responses still need reconciliation. |
| `test_logout.py`: `TestLogout.test_logout` | Ends a separate brokered logout-fixture session. | Revocation is tested without invalidating other fixtures; runner/broker account cleanup is separate. |

The other current tests are read/validation checks, subject to lazy profile or
volume creation on the authenticated services they contact. Audit events may be
produced by both mutations and reads.

## Source references

- [Keystone account/project creation and deletion](../../../components/java/login-portal/src/org/sciserver/sso/keystone/KeystoneService.java)
  and [login-portal account API](../../../components/java/login-portal/src/org/sciserver/sso/controllers/ApiControllerV2.java).
- [Lazy RACM profiles](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/login/UserProfileSource.java),
  [UGM API](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/ugm/controller/UserManagementRESTController.java),
  [group operations](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/ugm/application/UsersAndGroupsManager.java),
  and [group membership mapping](../../../components/java/racm/src/main/java/edu/jhu/user/UserGroup.java).
- [RACM resource model](../../../components/java/racm/src/main/resources/RACM.vo-urp.xml).
- [Fileservice mutations and default-volume initialization](../../../components/java/fileservice/src/main/java/org/sciserver/springapp/fileservice/controller/ApiController.java),
  [STOREM API](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/storem/controller/FileServiceUserRequiredController.java),
  and [metadata deletion](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/storem/application/FileServiceRepository.java).
- [Compute API](../../../components/java/compute/src/org/sciserver/compute/controllers/ApiController.java)
  and [owner-facing compute operations](../../../components/java/compute/src/org/sciserver/compute/controllers/UiController.java).
- [JOBM API](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/jobm/controller/JOBMRESTController.java)
  and [RDB job API](../../../components/java/racm/src/main/java/org/sciserver/springapp/racm/jobm/controller/RDBJobRESTController.java).
- [Current integration test sources](..).

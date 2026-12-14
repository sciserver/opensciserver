# Managed toy compute

One fixture-owned compute domain runs a small disposable workload on the existing
Kubernetes cluster. No additional VM or host Docker daemon is required. The first
suite covers creation, execution and deletion; two-domain/group isolation and NFS
mount tests remain subsequent layers.

## Deploy and run

Build/publish `test-service`, `integration-tests`, `dashboard-build` and the new
`toy-compute` image, and use the newly built chart. CI's existing image publishing
step includes `toy-compute`; its source label uses `SOURCE_REPOSITORY` just like
test-service. For a manual image build:

```sh
export SOURCE_REPOSITORY=https://github.com/your-org/opensciserver
make toy-compute.image REPO=registry.example.org/opensciserver VTAG=your-tag
```

Enable these values in the Helm upgrade, retaining your installation's ordinary
saved values and matching image manifest:

```yaml
testService:
  toyCompute:
    enabled: true
    # Optional overrides; blank derives a separate namespace and public URL.
    namespace: ""
    publicUrl: ""
    image:
      repository: registry.example.org/opensciserver/toy-compute
      tag: your-tag
  computeCleanup:
    enabled: true
  racmCleanup:
    enabled: true
```

Blank compute cleanup URL/user/Secret overrides reuse the compute database
settings and existing password Secret. Dedicated credentials can be supplied with
`computeCleanup.jdbcUrl`, `user`, `passwordSecret`, `passwordKey`. Outside Helm use
`TEST_COMPUTE_CLEANUP_ENABLED`, `TEST_COMPUTE_JDBC_URL`, `TEST_COMPUTE_JDBC_USER`,
`TEST_COMPUTE_JDBC_PASSWORD`, `TEST_TOY_COMPUTE_IMAGE`,
`TEST_TOY_COMPUTE_NAMESPACE`, `TEST_TOY_COMPUTE_PUBLIC_URL`.

1. Populate the toy identity dataset in **Test Data**. Fileservice is not required
   for this first compute check.
2. Select **Check compute prerequisites**, then **Deploy / resume compute**.
   Read-only API discovery is not proof a workload can launch.
3. In **Tests → Compute**, run the suite or either individual check. The normal
   report records results. An individual lifecycle run includes readiness.
4. Inspect saved state under **Test Data → Inspect compute** if something fails.
   **Run / advance lifecycle check** is also available as a manual smoke probe;
   continue advancing until finished. It uses the same implementation as the suite.
5. Select **Remove toy compute** before removing toy storage or identities. If
   Kubernetes deletion is pending, wait for pods to terminate and retry removal.

CLI uses the same expiring broker protocol and runner/report contract:

```sh
python tests/integration/runner.py --suite compute \
  --broker-url https://sciserver.example.org/sciserver/test-service \
  --admin-token-file /path/to/protected-session-token \
  --report /path/to/report.json
```

Use `--test toy-compute.lifecycle` for one check. Compute and fileservice grants
refer to different generations; run their suites separately. The imported default
full run excludes both managed toy suites.

## Test claims

The cases live in `tests/integration/test_toy_compute.py`, class `TestToyCompute`.
The runner owns case selection, dependency expansion and final reporting. A fixed
broker probe performs observations requiring Kubernetes/SQL access; runners get
neither an administrator session nor Kubernetes/database credentials.

| ID | Function | Claims |
| --- | --- | --- |
| `toy-compute.ready` | `test_ready` | An expiring, explicitly authorized grant resolves to an active toy compute generation with a domain ID. This is configuration readiness, not a scheduling check. |
| `toy-compute.lifecycle` | `test_lifecycle` | The service logs in as the first ordinary toy user and creates an interactive container through the existing compute API. A pod becomes Ready; HTTP directly to its internal Service returns contract `toy-compute-v1`, calculation result 55 and the compute-supplied username. Ordinary-user deletion is requested; exact Kubernetes resources and the owned, soft-deleted history row are removed before the result passes. |

This does **not** establish ingress/cookie authentication, arbitrary command
execution, Jupyter compatibility, fileservice mounts, cross-user/domain isolation
or hostile-tenant isolation. The probe image has no shell/exec HTTP endpoint and
never reflects tokens, passwords, file contents or arbitrary environment variables.
A response with the wrong contract/result/username fails the test. A passing
calculation with pending cleanup is not a finished passing case.

The fixed probe saves intent and progress in the toy-data Secret. A creation
response lost in transit is reconciled against the exact fixture image and user.
Ambiguous/multiple rows block adoption. A new run cannot take over another active
probe; after a finished run it can start a fresh one. Disappeared runners/browsers
are handled by a 180-second probe lifetime and 30-second cleanup reconciliation.
Cleanup blockers retain ownership and diagnostics instead of erasing state.

## Cluster and deployment assumptions

No physical node names/IPs, distribution, cluster CIDR or StorageClass are baked
in. The following capabilities and conventions **are** requirements:

| Requirement | Existing toy fileservice | Toy compute |
| --- | --- | --- |
| Linux and NFS client support | Kubelet mounts native NFS; Ubuntu workers required `nfs-common` in smoke testing. | Not required by the initial unmounted compute probe. Later mounted workloads need compatible NFS tools on every eligible worker. |
| Networking | Host-side mounts reach the NFS ClusterIP on TCP 2049; pods reach RACM/login-portal/logging. | Compute reaches Kubernetes; test-service reaches compute/RACM/login-portal and the workload's Service on TCP 8888. The initial direct Service probe currently requires IPv4. NetworkPolicy/firewall rules can block these paths. |
| Pod security | Ganesha adds `DAC_READ_SEARCH`/`SYS_RESOURCE`; preparation changes ownership. Restricted admission is not universally compatible. | Admission must permit compute's generated pod, ConfigMap and any later NFS volumes. The current backend doesn't set a non-root securityContext, even though our image runs as UID/GID 1000; restrictive policies may require adaptation. |
| POSIX permissions | Export directories use UID/GID 1000, AUTH_SYS and root squashing. | The initial image uses UID/GID 1000. Later volume tests must verify actual file permissions rather than assuming a successful mount proves access. |
| Ephemeral storage | NFS backing is `emptyDir`; replacing its server requires resetting registrations. | Workloads are disposable and have no PVC. Compute must be removed before resetting dependent toy storage. |
| Ingress | Fileservice chart defaults to nginx, supports an override and emits nginx annotations. | Existing compute emits nginx auth annotations with no `ingressClassName`. The initial internal-HTTP test does not require a controller to accept that ingress and does not validate public routing. Real interactive routing requires explicit controller selection and cookie-auth validation. |
| Registry/architecture/capacity | Nodes can pull selected images and have resources. | The new image follows existing build platform settings. Use an image supporting your nodes' architecture. The first domain limits each workload to 128 MiB and one CPU, with overcommit factors 1. The admin API's `nanoCpus` field is written directly as whole CPU cores; the fixture accommodates that existing behavior. Existing compute does not add imagePullSecrets; use a publicly readable image or explicitly arrange node/namespace pull access. |
| RBAC and namespace setup | Test-service manages its own namespace. | Enabling the chart provisions a separate toy namespace, scoped compute ServiceAccount/Role, observer Role for test-service, credential Secret and ConfigMap. Helm's installer needs namespace/RBAC creation privileges. No ClusterRole is given to compute or test-service. |

The dedicated namespace must be exclusive to this fixture: unexpected workloads
block removal. The chart keeps the Namespace on uninstall to avoid implicitly
destroying active workloads; remove fixtures before uninstalling/disabling the
feature. Namespace/RBAC/ConfigMap infrastructure is owned by Helm and remains
after **Remove toy compute**, so the next population can reuse it. Do not point
the namespace override at an existing unrelated namespace.

The existing backend stores a Kubernetes token in compute's database. The chart
therefore supplies an explicit ServiceAccount token Secret scoped to the toy
namespace. It is long-lived, is never sent to runners/workloads and is revoked by
removing its infrastructure. This is distinct from test-service's rotating mounted
credential. During deployment test-service sets `automountServiceAccountToken=false`
on this isolated namespace's default ServiceAccount, because existing compute uses
that default account for workloads. Its Role can patch only that named account;
the workload receives no automatically mounted Kubernetes credential. The backend uses `Config.fromToken(..., false)`, disabling server
certificate verification; tests do not pretend this inherited behavior is verified
TLS. A cluster requiring expiring bound credentials needs backend adaptation.

The image honors these existing conventions:

- Container args are `/opt/startup.sh` followed by a generated public base path;
  `/bin/bash` is the image entrypoint and the fixed HTTP probe listens on 8888.
- Compute mounts `etc-sciserver-config-files` at `/etc/sciserver`. The initial
  image needs no configuration files, so the dedicated ConfigMap is empty.
- The image provides `/home/idies` and bash for the backend's token-injection
  convention, though this first probe does not request token injection.
- Even Kubernetes execution allocates a legacy database node/slot record. Setup
  creates one fixture-owned **logical** node and four slots (18001–18004), with
  empty Docker/proxy URLs. These empty strings are the existing registry's
  convention for absent endpoints; no node pinning, host ports or host daemons
  are required.

## Ownership, retries and teardown

Test-service records intent before creation, then calls existing compute admin
APIs for the domain, logical node/slots, image and Kubernetes registration. It
reconciles exact names, generation markers and IDs through SQL after ambiguous
responses, rather than blindly repeating inserts. RACM registration is matched by
name, marker, publisher ID and endpoint; the fixture grants only `createContainer`
on its image to the toy users. No public grants, mounts or second domain are
added in this first layer. A changed saved configuration requires removal first.

Removal verifies the probe's exact image/user/container identity, requests owner
API deletion, and checks Kubernetes Deployment, ReplicaSet, Service, ingress, Job and pod absence. Compute's existing delete
operation soft-deletes the row **before** deleting Kubernetes resources and
suppresses deletion errors; successful HTTP alone is insufficient. Remaining exact
resources are deleted with UID preconditions. Unknown objects are never swept.
Only after absence is verified does SQL purge that owned, soft-deleted container
row; any FK references block purging. This avoids accumulating test history that
would permanently prevent image/domain deletion.

RACM cleanup checks the domain's marker, endpoint, publisher ID and exact resource
context UUID, then transactionally removes its one-image context and grants in
foreign-key order. Unexpected jobs/COMPMs, mounts/resources or future references
block deletion, including CASCADE/SET NULL references. Shared users, groups,
actions, roles and context definitions are never deleted. Trusted, complete SQL
Server FK metadata and no custom cleanup-table triggers are required.

Finally, compute cleanup locks/checks exact registration identities and removes
owned bookkeeping slots/node, cluster, image and domain in one serializable
transaction. All declared incoming references, including cascading/future ones,
are checked. Known unconstrained RACM ownership links are checked explicitly too.
Unexpected rows block deletion; errors roll back; previews roll
back; missing exact rows allow retry. The MySQL account needs SELECT/DELETE
privileges and full schema metadata visibility. No schema migration is performed.

Kubernetes, MySQL and RACM SQL Server cannot share one transaction. Durable state
therefore remains until all phases finish, and retries verify prior work. The
operation journal records progress/blockers; a service restart does not constitute
successful cleanup. Existing compute/RACM services and client libraries are unchanged.

Slot reconciliation reads the verified fixture-owned node's database rows because
compute's legacy `GET /admin/slots` omits the last node. Deployment creates only
missing ports. Removal accepts duplicate ports within 18001–18004 left by earlier
retries, but checks every slot for references before deletion; unexpected ports
or references block cleanup and roll back the database transaction.

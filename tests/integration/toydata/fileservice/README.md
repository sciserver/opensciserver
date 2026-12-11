# Managed toy fileservice deployment

The Test Data dashboard pane can deploy, inspect and remove a dedicated fileservice
and ephemeral Ganesha NFS server. It uses the same dataset ownership Secret as the
identity layer; no new image build, PVC, external NFS server, or manual manifest
application is needed for the toy services themselves. The **test-service and
dashboard-build images and Helm chart must be updated** to expose this feature.

The fileservice image comes from the chart's existing `fileservice.image` values.
`testService.toyNfsImage` pins the public Ganesha image. The
[resource templates](resources.json) are packaged into test-service at build time.
Their NFS configuration is based on the [manual smoke test](../nfs-smoke/README.md),
which remains a separate experiment with its own namespace and cleanup.

## Scope of this step

This is deployment and registration, not the complete fileservice toy dataset:

- One Ganesha Deployment with disk-backed `emptyDir`, a ClusterIP Service, and
  `/toy` export, initially containing empty `Storage` and `Temporary` directories.
- One separate fileservice Deployment mounting that export at `/srv`, plus its
  ClusterIP Service and a configuration Secret. Both pods disable service-account
  token automounting. Ganesha uses the capabilities tested by the manual experiment;
  the fileservice runs as UID/GID 1000 with a read-only root filesystem and writable
  `/tmp` and data mounts.
- A unique RACM fileservice identifier, service capability and ownership marker
  generated and saved before resource creation. SQL reads verify this exact
  capability/marker/endpoint and the recorded registration ID on retries/deletion.
- Two root-volume registrations at `/srv/Storage/` and `/srv/Temporary/`.
  The admin group receives `fs_admin` on this toy resource context. Only declared
  dataset users receive `create` on the toy roots; the admin group receives `grant`
  for their administration. No public-group grant is added.
- A separate ingress path `/<prefix>/toy-fileservice/`; the existing fileservice's
  configuration and registration are not changed.

The [managed fileservice test suite](../../README.md#managed-toy-fileservice-suite)
creates temporary known files and shares to check cross-user authorization, then
removes its test resources. Persistently seeded toy contents and compute-domain
mount mappings remain subsequent work. Deployment itself does not log in as toy users
or create their user volumes. Normal fileservice requests may lazily create the
configured `persistent` and `scratch` defaults. The imported integration checks still
use their existing target/fixtures; the opt-in managed suite targets this toy deployment.

## Dashboard workflow

1. Populate the identity dataset until it is ready.
2. Select **Deploy / resume toy fileservice**. The service creates only missing,
   owned resources and completes registration/permission setup. Existing resource
   templates are not overwritten on a repeated click.
3. The pane polls readiness and shows pod statuses, deployment conditions and
   bounded per-pod Kubernetes events. This includes `FailedMount` messages. Missing
   event permissions are shown as `eventsUnavailable` rather than failing setup.
4. Once ready, the displayed endpoint is available through the existing ingress
   host. The readiness check is the fileservice's unauthenticated `/api/ping` probe;
   it is not an end-to-end user/volume/content test.
5. Select **Remove toy fileservice and storage** when finished. The UI continues
   the resumable removal until storage is absent. Then identities may be depopulated.

Every client node still needs NFS mount helpers/kernel support, such as Ubuntu's
`nfs-common`. There is no automatic host-package installation. Ganesha capabilities
must be permitted by cluster admission policy. Source CIDR/TLS/ingress-class settings
are inherited from the test-service ingress.

The generation and generated credentials persist in the dataset Secret across
service restarts. If the UI closes during removal, reopening it can resume the
recorded removal using the administrator's current session. Cleanup does not run
with an expired browser token: sign in again or call the API explicitly.

## Reset and cleanup behavior

Replacing the NFS pod loses its data. The service records the first observed ready
NFS pod UID and flags a later UID change as `reset-required`. It refuses to quietly
recreate registrations over that loss: remove and redeploy storage. The detection
starts when the UI/API first observes that ready pod, not before the initial
observation. Container restarts within the same pod retain `emptyDir`.

Removal first scales the toy fileservice to zero and waits for its pods to stop,
so it cannot keep creating volumes while cleanup runs. It then unregisters the
exact owned fileservice through RACM and checks SQL absence. Only after successful
unregistration does it remove the two Deployments, Services and configuration
Secret. Resource UID preconditions protect deletion; the ownership record remains
until all resources are absent, including when finalizers delay deletion.

RACM errors or ownership conflicts retain the state for inspection/retry. Existing
RACM unregister semantics remove that toy service's volume/permission registrations;
there is no arbitrary SQL deletion or change to existing services. Removing NFS
loses all files on its export. The dataset Secret and user credentials remain until
identity teardown succeeds. Account/group depopulation is blocked while a storage
record exists.

Rebuilds do not mutate an existing toy Deployment: remove/redeploy it explicitly
to pick up template or image changes. Close or stop any external consumers before
removal; the service quiesces only its own fileservice pods, not arbitrary compute
jobs. Snapshot/restore and transparent recovery of live NFS clients are out of scope.

## API and configuration

All use current RACM-verified administrator `X-Auth-Token` and no-store responses:

| Method | Endpoint | Action |
| --- | --- | --- |
| GET | `/api/test-data/storage` | Read readiness, reset/removal state and diagnostics. |
| POST | `/api/test-data/storage` | Deploy/resume the fixed toy fileservice resources. |
| DELETE | `/api/test-data/storage` | Advance removal; repeat while state is `removing`. |

POST/DELETE take no images, namespace, endpoint, command or resource names from the
caller. Namespace and names are derived from the test-service owner; images and
logging settings are supplied by Helm. For non-Helm deployment, the settings are
`TEST_TOY_FILESERVICE_IMAGE`, `TEST_TOY_NFS_IMAGE`, `TEST_TOY_LOG_HOST`,
`TEST_TOY_LOG_EXCHANGE`, and `TEST_TOY_LOG_QUEUE`, plus the existing broker, SQL and
image-pull-secret settings.

Kubernetes permissions are namespaced. As with Secret creation, RBAC cannot limit
Deployment/Service create by resource name. Reads, patches and deletion are scoped
to the generated toy names; pod/event list permissions support status inspection.
The API exposes no general Kubernetes resource-creation endpoint. Keep a single
replica of test-service for process-local mutation serialization.

The shared Java RACM client handles resource discovery and privilege reads.
Registration/deletion lack equivalent methods; grant updates have an absolute
`/resources` path in the current client that drops the deployment's RACM prefix.
Those operations use bounded, service-local HTTP calls to the existing APIs;
`clients/racm` is unchanged.

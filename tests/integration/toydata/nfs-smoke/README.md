# Ephemeral NFS smoke test

Two manifests, public images, no build and no test-service changes. This standalone
experiment creates only the dedicated `sciserver-nfs-smoke` namespace and resources
inside it. It does not register anything in RACM or alter the SciServer deployment.
Do not use an existing namespace for this experiment.

The server runs SIG Storage's standalone Ganesha V6.5 image with a VFS export
backed by disk-based `emptyDir`. NFSv4/TCP uses one Service port (2049); the export
is `/toy`. The Service is ClusterIP only, with no ingress or host ports. AUTH_SYS
and root squashing are configured; this is a cluster-internal disposable export,
not a SciServer authorization boundary. Ganesha runs as root with its upstream
example's additional `DAC_READ_SEARCH` and `SYS_RESOURCE` capabilities, rather
than `privileged: true`. Cluster admission policy must permit these capabilities.

Requirements: kubectl, envsubst (gettext), image pull access, two schedulable Linux
nodes, node-side NFS mount helpers/kernel support (for example Ubuntu's
`nfs-common`), and node networking that can reach ClusterIP Services. Client B has
required anti-affinity to client A: a single eligible node intentionally leaves
it Pending instead of claiming cross-node success. Use disk-backed `emptyDir`;
VFS requires filesystem file-handle support, which is part of what this experiment
checks on the actual nodes. Nothing installs packages on your nodes automatically.

## 0. Check the client nodes first

On **each node eligible to run an NFS client pod**, check:

```sh
command -v mount.nfs
```

If it is missing on Ubuntu/Debian, install the host-side client package there:

```sh
sudo apt-get update
sudo apt-get install -y nfs-common
command -v mount.nfs
```

Kubelet mounts the NFS volume on the node before starting the container. Installing
NFS utilities in the Ganesha or client image does not satisfy this prerequisite.
The server's successful startup does not establish that client nodes can mount it.

## 1. Start the server

Run from the repository root:

```sh
kubectl apply -f tests/integration/toydata/nfs-smoke/server.yaml
kubectl -n sciserver-nfs-smoke rollout status deployment/toy-nfs --timeout=3m
kubectl -n sciserver-nfs-smoke logs deployment/toy-nfs -c ganesha --tail=80
```

Readiness checks the listening TCP socket; the clients below verify the export.
The init container prepares the directory with UID/GID 1000:1000 and mode 2775.
Changing the ConfigMap requires a server rollout to take effect and loses data.

## 2. Apply the client manifest and check results

Use the Service's actual IP because Kubernetes mounts NFS on the node, where
cluster Service DNS names need not resolve. Substitute only the named variable:

```sh
export NFS_SERVER_IP=$(kubectl -n sciserver-nfs-smoke get service toy-nfs -o jsonpath='{.spec.clusterIP}')
test -n "$NFS_SERVER_IP"
envsubst '${NFS_SERVER_IP}' < tests/integration/toydata/nfs-smoke/clients.yaml | kubectl apply -f -

kubectl -n sciserver-nfs-smoke wait --for=jsonpath='{.status.phase}'=Succeeded \
  pod/toy-nfs-client-a pod/toy-nfs-client-b --timeout=5m
kubectl -n sciserver-nfs-smoke get pods -o wide
kubectl -n sciserver-nfs-smoke logs toy-nfs-client-a -c roundtrip
kubectl -n sciserver-nfs-smoke logs toy-nfs-client-b -c roundtrip
kubectl -n sciserver-nfs-smoke logs toy-nfs-client-b -c readonly-check
```

Expected: both clients `Succeeded` on different nodes and three `PASS` messages.
Do not wait for Pod `Ready`: these are finite checks and may finish before that
condition is observed. There are no automatic retries, so a failure remains visible.
Scripts have bounded waits and Pods have a 300-second active deadline; failed
mounts can require inspecting events rather than container logs.

The checks establish:

- A starts with an empty export, creates a file, and observes UID/GID 1000:1000
  and mode 640.
- B reads A's exact text and replaces the shared file with new text.
- A reads B's exact replacement and verifies the ownership/mode again, then
  acknowledges success back to B.
- A second container in B reads the shared contents through a read-only mount
  but cannot create a file there using the same UID/GID.

This tests close/reopen shared visibility and a client-side read-only mount. It
does not establish locking, throughput, crash consistency, other UID/GID access
rules, root-squash behavior, or SciServer user/group permissions. Those require
separate tests. No NFS mount options are forced: native Kubernetes inline NFS
mounts negotiate the available NFSv4 version, matching the interfaces already
used by SciServer.

## 3. Verify disposable storage and rerun

Keep the Service and remove clients first, so no test mounts remain while
resetting the server. Replacing its pod creates a new `emptyDir`:

```sh
kubectl -n sciserver-nfs-smoke delete pod toy-nfs-client-a toy-nfs-client-b --ignore-not-found --wait=true
kubectl -n sciserver-nfs-smoke rollout restart deployment/toy-nfs
kubectl -n sciserver-nfs-smoke rollout status deployment/toy-nfs --timeout=3m
```

Repeat section 2. A's empty-export assertion now verifies that previous test
files disappeared, and the round trip verifies that the replacement export works.
Reapplying completed clients alone will not rerun them. Recreating them without
resetting the server intentionally fails the empty-export check, preventing old
handshake files from yielding a false pass.

This tests deliberate reset with clients recreated, not transparent failover of
live NFS mounts. NFSv4 grace is disabled for this disposable experiment. A server
container restart inside the same pod retains `emptyDir`; only pod replacement
resets it. A manually replaced server with live clients may leave stale handles.

## Troubleshooting and cleanup

```sh
kubectl -n sciserver-nfs-smoke get pods -o wide
kubectl -n sciserver-nfs-smoke get events --sort-by=.lastTimestamp
kubectl -n sciserver-nfs-smoke describe pod toy-nfs-client-a
kubectl -n sciserver-nfs-smoke describe pod toy-nfs-client-b
kubectl -n sciserver-nfs-smoke logs deployment/toy-nfs -c ganesha --tail=100
kubectl -n sciserver-nfs-smoke logs deployment/toy-nfs -c prepare-export
```

`FailedMount` points to mount helpers, connectivity or export configuration;
Pending B can indicate the anti-affinity requirement. A Ganesha VFS error about
file handles or permission can indicate the backing filesystem, capabilities or
seccomp policy. Capture the actual errors before changing privileges. Merely
reaching TCP 2049 does not establish a functioning export.

### Observed first-run speedbumps (2026-12-03)

The first cluster run failed before any client container started. Both nodes
reported `FailedMount`, exit status 32, with:

```text
bad option; for several filesystems (e.g. nfs, cifs) you might need
 a /sbin/mount.<type> helper program.
```

Installing `nfs-common` on the client nodes resolved this failure. The pods had
already exceeded their 300-second active deadline, so installing the package did
not revive them: they needed deletion and recreation. The resulting
`DeadlineExceeded`, `ContainerStatusUnknown` and exit code 137 were consequences
of timing out before container startup, not evidence of an out-of-memory failure
in this run. Container logs were unavailable because the mounts never completed;
the useful evidence was in `kubectl describe pod` Events.

After fixing the nodes, run from this manifest directory:

```sh
kubectl -n sciserver-nfs-smoke delete pod toy-nfs-client-a toy-nfs-client-b --ignore-not-found
export NFS_SERVER_IP=$(kubectl -n sciserver-nfs-smoke get service toy-nfs -o jsonpath='{.spec.clusterIP}')
envsubst '${NFS_SERVER_IP}' < clients.yaml | kubectl apply -f -
```

Then repeat the wait/log commands from section 2. In this particular failure,
no server reset was necessary: neither client mounted or wrote any files. If a
client did start and create handshake files, use the reset procedure in section 3
instead, so stale files cannot contaminate the next result.

Ganesha also logged DBus `CRIT` messages about the missing system bus socket, then
continued to `NFS SERVER INITIALIZED`. Those messages did not prevent this smoke
test from passing; this test does not exercise the DBus management interface.
They were separate from the client nodes' missing mount helpers.

After installing the node packages and recreating the clients, the operator
reported **all three PASS messages**. This validates the initial shared-file,
UID/GID/mode and read-only-mount checks on that cluster. It does not record a
successful server-replacement/reset test; run section 3 separately to verify that
claim. No change to the server's privileges was needed to resolve this failure.

### Cleanup

Delete the dedicated namespace to remove server, clients, Service and ConfigMap:

```sh
kubectl delete namespace sciserver-nfs-smoke
```

No PVCs, PVs, StorageClasses, hostPath volumes, or cluster-scoped RBAC are created.
The namespace deletion loses all exported data.

## Upstream references

- [SIG Storage base image build](https://github.com/kubernetes-sigs/nfs-ganesha-server-and-external-provisioner/blob/master/deploy/base/Dockerfile)
  installs under `/usr/local` and builds the case-sensitive `V6.5` tag. We invoke
  `ganesha.nfsd` explicitly; this image is a base image, not a configured server.
- [SIG Storage example capabilities](https://github.com/kubernetes-sigs/nfs-ganesha-server-and-external-provisioner/blob/master/deploy/kubernetes/deployment.yaml).
- [Ganesha V6.5 VFS example](https://github.com/nfs-ganesha/nfs-ganesha/blob/V6.5/src/config_samples/vfs.conf)
  and [configuration reference](https://github.com/nfs-ganesha/nfs-ganesha/blob/V6.5/src/doc/man/ganesha-core-config.rst).

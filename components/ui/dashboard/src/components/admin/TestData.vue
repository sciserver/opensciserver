<template>
  <section>
    <h3>Test Data</h3>
    <p>One managed dataset of users, groups and accepted memberships. Generated credentials persist until complete teardown.</p>
    <div v-if="error" class="alert alert-danger" role="alert">{{ error }}</div>
    <label for="toy-data-declaration">Dataset declaration (JSON)</label>
    <textarea id="toy-data-declaration" v-model="declaration" class="form-control" rows="14" :disabled="busy || exists" />
    <p v-if="exists">The declaration is fixed until teardown completes. Populate reuses credentials and checks existing resources.</p>
    <button class="btn btn-primary" :disabled="busy || !declaration" @click="populate">Populate</button>
    <button class="btn btn-default" :disabled="busy" @click="refresh">Inspect / refresh</button>
    <button class="btn btn-danger" :disabled="busy || !exists || storage.state !== 'absent'" @click="teardown">Depopulate</button>
    <button class="btn btn-default" :disabled="busy || !exists" @click="reveal">Reveal credentials</button>
    <button v-if="credentials" class="btn btn-default" @click="credentials = null">Hide credentials</button>
    <p v-if="busy">Working. If the request times out, inspect before retrying; saved ownership records are retained.</p>
    <p v-if="dataset">Dataset state: <strong>{{ dataset.state }}</strong></p>
    <table v-if="credentials" class="table">
      <thead><tr><th>Logical user</th><th>Username</th><th>Password</th></tr></thead>
      <tbody><tr v-for="user in credentials" :key="user.name"><td>{{ user.name }}</td><td>{{ user.username }}</td><td><code>{{ user.password }}</code></td></tr></tbody>
    </table>
    <section v-if="exists">
      <h4>Toy fileservice and ephemeral NFS storage</h4>
      <p>Deploy a separate fileservice using disposable storage. Removing it deletes its RACM registrations and all toy files.</p>
      <p>Client nodes need host-side NFS tools (Ubuntu: nfs-common). Startup failures appear below.</p>
      <p>Storage state: <strong>{{ storage.state }}</strong></p>
      <p v-if="storage.message" class="alert alert-warning">{{ storage.message }}</p>
      <p v-if="storage.state === 'reset-required'" class="alert alert-warning">
        The NFS pod was replaced. Remove and redeploy toy storage to reset its registrations and contents.
      </p>
      <button class="btn btn-primary" :disabled="busy || dataset.state !== 'ready' || storage.operation === 'removing'"
              @click="deployStorage">Deploy / resume toy fileservice</button>
      <button class="btn btn-danger" :disabled="busy || storage.state === 'absent'" @click="removeStorage">
        Remove toy fileservice and storage
      </button>
      <button class="btn btn-default" :disabled="busy" @click="refresh">Refresh status</button>
      <p v-if="storage.endpoint">Endpoint: <code>{{ storage.endpoint }}</code></p>
      <p v-if="storage.state !== 'absent'">Remove storage before depopulating the identity dataset.</p>
      <details v-if="storage.state !== 'absent'">
        <summary class="btn btn-default">Deployment and pod diagnostics</summary><pre>{{ storage }}</pre>
      </details>
    </section>
    <section>
      <h4>Toy compute deployment</h4>
      <p>One fixture-owned domain in a dedicated Kubernetes namespace. Remove compute before toy storage or identities.</p>
      <button class="btn btn-primary" :disabled="computeBusy || !exists" @click="manageCompute('post')">Deploy / resume compute</button>
      <button class="btn btn-danger" :disabled="computeBusy || !exists" @click="manageCompute('delete')">Remove toy compute</button>
      <button class="btn btn-default" :disabled="computeBusy || !exists" @click="manageCompute('get')">Inspect compute</button>
      <button class="btn btn-default" :disabled="computeBusy || !exists" @click="manageCompute('post', '/probe')">Run / advance lifecycle check</button>
      <p>The lifecycle check advances on each click: ordinary-user creation, startup, fixed calculation and verified cleanup.
        Continue until finished. Retained errors and ownership survive service restarts.</p>
      <pre v-if="computeFixture">{{ computeFixture }}</pre>
      <h4>Toy compute prerequisites</h4>
      <p>Read-only discovery of compute admin APIs. Enable the toy compute Helm infrastructure before deployment.</p>
      <button class="btn btn-default" :disabled="computeBusy" @click="inspectCompute">Check compute prerequisites</button>
      <p v-if="computeError" class="alert alert-warning">{{ computeError }}</p>
      <template v-if="compute">
        <p>{{ compute.message }}</p>
        <table class="table">
          <thead><tr><th>Check</th><th>Status</th><th>Details</th></tr></thead>
          <tbody><tr v-for="check in compute.checks" :key="check.name">
            <td>{{ check.name }}</td><td>{{ check.status }}</td>
            <td>{{ check.detail || ('Existing records: ' + check.records) }}</td>
          </tr></tbody>
        </table>
      </template>
    </section>
    <template v-if="exists">
      <h4>Users: recorded state, observed presence and cleanup blockers</h4>
      <pre>{{ dataset.users }}</pre>
      <h4>Groups and memberships: recorded state and SQL observations</h4>
      <pre>{{ dataset.groups }}</pre>
      <button class="btn btn-default" :aria-expanded="journalVisible ? 'true' : 'false'"
              aria-controls="toy-data-journal" @click="journalVisible = !journalVisible">
        {{ journalVisible ? 'Hide operation journal' : 'Show operation journal' }}
      </button>
      <pre v-if="journalVisible" id="toy-data-journal">{{ dataset.operations }}</pre>
    </template>
  </section>
</template>

<script>
import axios from 'axios';

export default {
  name: 'TestData',
  data: () => ({ computeFixture: null, compute: null, computeError: '', computeBusy: false, declaration: '', dataset: null, credentials: null, error: '', busy: false, alive: true, journalVisible: false, storageTimer: null }),
  computed: {
    exists() { return this.dataset && this.dataset.state !== 'absent'; },
    storage() { return (this.dataset && this.dataset.storage) || { state: 'absent' }; },
  },
  async mounted() {
    try {
      const definition = await this.request('get', '/definition');
      if (!this.alive) return;
      this.declaration = JSON.stringify(definition, null, 2);
      await this.inspect();
    } catch (error) { if (this.alive) this.error = this.explain(error); }
  },
  beforeDestroy() { this.alive = false; this.credentials = null; clearTimeout(this.storageTimer); },
  methods: {
    async request(method, suffix = '', data) {
      if (!/^\/(?!\/)(?:[^?#]*\/)?dashboard\/?$/.test(DASHBOARD_CONTEXT_PATH)) throw new Error('Invalid dashboard path');
      const root = DASHBOARD_CONTEXT_PATH.replace(/\/dashboard\/?$/, '/test-service/api/test-data');
      const response = await axios({
        method,
        url: root + suffix,
        data,
        timeout: 120000,
        headers: { 'X-Auth-Token': this.$store.state.token },
      });
      return response.data;
    },
    explain(error) {
      const response = error.response;
      if (response && response.status === 401) return 'Session expired. Sign in again.';
      if (response && response.status === 403) return 'Administrator access is required.';
      return (response && response.data && response.data.message) || 'Operation did not complete. Inspect state and retry; credentials and ownership remain saved.';
    },
    async manageCompute(method, suffix = '') {
      if (method === 'delete' && !window.confirm('Remove the toy compute domain, probe and registrations?')) return;
      this.computeBusy = true;
      this.computeError = '';
      try {
        const result = await this.request(method, `/compute${suffix}`);
        if (this.alive) this.computeFixture = result;
      } catch (error) {
        if (this.alive) this.computeError = this.explain(error);
      } finally { if (this.alive) this.computeBusy = false; }
    },
    async inspectCompute() {
      this.computeBusy = true;
      this.computeError = '';
      try {
        const result = await this.request('get', '/compute/preflight');
        if (this.alive) this.compute = result;
      } catch (error) {
        if (this.alive) this.computeError = this.explain(error);
      } finally { if (this.alive) this.computeBusy = false; }
    },
    async refresh() {
      this.busy = true;
      this.error = '';
      try { await this.inspect(); } catch (error) { this.error = this.explain(error); } finally { this.busy = false; }
    },
    async inspect() {
      this.credentials = null;
      const dataset = await this.request('get');
      if (!this.alive) return;
      this.dataset = dataset;
      if (dataset.spec) this.declaration = JSON.stringify(dataset.spec, null, 2);
      this.scheduleStorage(dataset.storage);
    },
    async perform(method, suffix, data) {
      clearTimeout(this.storageTimer);
      this.busy = true;
      this.error = '';
      this.credentials = null;
      try {
        await this.request(method, suffix, data);
        if (this.alive) await this.inspect();
      } catch (error) {
        if (this.alive) {
          this.error = this.explain(error);
          try { await this.inspect(); } catch (ignored) { /* Retain the original operation error. */ }
          // Inspection can schedule another deletion; a failed operation requires an explicit retry.
          clearTimeout(this.storageTimer);
        }
      } finally { if (this.alive) this.busy = false; }
    },
    scheduleStorage(storage) {
      clearTimeout(this.storageTimer);
      if (!this.alive || !storage) return;
      if (storage.operation === 'removing' || storage.state === 'removing') {
        this.storageTimer = setTimeout(() => this.perform('delete', '/storage'), 5000);
      } else if (storage.state === 'provisioning') {
        this.storageTimer = setTimeout(() => this.pollStorage(), 5000);
      }
    },
    async pollStorage() {
      try {
        const storage = await this.request('get', '/storage');
        if (!this.alive) return;
        this.dataset = Object.assign({}, this.dataset, { storage });
        this.scheduleStorage(storage);
      } catch (error) { if (this.alive) this.error = this.explain(error); }
    },
    async deployStorage() { await this.perform('post', '/storage'); },
    async removeStorage() {
      if (!window.confirm('Remove the toy fileservice, its volume registrations and all ephemeral toy files?')) return;
      await this.perform('delete', '/storage');
    },
    async populate() {
      let spec;
      try { spec = JSON.parse(this.declaration); } catch (error) { this.error = 'Declaration must be valid JSON.'; return; }
      await this.perform('post', '/populate', spec);
    },
    async teardown() {
      if (!window.confirm('Delete this dataset’s owned groups, memberships and users? Dependent resources can block cleanup.')) return;
      await this.perform('delete', '');
    },
    async reveal() {
      this.error = '';
      try {
        const credentials = await this.request('get', '/credentials');
        if (this.alive) this.credentials = credentials;
      } catch (error) { if (this.alive) this.error = this.explain(error); }
    },
  },
};
</script>

<style scoped>
summary.btn { display: inline-block; margin-bottom: 0.5em; cursor: pointer; }
details { margin-bottom: 0.5em; }
textarea, code { font-family: monospace; }
button { margin: 0.5em 0.5em 0.5em 0; }
pre { white-space: pre-wrap; max-height: 28em; overflow: auto; }
</style>

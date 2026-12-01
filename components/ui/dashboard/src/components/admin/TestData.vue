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
    <button class="btn btn-danger" :disabled="busy || !exists" @click="teardown">Depopulate</button>
    <button class="btn btn-default" :disabled="busy || !exists" @click="reveal">Reveal credentials</button>
    <button v-if="credentials" class="btn btn-default" @click="credentials = null">Hide credentials</button>
    <p v-if="busy">Working. If the request times out, inspect before retrying; saved ownership records are retained.</p>
    <p v-if="dataset">Dataset state: <strong>{{ dataset.state }}</strong></p>
    <table v-if="credentials" class="table">
      <thead><tr><th>Logical user</th><th>Username</th><th>Password</th></tr></thead>
      <tbody><tr v-for="user in credentials" :key="user.name"><td>{{ user.name }}</td><td>{{ user.username }}</td><td><code>{{ user.password }}</code></td></tr></tbody>
    </table>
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
  data: () => ({ declaration: '', dataset: null, credentials: null, error: '', busy: false, alive: true, journalVisible: false }),
  computed: { exists() { return this.dataset && this.dataset.state !== 'absent'; } },
  async mounted() {
    try {
      const definition = await this.request('get', '/definition');
      if (!this.alive) return;
      this.declaration = JSON.stringify(definition, null, 2);
      await this.inspect();
    } catch (error) { if (this.alive) this.error = this.explain(error); }
  },
  beforeDestroy() { this.alive = false; this.credentials = null; },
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
    },
    async perform(method, suffix, data) {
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
        }
      } finally { if (this.alive) this.busy = false; }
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
textarea, code { font-family: monospace; }
button { margin: 0.5em 0.5em 0.5em 0; }
pre { white-space: pre-wrap; max-height: 28em; overflow: auto; }
</style>

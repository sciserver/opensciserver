<template>
  <div class="container-fluid">
    <h2>Integration Tests</h2>
    <div v-if="!isAdmin" class="alert alert-info">Administrator access is required.</div>
    <template v-else>
      <ul class="nav nav-tabs">
        <li :class="{ active: tab === 'tests' }"><a href="#" @click.prevent="tab = 'tests'">Tests</a></li>
        <li :class="{ active: tab === 'data' }"><a href="#" @click.prevent="tab = 'data'">Test Data</a></li>
      </ul>
      <test-data v-if="tab === 'data'" />
      <div v-show="tab === 'tests'">
      <p>Tests modify this deployment. Toy-data setup and removal are managed on the Test Data tab.
        Running an individual test automatically includes its prerequisites.</p>
      <div v-if="error" class="alert alert-danger" role="alert">{{ error }}</div>
      <section v-for="suite in suites" :key="suite.id" class="panel panel-default">
        <div class="panel-heading"><h3 class="panel-title">{{ suite.name }}</h3></div>
        <div class="panel-body">
          <p>{{ suite.description }}</p>
          <ul class="list-group">
            <li v-for="test in suite.tests" :key="test.id" class="list-group-item">
              <strong>{{ test.name }}</strong>
              <span v-if="!suite.run" class="label label-default">Planned</span>
              <p>{{ test.description }}</p>
              <button v-if="suite.run" class="btn btn-default" :disabled="busy"
                      :aria-label="'Run ' + test.name" @click="start(suite.run, test.id)">Run test</button>
            </li>
          </ul>
          <button v-if="suite.run" class="btn btn-primary" :disabled="busy" @click="start(suite.run)">
            Run {{ suite.name }} suite
          </button>
          <p v-else class="text-muted">These tests are not implemented yet; this suite cannot be run.</p>
        </div>
      </section>
      <p>The imported full run includes older identity, fileservice and compute checks. It requires its own
        fileservice and compute fixtures and does not target the managed toy fileservice.</p>
      <button class="btn btn-default" :disabled="busy" @click="start('full')">Run imported tests</button>
      <button class="btn btn-default" :disabled="busy" @click="refresh">Refresh runs</button>
      <ul>
        <li v-for="run in runs" :key="run.id">
          <a href="#" @click.prevent="open(run.id)">{{ run.createdAt }} — {{ run.test || run.suite }}</a> ({{ run.state }})
        </li>
      </ul>
      <section v-if="current">
        <h3>Run {{ current.id }}</h3>
        <p>Execution: {{ current.state }}; exit code: {{ current.exitCode == null ? 'pending' : current.exitCode }};</p>
        <p>Account cleanup: {{ current.cleanup }}; report: {{ current.reportStatus }}</p>
        <button v-if="!terminal" class="btn btn-warning" :disabled="busy" @click="cancel">Cancel</button>
        <div v-if="current.reportStatus !== 'pending' && current.reportStatus !== 'available'" class="alert alert-warning">
          A valid report is unavailable. Inspect pod status and logs; this is not a passing result.
        </div>
        <template v-if="current.report">
          <h4>Outcome: {{ current.report.outcome }}</h4>
          <p v-if="current.report.runnerError" class="alert alert-danger">{{ current.report.runnerError }}</p>
          <table class="table table-striped">
            <thead><tr><th>Test</th><th>Result</th><th>Seconds</th><th>Details</th></tr></thead>
            <tbody>
              <tr v-for="test in current.report.tests" :key="test.id">
                <td>{{ test.name }}</td><td>{{ test.status }}</td>
                <td>{{ test.durationSeconds.toFixed(3) }}</td><td><pre v-if="test.detail">{{ test.detail }}</pre></td>
              </tr>
            </tbody>
          </table>
        </template>
        <details><summary class="btn btn-default">Pod status</summary><pre>{{ current.podStatus || current.conditions }}</pre></details>
        <details><summary class="btn btn-default">Raw runner logs</summary><pre>{{ current.logs }}</pre></details>
        <details>
          <summary class="btn btn-default">Service logs</summary>
          <p>Fetch bounded runner, toy fileservice and RACM logs for this run. Logs may include concurrent requests.</p>
          <button class="btn btn-default" :disabled="logsBusy" @click="loadLogs">Load / refresh logs</button>
          <p v-if="logsError" class="alert alert-warning">{{ logsError }}</p>
          <template v-if="serviceLogs">
            <p>{{ serviceLogs.since }} — {{ serviceLogs.until }}</p>
            <p>{{ serviceLogs.note }}</p>
            <details v-for="(source, index) in serviceLogs.sources" :key="index">
              <summary class="btn btn-default">{{ source.service }} — {{ source.pod || 'unavailable' }} {{ source.container }}</summary>
              <pre v-if="source.command">{{ source.command }}</pre>
              <p v-if="source.error" class="alert alert-warning">{{ source.error }}</p>
              <pre v-else>{{ source.logs || 'No retained log lines in this time window.' }}</pre>
            </details>
          </template>
        </details>
      </section>
      </div>
    </template>
  </div>
</template>

<script>
import axios from 'axios';
import TestData from './TestData';

export default {
  name: 'IntegrationTests',
  components: { TestData },
  data: () => ({
    tab: 'tests',
    runs: [],
    current: null,
    busy: false,
    logsBusy: false,
    logsError: '',
    serviceLogs: null,
    error: '',
    timer: null,
    generation: 0,
    suites: [
      {
        id: 'identity',
        name: 'Identity',
        run: 'account-lifecycle',
        description: 'Verify account creation and complete identity cleanup across Keystone and RACM. Requires RACM cleanup enabled.',
        tests: [{
          id: 'identity.lifecycle',
          name: 'Account creation and deletion',
          description: 'Create a broker-owned account and RACM public profile, verify their expected state, then delete and confirm the Keystone user/project and RACM profile are absent.',
        }],
      },
      {
        id: 'compute',
        name: 'Compute',
        run: 'compute',
        description: 'Run a fixed lifecycle check on the managed toy domain. Requires populated toy identities and active toy compute; no toy fileservice is required yet.',
        tests: [
          { id: 'toy-compute.ready', name: 'Compute fixture readiness', description: 'Verify an expiring, generation-bound grant to the managed compute fixture.' },
          { id: 'toy-compute.lifecycle', name: 'Compute create, execute and delete', description: 'Create as an ordinary toy user, verify a ready workload and fixed calculation/username through internal HTTP, then confirm workload and test-history removal. Ingress, mounts and domain isolation are later checks.' },
        ],
      },
      {
        id: 'fileservice',
        name: 'Fileservice',
        run: 'fileservice',
        description: 'Check volume ownership, file operations and sharing on the managed toy fileservice using ordinary toy users and groups. Requires ready toy data and storage; tests remove their temporary volumes and groups.',
        tests: [
          { id: 'toy-fileservice.ready', name: 'Fixture readiness', description: 'Verify the toy identities, group owner/member/non-member configuration and root create permissions before running dependent checks.' },
          { id: 'toy-fileservice.volume-creation', name: 'Volume creation permissions', description: 'Dataset users can create private volumes on toy roots; RACM denies volume registration by an ordinary user without the root create permission.' },
          { id: 'toy-fileservice.owner-crud', name: 'Owner file operations', description: 'Owners can create, read, update and delete files in their own volumes, with exact contents verified.' },
          { id: 'toy-fileservice.private-isolation', name: 'Private volume isolation', description: 'Other users cannot read or modify private files. Denied mutations leave the original contents unchanged.' },
          { id: 'toy-fileservice.group-sharing', name: 'Group sharing', description: 'Group members can perform the granted file operations; non-members cannot. Read-only shares deny writes and deletes.' },
          { id: 'toy-fileservice.individual-sharing', name: 'Individual sharing', description: 'A share to one user grants only the specified actions and does not grant access to other users.' },
          { id: 'toy-fileservice.revocation', name: 'Share and membership revocation', description: 'Removing a share or group membership removes the access it supplied, while independent grants remain effective.' },
          { id: 'toy-fileservice.grant-isolation', name: 'Sharing privilege boundaries', description: 'File read/write access alone does not allow recipients to reshare, elevate privileges or delete the volume.' },
          { id: 'toy-fileservice.path-isolation', name: 'Path and copy/move isolation', description: 'Traversal paths and copy/move operations cannot bypass volume permissions.' },
        ],
      },
    ],
  }),
  computed: {
    isAdmin() { return this.$store.getters.isAdmin; },
    terminal() { return this.current && ['finished', 'cancelled'].indexOf(this.current.state) !== -1; },
  },
  watch: {
    isAdmin: {
      immediate: true,
      handler(admin) {
        if (admin) this.refresh();
        else this.stop();
      },
    },
  },
  beforeDestroy() { this.stop(); },
  methods: {
    stop() { this.generation += 1; clearTimeout(this.timer); },
    async request(method, suffix = '', data) {
      if (!/^\/(?!\/)(?:[^?#]*\/)?dashboard\/?$/.test(DASHBOARD_CONTEXT_PATH)) {
        throw new Error('Cannot determine the test-service path.');
      }
      const root = DASHBOARD_CONTEXT_PATH.replace(/\/dashboard\/?$/, '/test-service/api/test-runs');
      const response = await axios({
        method,
        url: root + suffix,
        data,
        timeout: 25000,
        headers: { 'X-Auth-Token': this.$store.state.token },
      });
      return response.data;
    },
    explain(error) {
      const status = error.response && error.response.status;
      if (status === 401) return 'Session expired. Sign in again.';
      if (status === 403) return 'Administrator access is required.';
      const message = error.response && error.response.data && error.response.data.message;
      if (typeof message === 'string' && message.trim()) return `${message.slice(0, 2000)} (HTTP ${status}).`;
      if (status === 409) return 'Run could not start. Refresh runs and Test Data status, then retry.';
      return status ? `Test-service request failed (HTTP ${status}).` : 'Could not connect to test-service.';
    },
    async refresh() {
      if (!this.isAdmin) return;
      const generation = this.generation;
      try {
        const runs = await this.request('get');
        if (generation === this.generation) { this.runs = runs; this.error = ''; }
      } catch (error) {
        if (generation === this.generation) this.error = this.explain(error);
      }
    },
    async start(suite, test) {
      this.busy = true;
      const generation = this.generation;
      try {
        const selection = test ? { suite, test } : { suite };
        const run = await this.request('post', '', selection);
        if (generation === this.generation) { this.open(run.id); this.refresh(); }
      } catch (error) {
        if (generation === this.generation) this.error = this.explain(error);
      } finally { this.busy = false; }
    },
    open(id) {
      this.stop(); this.current = null; this.serviceLogs = null; this.logsError = ''; this.logsBusy = false;
      this.poll(id, this.generation);
    },
    async loadLogs() {
      const generation = this.generation;
      const id = this.current.id;
      this.logsBusy = true;
      this.logsError = '';
      try {
        const logs = await this.request('get', `/${encodeURIComponent(id)}/logs`);
        if (generation === this.generation) this.serviceLogs = logs;
      } catch (error) {
        if (generation === this.generation) this.logsError = this.explain(error);
      } finally { if (generation === this.generation) this.logsBusy = false; }
    },
    async poll(id, generation) {
      try {
        const run = await this.request('get', `/${encodeURIComponent(id)}`);
        if (generation !== this.generation) return;
        this.current = run;
        this.error = '';
        if (['finished', 'cancelled'].indexOf(run.state) === -1 || run.cleanup !== 'deleted') {
          this.timer = setTimeout(() => this.poll(id, generation), 5000);
        } else this.refresh();
      } catch (error) {
        if (generation === this.generation) this.error = this.explain(error);
      }
    },
    async cancel() {
      this.busy = true;
      try {
        const id = this.current.id;
        await this.request('delete', `/${encodeURIComponent(id)}`);
        this.open(id);
      } catch (error) { this.error = this.explain(error); } finally { this.busy = false; }
    },
  },
};
</script>

<style scoped>
summary.btn { display: inline-block; margin-bottom: 0.5em; cursor: pointer; }
details { margin-bottom: 0.5em; }
pre { white-space: pre-wrap; word-break: break-word; max-height: 24em; overflow: auto; }
button { margin-right: 0.5em; margin-bottom: 0.5em; }
</style>

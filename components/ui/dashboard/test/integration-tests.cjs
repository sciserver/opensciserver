const assert = require('assert');
const fs = require('fs');
const vm = require('vm');
const compiler = require('vue-template-compiler');
const source = fs.readFileSync('src/components/admin/IntegrationTests.vue', 'utf8');
const parsed = compiler.parseComponent(source);
assert.deepStrictEqual(compiler.compile(parsed.template.content).errors, []);
assert(!source.includes('v-html'), 'Reports and logs must be rendered as escaped text');
const checks = [];

checks.push((async () => {
  const calls = [];
  const sandbox = {
    module: { exports: {} },
    transport: async request => { calls.push(request); return { data: [] }; },
    DASHBOARD_CONTEXT_PATH: '/test/dashboard/',
    setTimeout, clearTimeout,
  };
  vm.runInNewContext(parsed.script.content.replace("import axios from 'axios';", 'const axios = transport;')
    .replace("import TestData from './TestData';", 'const TestData = {};')
    .replace('export default', 'module.exports ='), sandbox);
  const component = sandbox.module.exports;
  const explain = component.methods.explain;
  assert(explain({ response: { status: 409, data: { message: 'Run abc is still active' } } })
    .includes('Run abc is still active'));
  assert(explain({ response: { status: 502, data: { message: 'Kubernetes rejected POST jobs (HTTP 403)' } } })
    .includes('Kubernetes rejected POST jobs (HTTP 403)'));
  assert(explain({ response: { status: 409, data: '<html>proxy error</html>' } }).includes('Refresh runs'));
  assert.strictEqual(explain({ response: { status: 401, data: { message: 'internal detail' } } }),
    'Session expired. Sign in again.');
  const suites = component.data().suites;
  assert.strictEqual(suites.find(suite => suite.id === 'fileservice').run, 'fileservice');
  const catalog = JSON.parse(fs.readFileSync('../../../tests/integration/contract/catalog.json', 'utf8'));
  const toyIds = catalog.tests.filter(test => test.id.startsWith('toy-fileservice.')).map(test => test.id);
  const shownIds = Array.from(suites.find(suite => suite.id === 'fileservice').tests, test => test.id);
  assert.deepStrictEqual(shownIds.sort(), toyIds.sort(), 'Fileservice panel must list every implemented check');
  const computeIds = Array.from(suites.find(suite => suite.id === 'compute').tests, test => test.id);
  assert.deepStrictEqual(computeIds.sort(), catalog.tests.filter(test => test.id.startsWith('toy-compute.'))
    .map(test => test.id).sort());
  suites.forEach(suite => {
    assert(suite.description.trim());
    suite.tests.forEach(test => assert(test.description.trim()));
  });
  const context = { $store: { state: { token: 'current-session' } } };
  await component.methods.request.call(context, 'get');
  assert.strictEqual(calls[0].url, '/test/test-service/api/test-runs');
  assert.strictEqual(calls[0].headers['X-Auth-Token'], 'current-session');
  sandbox.DASHBOARD_CONTEXT_PATH = '//foreign.example/dashboard';
  await assert.rejects(component.methods.request.call(context, 'get'));
  assert.strictEqual(calls.length, 1);

  const launch = {
    generation: 0, request: async (method, suffix, selection) => {
      assert.strictEqual(selection.suite, 'fileservice');
      assert.strictEqual(selection.test, 'toy-fileservice.owner-crud');
      return { id: 'selected-run' };
    },
    open: id => assert.strictEqual(id, 'selected-run'), refresh: () => {},
  };
  await component.methods.start.call(launch, 'fileservice', 'toy-fileservice.owner-crud');
  assert.strictEqual(launch.busy, false);
  assert(source.includes('@click="start(suite.run, test.id)"'));

  const logView = {
    generation: 0, current: { id: 'selected-run' },
    request: async (method, path) => {
      assert.strictEqual(path, '/selected-run/logs');
      return { sources: [] };
    },
  };
  await component.methods.loadLogs.call(logView);
  assert.strictEqual(logView.serviceLogs.sources.length, 0);
  assert.strictEqual(logView.logsBusy, false);
  let finishLogs;
  logView.request = () => new Promise(resolve => { finishLogs = resolve; });
  const loadingLogs = component.methods.loadLogs.call(logView);
  logView.generation += 1;
  logView.serviceLogs = null;
  finishLogs({ sources: ['stale'] });
  await loadingLogs;
  assert.strictEqual(logView.serviceLogs, null, 'Old run logs must not appear in another run');

  let complete;
  const stale = {
    generation: 0, current: null,
    request: () => new Promise(resolve => { complete = resolve; }),
  };
  const pending = component.methods.poll.call(stale, 'run', 0);
  component.methods.stop.call(stale);
  complete({ state: 'finished', cleanup: 'deleted' });
  await pending;
  assert.strictEqual(stale.current, null, 'Navigation must ignore an in-flight polling response');
  console.log('Integration UI template, routing, session header and polling checks passed.');
})());

checks.push((async () => {
  const dataSource = fs.readFileSync('src/components/admin/TestData.vue', 'utf8');
  const parsedData = compiler.parseComponent(dataSource);
  assert.deepStrictEqual(compiler.compile(parsedData.template.content).errors, []);
  assert(!dataSource.includes('v-html'));
  const calls = [];
  const sandbox = {
    module: { exports: {} }, DASHBOARD_CONTEXT_PATH: '/test/dashboard/',
    setTimeout, clearTimeout,
    transport: async request => { calls.push(request); return { data: { state: 'absent' } }; },
  };
  vm.runInNewContext(parsedData.script.content.replace("import axios from 'axios';", 'const axios = transport;')
    .replace('export default', 'module.exports ='), sandbox);
  const component = sandbox.module.exports;
  const context = { $store: { state: { token: 'current-admin' } }, alive: true, credentials: ['old-secret'] };
  context.request = component.methods.request.bind(context);
  context.scheduleStorage = component.methods.scheduleStorage.bind(context);
  await component.methods.inspect.call(context);
  assert.strictEqual(context.credentials, null, 'Refreshing hides revealed credentials');
  assert.strictEqual(calls[0].url, '/test/test-service/api/test-data');
  assert.strictEqual(calls[0].headers['X-Auth-Token'], 'current-admin');
  assert(!calls.some(call => call.url.endsWith('/credentials')), 'Inspection must not fetch passwords');
  await component.methods.inspectCompute.call(context);
  assert.strictEqual(calls[calls.length - 1].url, '/test/test-service/api/test-data/compute/preflight');
  assert.strictEqual(calls[calls.length - 1].method, 'get');
  assert.strictEqual(context.computeBusy, false);
  assert.strictEqual(context.compute.state, 'absent');
  await component.methods.manageCompute.call(context, 'post');
  assert.strictEqual(calls[calls.length - 1].url, '/test/test-service/api/test-data/compute');
  await component.methods.manageCompute.call(context, 'post', '/probe');
  assert.strictEqual(calls[calls.length - 1].url, '/test/test-service/api/test-data/compute/probe');
  assert.strictEqual(context.computeBusy, false);
  context.request = async (method, suffix) => { calls.push({ method, suffix }); return [{ password: 'revealed' }]; };
  await component.methods.reveal.call(context);
  assert.strictEqual(context.credentials[0].password, 'revealed');
  assert.strictEqual(calls[calls.length - 1].suffix, '/credentials');
  component.beforeDestroy.call(context);
  assert.strictEqual(context.credentials, null);
  let complete;
  context.alive = true;
  context.request = () => new Promise(resolve => { complete = resolve; });
  const pending = component.methods.reveal.call(context);
  component.beforeDestroy.call(context);
  complete([{ password: 'late' }]);
  await pending;
  assert.strictEqual(context.credentials, null, 'Leaving the pane ignores in-flight credential responses');
  sandbox.DASHBOARD_CONTEXT_PATH = '//foreign.example/dashboard';
  await assert.rejects(component.methods.request.call(context, 'get'));
  const storageCalls = [];
  context.perform = async (method, suffix) => { storageCalls.push({ method, suffix }); };
  sandbox.window = { confirm: () => true };
  await component.methods.deployStorage.call(context);
  await component.methods.removeStorage.call(context);
  assert.strictEqual(storageCalls[0].method, 'post');
  assert.strictEqual(storageCalls[0].suffix, '/storage');
  assert.strictEqual(storageCalls[1].method, 'delete');
  assert.strictEqual(storageCalls[1].suffix, '/storage');
  sandbox.window.confirm = () => false;
  await component.methods.removeStorage.call(context);
  assert.strictEqual(storageCalls.length, 2, 'Declining storage removal must not issue a request');
  context.alive = true;
  context.request = async () => { throw new Error('RACM rejected removal'); };
  context.explain = () => 'removal failed';
  let retried = false;
  context.inspect = async () => {
    context.storageTimer = setTimeout(() => { retried = true; }, 0);
  };
  await component.methods.perform.call(context, 'delete', '/storage');
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.strictEqual(retried, false, 'Inspection after failure must not restart deletion retries');
  assert.strictEqual(context.error, 'removal failed');
  assert.strictEqual(context.busy, false);
  console.log('Test Data template, admin header, credential reveal/hiding and stale response checks passed.');
})());

// Vue's compiler can retain runtime handles; exit after all asynchronous assertions settle.
Promise.all(checks).then(() => process.exit(0), error => { console.error(error); process.exit(1); });

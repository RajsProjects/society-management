'use strict';

/**
 * Deterministic regression tests for frontend runtime API URL configuration
 * (frontend/config.js + frontend/api.js + frontend/index.html load order).
 *
 * Run with: node frontend/_test-api-config.js
 */
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const configSource = fs.readFileSync(path.join(__dirname, 'config.js'), 'utf8').replace(/\r\n/g, '\n');
const apiSource = fs.readFileSync(path.join(__dirname, 'api.js'), 'utf8').replace(/\r\n/g, '\n');
const appSource = fs.readFileSync(path.join(__dirname, 'app.js'), 'utf8').replace(/\r\n/g, '\n');
const indexHtml = fs.readFileSync(path.join(__dirname, 'index.html'), 'utf8').replace(/\r\n/g, '\n');

const EXPECTED_RENDER_API = 'https://society-management-api-jys1.onrender.com/api/v1';

function createApiEnv(opts) {
  const options = opts || {};
  const store = new Map(Object.entries(options.storage || {}));
  const fetchCalls = [];
  const consoleErrors = [];
  const events = [];

  const sandbox = {
    console: {
      log: () => {},
      warn: () => {},
      error: (...args) => consoleErrors.push(args.join(' '))
    },
    Date,
    Math,
    JSON,
    String,
    Object,
    Array,
    Error,
    Promise,
    URL,
    URLSearchParams,
    AbortController,
    setTimeout,
    clearTimeout,
    CustomEvent: function (type, cfg) {
      this.type = type;
      this.detail = cfg ? cfg.detail : undefined;
    },
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k)
    },
    location: options.location || { protocol: 'http:', hostname: 'localhost', port: '5500', origin: 'http://localhost:5500' },
    fetch: async (url, init) => {
      fetchCalls.push({ url, init: init || {} });
      if (options.fetchImpl) return options.fetchImpl(url, init);
      return {
        ok: true,
        status: 200,
        headers: { get: () => 'trace-test' },
        text: async () => JSON.stringify({ ok: true })
      };
    },
    dispatchEvent: (evt) => events.push(evt)
  };
  if (options.androidBridge) {
    sandbox.AndroidBridge = options.androidBridge;
  }
  if (options.presetGlobal !== undefined) {
    sandbox.SAMAAJ_API_BASE = options.presetGlobal;
  }
  sandbox.window = sandbox;

  if (options.loadConfig !== false) {
    vm.runInNewContext(configSource, sandbox);
  }
  vm.runInNewContext(apiSource, sandbox);

  return { sandbox, store, fetchCalls, consoleErrors, events };
}

const tests = [];
function test(name, fn) {
  tests.push({ name, fn });
}

test('localhost and loopback hosts keep local dev API resolution and probe dev candidates', async () => {
  for (const host of ['localhost', '127.0.0.1', '[::1]', '::1', '0.0.0.0']) {
    const env = createApiEnv({
      location: { protocol: 'http:', hostname: host, port: '5500', origin: 'http://' + host + ':5500' },
      fetchImpl: async (url) => ({
        ok: url === 'http://localhost:8080/api/v1/health',
        status: url === 'http://localhost:8080/api/v1/health' ? 200 : 503,
        headers: { get: () => null },
        text: async () => '{}'
      })
    });
    assert.strictEqual(env.sandbox.SAMAAJ_API_BASE, undefined, host + ' must not force Render URL');
    assert.strictEqual(env.sandbox.Api.baseUrl(), 'http://localhost:8081/api/v1');
    assert.strictEqual(env.sandbox.Api.configError(), null);
    const discovered = await env.sandbox.Api.discoverBase();
    assert.strictEqual(discovered, 'http://localhost:8080/api/v1');
    assert(env.fetchCalls.length > 0, 'localhost should probe dev candidates');
  }

  // file:// origin behaves as local dev too.
  const fileEnv = createApiEnv({
    location: { protocol: 'file:', hostname: '', port: '', origin: 'null' }
  });
  assert.strictEqual(fileEnv.sandbox.SAMAAJ_API_BASE, undefined);
  assert.strictEqual(fileEnv.sandbox.Api.baseUrl(), 'http://localhost:8081/api/v1');
});

test('Cloudflare Pages production and preview hosts resolve to Render API without probing localhost', async () => {
  for (const host of ['civiclink.pages.dev', 'abc123.civiclink.pages.dev', 'app.civiclink.in']) {
    const env = createApiEnv({
      location: { protocol: 'https:', hostname: host, port: '', origin: 'https://' + host }
    });
    assert.strictEqual(env.sandbox.SAMAAJ_API_BASE, EXPECTED_RENDER_API);
    assert.strictEqual(env.sandbox.Api.baseUrl(), EXPECTED_RENDER_API);
    assert.strictEqual(env.sandbox.Api.configError(), null);
    const discovered = await env.sandbox.Api.discoverBase();
    assert.strictEqual(discovered, EXPECTED_RENDER_API);
    assert.strictEqual(env.fetchCalls.length, 0, host + ' must never probe localhost/LAN IPs');
  }

  // Host-injected SAMAAJ_API_BASE (e.g. preview override) is respected and trailing slash trimmed.
  const overrideEnv = createApiEnv({
    location: { protocol: 'https:', hostname: 'preview.civiclink.pages.dev', port: '', origin: 'https://preview.civiclink.pages.dev' },
    presetGlobal: 'https://staging-api.example.com/api/v1///'
  });
  assert.strictEqual(overrideEnv.sandbox.SAMAAJ_API_BASE, 'https://staging-api.example.com/api/v1///');
  assert.strictEqual(overrideEnv.sandbox.Api.baseUrl(), 'https://staging-api.example.com/api/v1');
});

test('index.html loads config.js before api.js and avoids duplicate hardcoded production URLs', () => {
  const configIdx = indexHtml.indexOf('<script src="config.js"></script>');
  const apiIdx = indexHtml.indexOf('<script src="api.js"></script>');
  assert(configIdx > 0, 'index.html must load config.js');
  assert(apiIdx > configIdx, 'config.js must load strictly before api.js');
  assert(!indexHtml.includes('api.samaaj.in'), 'Stale api.samaaj.in preset must be removed');
  const expectedRenderHost = new URL(EXPECTED_RENDER_API).hostname.toLowerCase();
  assert(expectedRenderHost.length > 0, 'Expected production hostname must be non-empty');
  assert.strictEqual(
    indexHtml.toLowerCase().split(expectedRenderHost).length - 1,
    0,
    'Production URL must live only in config.js'
  );
  assert.strictEqual(
    apiSource.toLowerCase().split(expectedRenderHost).length - 1,
    0,
    'api.js must not duplicate the production URL'
  );
  assert.strictEqual(
    configSource.toLowerCase().split(expectedRenderHost).length - 1,
    1,
    'config.js must define the expected production URL once'
  );
});

test('missing production configuration fails clearly without falling back to same-origin /api/v1', async () => {
  const env = createApiEnv({
    loadConfig: false,
    location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' }
  });
  assert.strictEqual(env.sandbox.Api.baseUrl(), '');
  assert(env.sandbox.Api.configError().includes('window.SAMAAJ_API_BASE'));
  assert(env.consoleErrors.length >= 1, 'Missing prod config must log a clear console error');

  await assert.rejects(
    () => env.sandbox.Api.get('/users/me'),
    (err) => err && err.name === 'ApiError' && err.status === 0 && /not configured/i.test(err.message)
  );
  assert.strictEqual(await env.sandbox.Api.testConnection(), false);
  assert.strictEqual(await env.sandbox.Api.discoverBase(), '');
  assert.strictEqual(env.fetchCalls.length, 0, 'Must never issue fetch to relative /api/v1 when unconfigured');
});

test('invalid API URL configurations are rejected cleanly without sending requests', async () => {
  const badValues = [
    '',
    '   ',
    '/api/v1',
    'not-a-url',
    'javascript:alert(1)',
    'ftp://example.com/api/v1',
    'https://user:pass@example.com/api/v1',
    'https://example.com/api/v1?foo=bar',
    'https://example.com/api/v1#frag',
    'https://example.com',
    'https://example.com/',
    'https://example.com/api/v1/../v2',
    'https://example.com/api/v1/./sub',
    'https://example.com/api/%2e%2e/evil',
    'https://example.com\\api\\v1',
    'http://insecure.example.com/api/v1',
    'http://localhost:8081/api/v1',
    'http://127.0.0.1:8081/api/v1'
  ];

  for (const bad of badValues) {
    const env = createApiEnv({
      loadConfig: false,
      presetGlobal: bad,
      location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' }
    });
    assert.strictEqual(env.sandbox.Api.baseUrl(), '', 'Bad URL must not become cached base: ' + JSON.stringify(bad));
    assert(env.sandbox.Api.configError(), 'Bad URL must produce configError: ' + JSON.stringify(bad));
    await assert.rejects(() => env.sandbox.Api.get('/societies/me'), (err) => err && err.name === 'ApiError');
    assert.strictEqual(env.fetchCalls.length, 0, 'Bad URL must never call fetch: ' + JSON.stringify(bad));
  }

  // Invalid localStorage override fails cleanly on localhost.
  const lsEnv = createApiEnv({
    location: { protocol: 'http:', hostname: 'localhost', port: '5500', origin: 'http://localhost:5500' },
    storage: { samaaj_api_url: '/api/v1' }
  });
  assert.strictEqual(lsEnv.sandbox.Api.baseUrl(), '');
  assert(lsEnv.sandbox.Api.configError().includes('localStorage.samaaj_api_url'));
  assert.strictEqual(await lsEnv.sandbox.Api.discoverBase(), '');
  assert.strictEqual(lsEnv.fetchCalls.length, 0);

  // Localhost accepts valid local override via setBaseUrl() and persists it.
  const localValid = createApiEnv({
    location: { protocol: 'http:', hostname: 'localhost', port: '5500', origin: 'http://localhost:5500' }
  });
  localValid.sandbox.Api.setBaseUrl('HTTP://LocalHost:8080/api/v1///');
  assert.strictEqual(localValid.sandbox.Api.baseUrl(), 'http://localhost:8080/api/v1');
  assert.strictEqual(localValid.store.get('samaaj_api_url'), 'http://localhost:8080/api/v1');
  assert.throws(() => localValid.sandbox.Api.setBaseUrl('javascript:void(0)'));
});

test('production ignores localStorage overrides and blocks setBaseUrl() overrides', async () => {
  for (const stale of ['http://localhost:8081/api/v1', 'https://attacker.example.com/api/v1', '/api/v1']) {
    const env = createApiEnv({
      location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' },
      storage: { samaaj_api_url: stale }
    });
    assert.strictEqual(env.sandbox.Api.baseUrl(), EXPECTED_RENDER_API, 'Stale override must be ignored: ' + stale);
    assert.strictEqual(env.sandbox.Api.configError(), null);
    assert.strictEqual(await env.sandbox.Api.discoverBase(), EXPECTED_RENDER_API);
    assert.strictEqual(env.fetchCalls.length, 0, 'Must not probe stale override on prod');
    await env.sandbox.Api.get('/users/me');
    assert.strictEqual(env.fetchCalls[0].url, EXPECTED_RENDER_API + '/users/me');
    assert.throws(() => env.sandbox.Api.setBaseUrl('http://localhost:8081/api/v1'), /disabled on deployed hosts/i);
    assert.strictEqual(env.sandbox.Api.baseUrl(), EXPECTED_RENDER_API);
  }
});

test('canonical URL normalization handles case, default ports, trailing slashes, and custom prefixes', () => {
  const mixed = createApiEnv({
    loadConfig: false,
    presetGlobal: 'HTTPS://Society-Management-Api-Jys1.OnRender.Com:443/api/v1///',
    location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' }
  });
  assert.strictEqual(mixed.sandbox.Api.baseUrl(), EXPECTED_RENDER_API);

  const customPrefix = createApiEnv({
    loadConfig: false,
    presetGlobal: 'https://staging.example.com/custom/v2/',
    location: { protocol: 'https:', hostname: 'preview.civiclink.pages.dev', port: '', origin: 'https://preview.civiclink.pages.dev' }
  });
  assert.strictEqual(customPrefix.sandbox.Api.baseUrl(), 'https://staging.example.com/custom/v2');
});

test('Cloudflare Pages production and preview ignore AndroidBridge and use window.SAMAAJ_API_BASE', async () => {
  for (const host of ['civiclink.pages.dev', 'abc123.civiclink.pages.dev', 'app.civiclink.in']) {
    let bridgeCalls = 0;
    const env = createApiEnv({
      location: { protocol: 'https:', hostname: host, port: '', origin: 'https://' + host },
      storage: { samaaj_api_url: 'http://localhost:8081/api/v1' },
      androidBridge: {
        getBackendHost: () => {
          bridgeCalls++;
          return 'https://android-override.example.com/api/v1';
        }
      }
    });
    assert.strictEqual(env.sandbox.Api.baseUrl(), EXPECTED_RENDER_API, host + ' must use Render API over AndroidBridge');
    assert.strictEqual(env.sandbox.Api.configError(), null);
    assert.strictEqual(await env.sandbox.Api.discoverBase(), EXPECTED_RENDER_API);
    assert.strictEqual(bridgeCalls, 0, host + ' must not invoke AndroidBridge.getBackendHost()');
    assert.strictEqual(env.fetchCalls.length, 0, host + ' must never probe localhost/LAN endpoints');
    await env.sandbox.Api.get('/users/me');
    assert.strictEqual(env.fetchCalls[0].url, EXPECTED_RENDER_API + '/users/me');

    // Even a throwing AndroidBridge cannot break Cloudflare initialization or override config.
    const throwEnv = createApiEnv({
      location: { protocol: 'https:', hostname: host, port: '', origin: 'https://' + host },
      androidBridge: { getBackendHost: () => { throw new Error('bridge error'); } }
    });
    assert.strictEqual(throwEnv.sandbox.Api.baseUrl(), EXPECTED_RENDER_API);
    assert.strictEqual(throwEnv.sandbox.Api.configError(), null);
  }

  // Host-injected preview SAMAAJ_API_BASE still wins over AndroidBridge.
  const previewCustom = createApiEnv({
    location: { protocol: 'https:', hostname: 'preview.civiclink.pages.dev', port: '', origin: 'https://preview.civiclink.pages.dev' },
    presetGlobal: 'https://staging-api.example.com/api/v1/',
    androidBridge: { getBackendHost: () => 'https://localhost:8081/api/v1' }
  });
  assert.strictEqual(previewCustom.sandbox.Api.baseUrl(), 'https://staging-api.example.com/api/v1');

  // Missing production config still fails closed even when AndroidBridge returns a valid URL.
  let missingBridgeCalls = 0;
  const missingWithBridge = createApiEnv({
    loadConfig: false,
    location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' },
    androidBridge: {
      getBackendHost: () => {
        missingBridgeCalls++;
        return 'https://android-override.example.com/api/v1';
      }
    }
  });
  assert.strictEqual(missingWithBridge.sandbox.Api.baseUrl(), '');
  assert(missingWithBridge.sandbox.Api.configError().includes('window.SAMAAJ_API_BASE'));
  assert.strictEqual(missingBridgeCalls, 0);
  await assert.rejects(() => missingWithBridge.sandbox.Api.get('/users/me'), (err) => err && err.name === 'ApiError');
  assert.strictEqual(missingWithBridge.fetchCalls.length, 0);
});

test('local development and native Android preserve AndroidBridge behavior and throwing bridge fails cleanly', async () => {
  // Local dev accepts AndroidBridge (and localStorage still takes precedence when explicitly set).
  const localBridge = createApiEnv({
    location: { protocol: 'http:', hostname: 'localhost', port: '5500', origin: 'http://localhost:5500' },
    androidBridge: { getBackendHost: () => 'http://10.26.241.63:8081/api/v1' },
    fetchImpl: async (url) => ({
      ok: url === 'http://10.26.241.63:8081/api/v1/health',
      status: url === 'http://10.26.241.63:8081/api/v1/health' ? 200 : 503,
      headers: { get: () => null },
      text: async () => '{}'
    })
  });
  assert.strictEqual(localBridge.sandbox.Api.baseUrl(), 'http://10.26.241.63:8081/api/v1');
  assert.strictEqual(await localBridge.sandbox.Api.discoverBase(), 'http://10.26.241.63:8081/api/v1');

  const localLsWins = createApiEnv({
    location: { protocol: 'http:', hostname: 'localhost', port: '5500', origin: 'http://localhost:5500' },
    storage: { samaaj_api_url: 'http://localhost:8080/api/v1' },
    androidBridge: { getBackendHost: () => 'http://10.26.241.63:8081/api/v1' }
  });
  assert.strictEqual(localLsWins.sandbox.Api.baseUrl(), 'http://localhost:8080/api/v1');

  // Actual native Android MainActivity.java origin (file:///android_asset/www/index.html) retains existing behavior.
  const androidFile = createApiEnv({
    location: { protocol: 'file:', hostname: '', pathname: '/android_asset/www/index.html', port: '', origin: 'null' },
    androidBridge: { getBackendHost: () => 'http://10.26.241.63:8081/api/v1/' }
  });
  assert.strictEqual(androidFile.sandbox.SAMAAJ_API_BASE, undefined);
  assert.strictEqual(androidFile.sandbox.Api.baseUrl(), 'http://10.26.241.63:8081/api/v1');

  const androidFileThrow = createApiEnv({
    location: { protocol: 'file:', hostname: '', pathname: '/android_asset/www/index.html', port: '', origin: 'null' },
    androidBridge: { getBackendHost: () => { throw new Error('bridge error'); } }
  });
  assert.strictEqual(androidFileThrow.sandbox.Api.baseUrl(), '');
  assert(androidFileThrow.sandbox.Api.configError().includes('AndroidBridge'));
  assert.strictEqual(await androidFileThrow.sandbox.Api.discoverBase(), '');
  assert.strictEqual(androidFileThrow.fetchCalls.length, 0);

  // Android WebViewAssetLoader origin allows AndroidBridge (HTTPS required) and ignores localStorage.
  const bridgeAssets = createApiEnv({
    location: { protocol: 'https:', hostname: 'appassets.androidplatform.net', port: '', origin: 'https://appassets.androidplatform.net' },
    storage: { samaaj_api_url: 'http://localhost:8081/api/v1' },
    androidBridge: { getBackendHost: () => 'HTTPS://Android-Api.Example.Com/api/v1/' }
  });
  assert.strictEqual(bridgeAssets.sandbox.Api.baseUrl(), 'https://android-api.example.com/api/v1');

  const bridgeAssetsHttpRejected = createApiEnv({
    location: { protocol: 'https:', hostname: 'appassets.androidplatform.net', port: '', origin: 'https://appassets.androidplatform.net' },
    androidBridge: { getBackendHost: () => 'http://10.26.241.63:8081/api/v1' }
  });
  assert.strictEqual(bridgeAssetsHttpRejected.sandbox.Api.baseUrl(), '');
  assert(bridgeAssetsHttpRejected.sandbox.Api.configError().includes('HTTPS'));

  const bridgeAssetsThrow = createApiEnv({
    location: { protocol: 'https:', hostname: 'appassets.androidplatform.net', port: '', origin: 'https://appassets.androidplatform.net' },
    androidBridge: { getBackendHost: () => { throw new Error('bridge error'); } }
  });
  assert.strictEqual(bridgeAssetsThrow.sandbox.Api.baseUrl(), '');
  assert(bridgeAssetsThrow.sandbox.Api.configError().includes('AndroidBridge'));
  await assert.rejects(() => bridgeAssetsThrow.sandbox.Api.get('/users/me'), (err) => err && err.name === 'ApiError');
});

test('saveApiBaseConfig displays visible floating toast for empty input and prod override rejection', async () => {
  const start = appSource.indexOf('  window.saveApiBaseConfig = async function () {');
  const end = appSource.indexOf('\n  // ── Auto-initialize ──', start);
  assert(start > 0 && end > start, 'Could not locate saveApiBaseConfig in app.js');
  const fnSource = appSource.slice(start, end);

  const floatingToasts = [];
  const hiddenAuthToasts = [];
  const input = { value: '   ' };
  let closed = 0;
  let updated = 0;
  const sandbox = {
    window: null,
    document: { getElementById: (id) => (id === 'apiBaseInput' ? input : null) },
    showFloatingToast: (msg, type) => floatingToasts.push({ msg, type }),
    showToast: (msg, type) => hiddenAuthToasts.push({ msg, type }),
    closeModal: () => { closed++; },
    Api: {
      setBaseUrl: () => { throw new Error('API base URL overrides are disabled on deployed hosts.'); }
    }
  };
  sandbox.window = sandbox;
  sandbox.updateApiStatusIndicator = async () => { updated++; };
  vm.runInNewContext(fnSource, sandbox);

  // Empty URL must use visible floating toast, not hidden authToast.
  await sandbox.saveApiBaseConfig();
  assert.strictEqual(hiddenAuthToasts.length, 0, 'Must not write to hidden authToast');
  assert.strictEqual(floatingToasts.length, 1);
  assert.strictEqual(floatingToasts[0].type, 'error');
  assert(floatingToasts[0].msg.includes('valid API URL'));
  assert.strictEqual(closed, 0);
  assert.strictEqual(updated, 0);

  // Production override rejection must also surface via visible floating toast.
  input.value = 'http://localhost:8081/api/v1';
  await sandbox.saveApiBaseConfig();
  assert.strictEqual(floatingToasts.length, 2);
  assert.strictEqual(floatingToasts[1].type, 'error');
  assert(floatingToasts[1].msg.includes('disabled on deployed hosts'));
  assert.strictEqual(closed, 0);
});

test('request URL construction normalizes slashes and query parameters against Render backend', async () => {
  const env = createApiEnv({
    location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' }
  });

  await env.sandbox.Api.get('complaints', { page: 0, status: 'OPEN', empty: '', skipNull: null, skipUndef: undefined });
  assert.strictEqual(env.fetchCalls[0].url, EXPECTED_RENDER_API + '/complaints?page=0&status=OPEN');

  await env.sandbox.Api.post('/auth/login', { email: 'a@b.test', password: 'pw' });
  assert.strictEqual(env.fetchCalls[1].url, EXPECTED_RENDER_API + '/auth/login');
  assert.strictEqual(env.fetchCalls[1].init.method, 'POST');
  assert.strictEqual(env.fetchCalls[1].init.headers['Content-Type'], 'application/json');
});

test('authentication headers, trace headers, and 401 signaling work identically against Render backend', async () => {
  const env = createApiEnv({
    location: { protocol: 'https:', hostname: 'civiclink.pages.dev', port: '', origin: 'https://civiclink.pages.dev' },
    storage: { samaaj_token: 'jwt-prod-token' },
    fetchImpl: async () => ({
      ok: false,
      status: 401,
      headers: { get: () => 'server-trace-1' },
      text: async () => JSON.stringify({ message: 'Expired' })
    })
  });

  await assert.rejects(
    () => env.sandbox.Api.get('/users/me'),
    (err) => err && err.status === 401 && err.traceId === 'server-trace-1'
  );
  const call = env.fetchCalls[0];
  assert.strictEqual(call.url, EXPECTED_RENDER_API + '/users/me');
  assert.strictEqual(call.init.headers['Authorization'], 'Bearer jwt-prod-token');
  assert(call.init.headers['X-Trace-Id'] && call.init.headers['X-Trace-Id'].startsWith('web-'));
  assert.strictEqual(call.init.headers['X-Request-Id'], call.init.headers['X-Trace-Id']);
  assert.strictEqual(env.events.length, 1);
  assert.strictEqual(env.events[0].type, 'samaaj:unauthorized');
  assert.strictEqual(env.events[0].detail.token, 'jwt-prod-token');
  assert.strictEqual(env.store.has('samaaj_token'), false);
});

let completedAll = false;
process.on('beforeExit', () => {
  if (!completedAll) {
    console.error('INCOMPLETE: event loop drained before all tests finished');
    process.exit(1);
  }
});

(async () => {
  let passed = 0;
  for (const t of tests) {
    await t.fn();
    passed++;
    console.log('PASS - ' + t.name);
  }
  completedAll = true;
  console.log(`\nALL ${passed}/${tests.length} API CONFIG TESTS PASSED`);
})().catch((err) => {
  console.error('FAIL:', err);
  process.exit(1);
});

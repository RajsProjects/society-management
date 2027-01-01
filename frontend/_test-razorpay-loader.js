'use strict';

/**
 * Deterministic, zero-dependency fake-timer regression tests for the full
 * loadRazorpayCheckout() and startPlanCheckout() lifecycle in frontend/app.js.
 *
 * Run with: node frontend/_test-razorpay-loader.js
 */
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const appSource = fs.readFileSync(path.join(__dirname, 'app.js'), 'utf8').replace(/\r\n/g, '\n');

const apiSource = fs.readFileSync(path.join(__dirname, 'api.js'), 'utf8').replace(/\r\n/g, '\n');

function extractBillingHarnessSource() {
  const supportLineStart = appSource.indexOf("  const SUPPORT_EMAIL = '");
  const supportLineEnd = appSource.indexOf('\n', supportLineStart);
  const emptyStateStart = appSource.indexOf('  function createEmptyWorkspaceState() {');
  const emptyStateEnd = appSource.indexOf('\n  let state = createEmptyWorkspaceState();', emptyStateStart);
  const catalogStart = appSource.indexOf('const SUBSCRIPTION_PLAN = {');
  const profileStart = appSource.indexOf('/* -------------------------------------------------------------------------\n     PROFILE & SECURITY');
  const billingStart = appSource.indexOf('/* -------------------------------------------------------------------------\n     PLAN & BILLING');
  const userMgmtStart = appSource.indexOf('/* -------------------------------------------------------------------------\n     USER MANAGEMENT');
  const logoutStart = appSource.indexOf('  window.logout = function () {');
  const logoutEnd = appSource.indexOf('\n  };', logoutStart) + '\n  };'.length;
  const loadersStart = appSource.indexOf('  async function loadComplaints(page) {');
  const loadersEnd = appSource.indexOf('\n  /**\n   * Loads every live collection the workspace renders.', loadersStart);
  const adminLoaderStart = appSource.indexOf('  async function loadAdminUsers(page) {');
  const adminLoaderEnd = appSource.indexOf('\n  window.reloadAdminUsers = async function (page) {', adminLoaderStart);
  const platformSocStart = appSource.indexOf('  async function loadPlatformSocieties() {');
  const platformSocEnd = appSource.indexOf('\n  async function fetchLivePlatformMetrics() {', platformSocStart);
  const platformMetricsStart = appSource.indexOf('  async function fetchLivePlatformMetrics() {');
  const platformMetricsEnd = appSource.indexOf('\n  // Society Admin Broadcast App', platformMetricsStart);
  const joinCodeStart = appSource.indexOf('  async function lookupJoinCode(code, fallbackName) {');
  const joinCodeEnd = appSource.indexOf('\n  // Propose Issue', joinCodeStart);
  const toastStart = appSource.indexOf('  let toastTimer = null;');
  const toastEnd = appSource.indexOf('\n  /**\n   * Surfaces an API failure', toastStart);
  const unauthStart = appSource.indexOf("  window.addEventListener('samaaj:unauthorized', function (event) {");
  const unauthEnd = appSource.indexOf('\n  });', unauthStart) + '\n  });'.length;
  const bootstrapStart = appSource.indexOf('  async function bootstrapPortal() {');
  const showAuthStart = appSource.indexOf('  function showAuthScreen(message) {');
  assert(supportLineStart > 0 && supportLineEnd > supportLineStart, 'Could not locate SUPPORT_EMAIL');
  assert(emptyStateStart > 0 && emptyStateEnd > emptyStateStart, 'Could not locate createEmptyWorkspaceState');
  assert(catalogStart > 0 && profileStart > catalogStart, 'Could not locate billing state block');
  assert(billingStart > profileStart && userMgmtStart > billingStart, 'Could not locate billing logic block');
  assert(logoutStart > 0 && logoutEnd > logoutStart, 'Could not locate logout');
  assert(loadersStart > 0 && loadersEnd > loadersStart, 'Could not locate domain loaders');
  assert(adminLoaderStart > 0 && adminLoaderEnd > adminLoaderStart, 'Could not locate loadAdminUsers');
  assert(platformSocStart > 0 && platformSocEnd > platformSocStart, 'Could not locate platform societies loader');
  assert(platformMetricsStart > 0 && platformMetricsEnd > platformMetricsStart, 'Could not locate fetchLivePlatformMetrics');
  assert(joinCodeStart > 0 && joinCodeEnd > joinCodeStart, 'Could not locate lookupJoinCode');
  assert(toastStart > 0 && toastEnd > toastStart, 'Could not locate floating toast block');
  assert(unauthStart > 0 && unauthEnd > unauthStart, 'Could not locate samaaj:unauthorized listener');
  assert(bootstrapStart > 0 && showAuthStart > bootstrapStart, 'Could not locate bootstrapPortal/enterPortal');
  return (
    appSource.slice(supportLineStart, supportLineEnd) + '\n' +
    appSource.slice(emptyStateStart, emptyStateEnd) + '\n' +
    appSource.slice(catalogStart, profileStart) + '\n' +
    appSource.slice(billingStart, userMgmtStart) + '\n' +
    appSource.slice(bootstrapStart, showAuthStart) + '\n' +
    appSource.slice(logoutStart, logoutEnd) + '\n' +
    appSource.slice(loadersStart, loadersEnd) + '\n' +
    appSource.slice(adminLoaderStart, adminLoaderEnd) + '\n' +
    appSource.slice(platformSocStart, platformSocEnd) + '\n' +
    appSource.slice(platformMetricsStart, platformMetricsEnd) + '\n' +
    appSource.slice(joinCodeStart, joinCodeEnd) + '\n' +
    appSource.slice(toastStart, toastEnd) + '\n' +
    appSource.slice(unauthStart, unauthEnd)
  );
}

const BILLING_SOURCE = extractBillingHarnessSource();
const flushMicrotasks = () => new Promise((resolve) => setImmediate(resolve));

function createHarness(options) {
  const opts = options || {};
  let nextTimerId = 1;
  const timers = new Map();
  const clearedTimers = [];
  const headChildren = [];
  const createdScripts = [];
  const apiCalls = [];
  const toasts = [];
  const closedModals = [];
  const authMessages = [];
  const eventListeners = new Map();
  let sessionClearCount = 0;
  let notificationRenderCount = 0;
  const elements = { planGrid: { innerHTML: '' } };

  const head = {
    appendChild(el) {
      if (opts.throwOnAppend) {
        throw new Error('DOM append blocked');
      }
      el.parentNode = head;
      headChildren.push(el);
      if (opts.onAppend) {
        opts.onAppend(el);
      }
      return el;
    },
    removeChild(el) {
      if (opts.throwOnRemove) {
        throw new Error('DOM remove blocked');
      }
      const idx = headChildren.indexOf(el);
      if (idx !== -1) headChildren.splice(idx, 1);
      el.parentNode = null;
      el.removedCount = (el.removedCount || 0) + 1;
    }
  };

  let uuidSeq = 0;
  const apiHandler = opts.apiHandler || (async (_m, p) => {
    if (p === '/subscriptions/create-order') {
      return { razorpayOrderId: 'order_test_1', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
    }
    if (p === '/societies/me') {
      return sandbox.state.society;
    }
    return null;
  });

  const sandbox = {
    console,
    Date,
    Math,
    String,
    Boolean,
    Number,
    Promise,
    crypto: { randomUUID: () => 'uuid-' + (++uuidSeq) },
    setTimeout(fn, delay) {
      const id = nextTimerId++;
      if (opts.syncTimeout) {
        fn();
        return id;
      }
      timers.set(id, { id, fn, delay });
      return id;
    },
    clearTimeout(id) {
      clearedTimers.push(id);
      timers.delete(id);
    },
    document: {
      head,
      getElementById: (id) => elements[id] || null,
      createElement(tag) {
        assert.strictEqual(tag, 'script');
        const el = {
          src: '',
          async: false,
          onload: null,
          onerror: null,
          parentNode: null,
          removedCount: 0,
          remove() {
            if (el.parentNode) el.parentNode.removeChild(el);
          }
        };
        createdScripts.push(el);
        return el;
      }
    },
    Session: {
      token: 'token-1',
      societyId: 'soc-1',
      profile: { firstName: 'Admin', lastName: 'User', email: 'admin@soc.test', role: 'ADMIN' },
      initials: 'AU',
      isAuthenticated() { return Boolean(this.token); },
      setProfile(p) { this.profile = p; },
      clear() {
        this.token = null;
        this.profile = null;
        this.societyId = null;
        sessionClearCount++;
      }
    },
    state: {
      user: { name: '', email: '', role: 'RESIDENT', platformRole: 'SOCIETY_USER', flat: '', initials: '' },
      society: {
        id: 'soc-1',
        name: 'Test Society',
        plan: 'TRIAL',
        subscriptionStatus: 'TRIAL',
        trialEndsAt: '2027-01-14T00:00:00Z'
      },
      notifications: []
    },
    authScreen: { style: { display: '' } },
    appScreen: { style: { display: '' } },
    societySwitcherCard: { textContent: '' },
    sidebarSocietyCode: { textContent: '' },
    applyAuthenticatedRole: () => {},
    Data: { titleCase: (s) => s || '', formatDate: (s) => s || '' },
    Api: {
      get: async (p) => {
        apiCalls.push({ method: 'GET', path: p });
        return apiHandler('GET', p);
      },
      post: async (p, body, reqOpts) => {
        apiCalls.push({ method: 'POST', path: p, body, opts: reqOpts });
        return apiHandler('POST', p, body, reqOpts);
      },
      patch: async (p, body) => {
        apiCalls.push({ method: 'PATCH', path: p, body });
        return apiHandler('PATCH', p, body);
      }
    },
    FormData: function () {
      this.entries = [];
      this.append = (k, v) => { this.entries.push([k, v]); };
    },
    Blob: function (parts, opts) {
      this.parts = parts;
      this.type = opts && opts.type;
    },
    renderNotificationItems: () => { notificationRenderCount++; },
    setText: (id, v) => { elements[id] = { textContent: v }; },
    escape: (s) => String(s),
    showAuthScreen: (msg) => authMessages.push(msg),
    addEventListener: (name, fn) => {
      const list = eventListeners.get(name) || [];
      list.push(fn);
      eventListeners.set(name, list);
    },
    dispatchEvent: (name, detail) => {
      const list = eventListeners.get(name) || [];
      const evt = detail !== undefined ? { type: name, detail } : { type: name };
      list.forEach((fn) => fn(evt));
    },
    showFloatingToast: (msg, type) => toasts.push({ msg, type }),
    showErrorToast: (err, prefix) => toasts.push({ msg: prefix + ': ' + (err && err.message), type: 'error' }),
    closeModal: (id) => closedModals.push(id),
    confirmAction: (_msg, cb) => cb()
  };
  sandbox.window = sandbox;

  const mockShowFloatingToast = (msg, type) => toasts.push({ msg, type });
  const instrumented = BILLING_SOURCE + `
    window.__test = {
      loadRazorpayCheckout,
      startPlanCheckout,
      bootstrapPortal,
      clearBillingCheckoutState,
      renderBillingSummary,
      renderPlanGrid,
      loadComplaints,
      loadBills,
      loadIssues,
      loadAnnouncements,
      loadResidents,
      loadDashboardStats,
      loadMyGroup,
      loadAdminUsers,
      loadPlatformSocieties,
      fetchLivePlatformMetrics,
      lookupJoinCode,
      realShowFloatingToast: window.showFloatingToast,
      clearFloatingToast,
      getGeneration: () => billingCheckoutGeneration,
      getBillingLoadError: () => billingLoadError,
      getPromise: () => razorpayScriptPromise,
      getInFlight: () => billingCheckoutInFlight,
      getOrderAttempt: () => pendingOrderAttempt,
      getPendingVerification: () => pendingVerification,
      getToastTimer: () => toastTimer
    };
  `;
  vm.runInNewContext(instrumented, sandbox);
  // Restore toast recorder for existing tests that assert recorded toast arrays.
  sandbox.showFloatingToast = mockShowFloatingToast;

  function fireAllTimers() {
    const pending = Array.from(timers.values());
    for (const t of pending) {
      timers.delete(t.id);
      t.fn();
    }
  }

  return {
    sandbox,
    timers,
    clearedTimers,
    headChildren,
    createdScripts,
    apiCalls,
    toasts,
    closedModals,
    authMessages,
    getNotificationRenderCount: () => notificationRenderCount,
    getSessionClearCount: () => sessionClearCount,
    elements,
    fireAllTimers
  };
}

const tests = [];
function test(name, fn) {
  tests.push({ name, fn });
}

test('successful load clears timer, detaches handlers, keeps script, and next call reuses window.Razorpay', async () => {
  const h = createHarness();
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  const script = h.createdScripts[0];
  assert.strictEqual(h.createdScripts.length, 1);
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(h.timers.size, 1);
  assert.strictEqual(Array.from(h.timers.values())[0].delay, 15000);

  const retainedOnload = script.onload;
  const retainedOnerror = script.onerror;
  h.sandbox.Razorpay = function () { this.open = () => {}; };
  script.onload();

  assert.strictEqual(await promise, true);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.clearedTimers.length, 1);
  assert.strictEqual(script.onload, null);
  assert.strictEqual(script.onerror, null);
  assert.strictEqual(h.headChildren.length, 1, 'Successfully loaded script must remain attached');
  assert.strictEqual(h.sandbox.__test.getPromise(), null);

  // Stale retained callbacks fired after success must not remove the script or alter state.
  retainedOnload();
  retainedOnerror();
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(h.headChildren[0], script);

  // Subsequent load checks window.Razorpay before injecting any new script.
  assert.strictEqual(await h.sandbox.__test.loadRazorpayCheckout(), true);
  assert.strictEqual(h.createdScripts.length, 1, 'Subsequent call must reuse window.Razorpay');
  assert.strictEqual(h.timers.size, 0);
});

test('onload without window.Razorpay cleans up script, clears timer, detaches handlers, and resolves false', async () => {
  const h = createHarness();
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  const script = h.createdScripts[0];
  script.onload();

  assert.strictEqual(await promise, false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.clearedTimers.length, 1);
  assert.strictEqual(script.onload, null);
  assert.strictEqual(script.onerror, null);
  assert.strictEqual(h.headChildren.length, 0);
  assert.strictEqual(script.removedCount, 1);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('onerror cleans up script, clears timer, detaches handlers, resets cache, and resolves false', async () => {
  const h = createHarness();
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  const script = h.createdScripts[0];
  script.onerror();

  assert.strictEqual(await promise, false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.clearedTimers.length, 1);
  assert.strictEqual(h.headChildren.length, 0);
  assert.strictEqual(script.removedCount, 1);
  assert.strictEqual(script.onload, null);
  assert.strictEqual(script.onerror, null);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('timeout fires after 15s, detaches handlers, removes script, resets cache, and resolves false', async () => {
  const h = createHarness();
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  const script = h.createdScripts[0];
  assert.strictEqual(h.timers.size, 1);
  assert.strictEqual(Array.from(h.timers.values())[0].delay, 15000);

  h.fireAllTimers();

  assert.strictEqual(await promise, false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(script.onload, null);
  assert.strictEqual(script.onerror, null);
  assert.strictEqual(h.headChildren.length, 0);
  assert.strictEqual(script.removedCount, 1);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('concurrent calls share one Promise, one script, and one timer on success and timeout', async () => {
  const hOk = createHarness();
  const p1 = hOk.sandbox.__test.loadRazorpayCheckout();
  const p2 = hOk.sandbox.__test.loadRazorpayCheckout();
  const p3 = hOk.sandbox.__test.loadRazorpayCheckout();

  assert.strictEqual(p1, p2);
  assert.strictEqual(p2, p3);
  assert.strictEqual(hOk.createdScripts.length, 1);
  assert.strictEqual(hOk.timers.size, 1);

  hOk.sandbox.Razorpay = function () { this.open = () => {}; };
  hOk.createdScripts[0].onload();
  assert.deepStrictEqual(await Promise.all([p1, p2, p3]), [true, true, true]);
  assert.strictEqual(hOk.timers.size, 0);

  const hTimeout = createHarness();
  const t1 = hTimeout.sandbox.__test.loadRazorpayCheckout();
  const t2 = hTimeout.sandbox.__test.loadRazorpayCheckout();
  assert.strictEqual(t1, t2);
  assert.strictEqual(hTimeout.createdScripts.length, 1);
  assert.strictEqual(hTimeout.timers.size, 1);

  hTimeout.fireAllTimers();
  assert.deepStrictEqual(await Promise.all([t1, t2]), [false, false]);
  assert.strictEqual(hTimeout.headChildren.length, 0);
  assert.strictEqual(hTimeout.sandbox.__test.getPromise(), null);
});

test('retry after timeout creates a fresh script with a fresh timer and succeeds', async () => {
  const h = createHarness();
  const p1 = h.sandbox.__test.loadRazorpayCheckout();
  h.fireAllTimers();
  assert.strictEqual(await p1, false);
  assert.strictEqual(h.headChildren.length, 0);

  const p2 = h.sandbox.__test.loadRazorpayCheckout();
  assert.notStrictEqual(p1, p2);
  assert.strictEqual(h.createdScripts.length, 2);
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(h.timers.size, 1);

  h.sandbox.Razorpay = function () { this.open = () => {}; };
  h.createdScripts[1].onload();
  assert.strictEqual(await p2, true);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.headChildren.length, 1);
});

test('stale onload and onerror from expired attempt cannot affect newer active or succeeded attempt', async () => {
  const h = createHarness();
  const p1 = h.sandbox.__test.loadRazorpayCheckout();
  const script1 = h.createdScripts[0];
  const staleOnload = script1.onload;
  const staleOnerror = script1.onerror;

  h.fireAllTimers();
  assert.strictEqual(await p1, false);

  const p2 = h.sandbox.__test.loadRazorpayCheckout();
  const script2 = h.createdScripts[1];
  assert.strictEqual(h.sandbox.__test.getPromise(), p2);

  // Fire stale callbacks while attempt 2 is still active.
  h.sandbox.Razorpay = function () { this.open = () => {}; };
  staleOnload();
  staleOnerror();

  assert.strictEqual(h.sandbox.__test.getPromise(), p2, 'Newer cached Promise must stay intact');
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(h.headChildren[0], script2, 'Newer script must remain attached');
  assert.strictEqual(h.timers.size, 1, 'Newer timer must remain active');
  assert.strictEqual(await p1, false, 'Expired attempt must remain resolved to false');

  // Complete attempt 2 successfully, then fire stale callbacks again.
  script2.onload();
  assert.strictEqual(await p2, true);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.headChildren[0], script2);

  staleOnload();
  staleOnerror();
  assert.strictEqual(h.headChildren.length, 1, 'Stale callback after success must not remove newer script');
  assert.strictEqual(h.headChildren[0], script2);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('synchronous DOM appendChild error clears timer, detaches handlers, resets cache, and resolves false', async () => {
  const h = createHarness({ throwOnAppend: true });
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  const script = h.createdScripts[0];
  assert.strictEqual(await promise, false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(script.onload, null);
  assert.strictEqual(script.onerror, null);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('synchronous onload during appendChild clears timer and resets cache cleanly', async () => {
  let h;
  h = createHarness({
    onAppend(el) {
      h.sandbox.Razorpay = function () { this.open = () => {}; };
      el.onload();
    }
  });
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  assert.strictEqual(await promise, true);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('synchronous timer execution before appendChild does not cache a settled Promise', async () => {
  const h = createHarness({ syncTimeout: true });
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  assert.strictEqual(await promise, false);
  assert.strictEqual(h.headChildren.length, 0, 'Already-settled attempt must not append script');
  assert.strictEqual(h.sandbox.__test.getPromise(), null, 'Already-settled Promise must not stay cached');
});

test('unexpected DOM removal error during cleanup still resolves false and resets cache', async () => {
  const h = createHarness({ throwOnRemove: true });
  const promise = h.sandbox.__test.loadRazorpayCheckout();
  h.fireAllTimers();
  assert.strictEqual(await promise, false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.sandbox.__test.getPromise(), null);
});

test('checkout recovers UI after script timeout and retry reuses Idempotency-Key', async () => {
  const h = createHarness();
  const checkoutRun1 = h.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();

  assert.strictEqual(h.sandbox.__test.getInFlight(), true);
  assert(h.elements.planGrid.innerHTML.includes('disabled aria-busy="true"'));
  assert.strictEqual(h.apiCalls.length, 1);
  assert.strictEqual(h.createdScripts.length, 1, 'First checkout attempt must append one script');
  assert.strictEqual(h.timers.size, 1, 'First script load must register a timeout timer');
  const firstKey = h.apiCalls[0].opts.headers['Idempotency-Key'];
  assert(firstKey && firstKey.startsWith('sub-order-'));

  // Simulate hung script timing out.
  h.fireAllTimers();
  await checkoutRun1;

  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
  assert(!h.elements.planGrid.innerHTML.includes('disabled aria-busy="true"'), 'Button must re-enable after timeout');
  assert(h.sandbox.__test.getOrderAttempt(), 'pendingOrderAttempt must be preserved for safe retry');
  assert.strictEqual(h.sandbox.__test.getOrderAttempt().key, firstKey);
  assert.strictEqual(h.headChildren.length, 0);
  assert.strictEqual(h.timers.size, 0);

  // Retry reuses the exact same Idempotency-Key, loads a fresh script, and opens Razorpay.
  let opened = false;
  const checkoutRun2 = h.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  assert.strictEqual(h.apiCalls.length, 2);
  assert.strictEqual(h.apiCalls[1].opts.headers['Idempotency-Key'], firstKey);
  assert.strictEqual(h.createdScripts.length, 2, 'Retry must append a fresh script');
  assert.strictEqual(h.timers.size, 1, 'Retry script load must register a timeout timer');
  h.sandbox.Razorpay = function () {
    this.open = () => { opened = true; };
  };
  h.createdScripts[1].onload();
  await checkoutRun2;
  assert.strictEqual(opened, true);
  assert.strictEqual(h.sandbox.__test.getInFlight(), true);
  assert.strictEqual(h.timers.size, 0);
});

test('checkout cancellation restores UI and retry reuses loaded SDK without duplicate script', async () => {
  const h = createHarness();
  let lastOptions = null;
  let openCount = 0;
  h.sandbox.Razorpay = function (opts) {
    lastOptions = opts;
    this.open = () => { openCount++; };
  };

  // Initial load happens once via startPlanCheckout (window.Razorpay unset first).
  const initialRazorpay = h.sandbox.Razorpay;
  delete h.sandbox.Razorpay;

  const run1 = h.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  assert.strictEqual(h.createdScripts.length, 1);
  const key1 = h.apiCalls[0].opts.headers['Idempotency-Key'];
  h.sandbox.Razorpay = initialRazorpay;
  h.createdScripts[0].onload();
  await run1;
  assert.strictEqual(openCount, 1);
  assert.strictEqual(h.sandbox.__test.getInFlight(), true);

  // User cancels Razorpay modal.
  lastOptions.modal.ondismiss();
  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
  assert(!h.elements.planGrid.innerHTML.includes('disabled aria-busy="true"'));
  assert.strictEqual(h.sandbox.__test.getOrderAttempt(), null, 'Cancel clears pendingOrderAttempt');
  assert.strictEqual(h.headChildren.length, 1);

  // Subsequent checkout creates a fresh order key and does NOT inject another script.
  const run2 = h.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  await run2;
  assert.strictEqual(h.apiCalls.length, 2);
  assert.notStrictEqual(h.apiCalls[1].opts.headers['Idempotency-Key'], key1);
  assert.strictEqual(h.createdScripts.length, 1, 'Retry after cancellation must reuse loaded SDK');
  assert.strictEqual(h.headChildren.length, 1);
  assert.strictEqual(openCount, 2);
});

test('clearBillingCheckoutState during pending script load cancels stale modal open and timeout toast', async () => {
  // Case A: late success after logout/401 must not open Razorpay modal or mutate UI.
  const hSuccess = createHarness();
  let openedAfterLogout = false;
  const runA = hSuccess.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  assert.strictEqual(hSuccess.createdScripts.length, 1);
  hSuccess.sandbox.__test.clearBillingCheckoutState();
  hSuccess.sandbox.Razorpay = function () {
    this.open = () => { openedAfterLogout = true; };
  };
  hSuccess.createdScripts[0].onload();
  await runA;
  assert.strictEqual(openedAfterLogout, false, 'Stale checkout must not open modal after session reset');
  assert.strictEqual(hSuccess.sandbox.__test.getInFlight(), false);

  // Case B: late timeout after logout/401 must not show timeout toast or wipe a newer checkout.
  const hTimeout = createHarness();
  const runB1 = hTimeout.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  assert.strictEqual(hTimeout.timers.size, 1);
  const timerB1 = Array.from(hTimeout.timers.values())[0];
  hTimeout.sandbox.__test.clearBillingCheckoutState();
  hTimeout.sandbox.Session.societyId = 'soc-2';
  const runB2 = hTimeout.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  // Confirm runB2 shares the active in-flight script promise; when timerB1 expires, runB2 still owns UI
  // only if cancelled attempt doesn't emit a stale toast.
  assert.strictEqual(hTimeout.createdScripts.length, 1);
  assert.strictEqual(hTimeout.timers.size, 1);
  assert.strictEqual(Array.from(hTimeout.timers.values())[0], timerB1);
  hTimeout.fireAllTimers();
  await Promise.all([runB1, runB2]);
  assert.strictEqual(hTimeout.toasts.length, 1, 'Only active session checkout may emit the timeout toast');
  assert.strictEqual(hTimeout.sandbox.__test.getInFlight(), false);
  assert.strictEqual(hTimeout.sandbox.__test.getOrderAttempt().societyId, 'soc-2');
});

function createDeferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

test('payment success followed by logout while verify-payment is pending ignores stale success', async () => {
  const verifyDeferred = createDeferred();
  let checkoutOpts = null;
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_a', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        return verifyDeferred.promise;
      }
      if (p === '/societies/me') {
        return { plan: 'STANDARD', subscriptionStatus: 'ACTIVE', subscriptionEndsAt: '2027-01-28T00:00:00Z' };
      }
      return null;
    }
  });
  h.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await h.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_a',
    razorpay_payment_id: 'pay_a',
    razorpay_signature: 'sig_a'
  });
  await flushMicrotasks();

  assert.strictEqual(h.sandbox.__test.getInFlight(), true);
  assert(h.sandbox.__test.getPendingVerification());

  // User logs out while verify-payment is still pending.
  h.sandbox.__test.clearBillingCheckoutState();
  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
  assert.strictEqual(h.sandbox.__test.getPendingVerification(), null);

  verifyDeferred.resolve({ status: 'ACTIVE' });
  await flushMicrotasks();

  assert.strictEqual(h.toasts.length, 0, 'Stale verification success must not display a toast after logout');
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/societies/me').length, 0, 'Stale verification must not refresh billing');
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, null, 'Logout must clear tenant state and stale verification must not repopulate it');
  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
});

test('stale verification success arriving after a new session starts preserves new session state', async () => {
  const verifyA = createDeferred();
  const orderB = createDeferred();
  let checkoutOpts = null;
  let createOrderCount = 0;
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        createOrderCount++;
        if (createOrderCount === 1) {
          return { razorpayOrderId: 'order_a', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
        }
        return orderB.promise;
      }
      if (p === '/subscriptions/verify-payment') {
        return verifyA.promise;
      }
      if (p === '/societies/me') {
        return { plan: 'STANDARD', subscriptionStatus: 'ACTIVE', subscriptionEndsAt: '2027-01-28T00:00:00Z' };
      }
      return null;
    }
  });
  h.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await h.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_a',
    razorpay_payment_id: 'pay_a',
    razorpay_signature: 'sig_a'
  });
  await flushMicrotasks();

  // Logout and start a new checkout in Session B while Session A verify-payment is still pending.
  h.sandbox.__test.clearBillingCheckoutState();
  h.sandbox.Session.societyId = 'soc-2';
  const runB = h.sandbox.__test.startPlanCheckout();
  await flushMicrotasks();
  const sessionBKey = h.sandbox.__test.getOrderAttempt().key;
  assert.strictEqual(h.sandbox.__test.getInFlight(), true);

  // Session A's verify-payment resolves late.
  verifyA.resolve({ status: 'ACTIVE' });
  await flushMicrotasks();

  assert.strictEqual(h.toasts.length, 0, 'Session A success must not toast inside Session B');
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/societies/me').length, 0, 'Session A success must not refresh billing inside Session B');
  assert.strictEqual(h.sandbox.__test.getInFlight(), true, 'Session B in-flight state must remain intact');
  assert.strictEqual(h.sandbox.__test.getOrderAttempt().key, sessionBKey, 'Session B pendingOrderAttempt must remain intact');
  assert.strictEqual(h.sandbox.__test.getOrderAttempt().societyId, 'soc-2');

  // Cleanly finish Session B's deferred create-order.
  orderB.resolve({ razorpayOrderId: 'order_b', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' });
  await runB;
});

test('stale verification failures (400, 500, and 401) do not toast or clear a new session', async () => {
  for (const status of [400, 500, 401]) {
    const verifyA = createDeferred();
    const orderB = createDeferred();
    let checkoutOpts = null;
    let createOrderCount = 0;
    const h = createHarness({
      apiHandler: async (_m, p) => {
        if (p === '/subscriptions/create-order') {
          createOrderCount++;
          if (createOrderCount === 1) {
            return { razorpayOrderId: 'order_a', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
          }
          return orderB.promise;
        }
        if (p === '/subscriptions/verify-payment') {
          return verifyA.promise;
        }
        return null;
      }
    });
    h.sandbox.Razorpay = function (opts) {
      checkoutOpts = opts;
      this.open = () => {};
    };

    await h.sandbox.__test.startPlanCheckout();
    checkoutOpts.handler({
      razorpay_order_id: 'order_a',
      razorpay_payment_id: 'pay_a',
      razorpay_signature: 'sig_a'
    });
    await flushMicrotasks();

    h.sandbox.__test.clearBillingCheckoutState();
    h.sandbox.Session.societyId = 'soc-2';
    const runB = h.sandbox.__test.startPlanCheckout();
    await flushMicrotasks();
    const sessionBKey = h.sandbox.__test.getOrderAttempt().key;

    const err = new Error('stale failure ' + status);
    err.status = status;
    verifyA.reject(err);
    await flushMicrotasks();

    assert.strictEqual(h.toasts.length, 0, 'Stale HTTP ' + status + ' must not show toast in Session B');
    assert.strictEqual(h.sandbox.__test.getInFlight(), true, 'Stale HTTP ' + status + ' must not clear Session B in-flight');
    assert.strictEqual(h.sandbox.__test.getOrderAttempt().key, sessionBKey, 'Stale HTTP ' + status + ' must not clear Session B order');

    orderB.resolve({ razorpayOrderId: 'order_b', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' });
    await runB;
  }
});

test('normal successful verification refreshes subscription state and restores UI', async () => {
  let checkoutOpts = null;
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_ok', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        return { status: 'ACTIVE' };
      }
      if (p === '/societies/me') {
        return {
          plan: 'STANDARD',
          subscriptionStatus: 'ACTIVE',
          trialEndsAt: null,
          subscriptionEndsAt: '2027-01-28T00:00:00Z'
        };
      }
      return null;
    }
  });
  h.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await h.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_ok',
    razorpay_payment_id: 'pay_ok',
    razorpay_signature: 'sig_ok'
  });
  await flushMicrotasks();

  assert.strictEqual(h.sandbox.__test.getPendingVerification(), null);
  assert.strictEqual(h.sandbox.__test.getOrderAttempt(), null);
  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
  assert.strictEqual(h.sandbox.state.society.plan, 'STANDARD');
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, 'ACTIVE');
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/societies/me').length, 1);
  assert.strictEqual(h.toasts.length, 1);
  assert(h.toasts[0].msg.includes('Payment verified.'));
  assert(h.elements.planGrid.innerHTML.includes('Renew for 28 days'));
});

test('normal failed verification preserves ambiguous retry state and clears definitive rejection', async () => {
  // Ambiguous 500 keeps pendingVerification and exposes Retry Verification.
  let checkoutOpts = null;
  const hAmbiguous = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_500', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        const err = new Error('temporary error');
        err.status = 500;
        throw err;
      }
      return null;
    }
  });
  hAmbiguous.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await hAmbiguous.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_500',
    razorpay_payment_id: 'pay_500',
    razorpay_signature: 'sig_500'
  });
  await flushMicrotasks();

  assert(hAmbiguous.sandbox.__test.getPendingVerification(), 'Ambiguous failure must keep pendingVerification');
  assert.strictEqual(hAmbiguous.sandbox.__test.getPendingVerification().idempotencyKey, 'sub-verify-order_500-pay_500');
  assert.strictEqual(hAmbiguous.sandbox.__test.getInFlight(), false);
  assert(hAmbiguous.elements.planGrid.innerHTML.includes('Retry Verification'));
  assert.strictEqual(hAmbiguous.toasts.length, 1);

  // Definitive 400 clears pendingVerification and surfaces failure toast.
  const hDefinitive = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_400', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        const err = new Error('invalid signature');
        err.status = 400;
        throw err;
      }
      return null;
    }
  });
  hDefinitive.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await hDefinitive.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_400',
    razorpay_payment_id: 'pay_400',
    razorpay_signature: 'sig_bad'
  });
  await flushMicrotasks();

  assert.strictEqual(hDefinitive.sandbox.__test.getPendingVerification(), null, 'Definitive failure must clear pendingVerification');
  assert.strictEqual(hDefinitive.sandbox.__test.getOrderAttempt(), null);
  assert.strictEqual(hDefinitive.sandbox.__test.getInFlight(), false);
  assert.strictEqual(hDefinitive.toasts.length, 1);
  assert(hDefinitive.toasts[0].msg.includes('Payment verification failed'));
});

test('stale refreshBilling response or error after session reset does not overwrite new session UI', async () => {
  const refreshDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/me') return refreshDeferred.promise;
      return null;
    }
  });

  const refreshPromise = h.sandbox.window.refreshBilling();
  await flushMicrotasks();
  h.sandbox.__test.clearBillingCheckoutState();
  h.sandbox.state.society.plan = 'TRIAL';
  h.sandbox.state.society.subscriptionStatus = 'TRIAL';

  refreshDeferred.resolve({ plan: 'STANDARD', subscriptionStatus: 'ACTIVE', subscriptionEndsAt: '2027-01-28T00:00:00Z' });
  await refreshPromise;
  assert.strictEqual(h.sandbox.state.society.plan, 'TRIAL', 'Stale refresh must not overwrite society plan');
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, 'TRIAL');

  const refreshErrDeferred = createDeferred();
  const hErr = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/me') return refreshErrDeferred.promise;
      return null;
    }
  });
  const refreshErrPromise = hErr.sandbox.window.refreshBilling();
  await flushMicrotasks();
  hErr.sandbox.__test.clearBillingCheckoutState();
  const err = new Error('network failed');
  err.status = 500;
  refreshErrDeferred.reject(err);
  await refreshErrPromise;
  assert.strictEqual(hErr.toasts.length, 0, 'Stale refresh error must not display a toast after session reset');
});

test('ambiguous verification failure (500 and network error) displays safe recovery guidance without auto-reconciliation claim', async () => {
  for (const status of [500, 0]) {
    let checkoutOpts = null;
    const h = createHarness({
      apiHandler: async (_m, p) => {
        if (p === '/subscriptions/create-order') {
          return { razorpayOrderId: 'order_amb_' + status, amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
        }
        if (p === '/subscriptions/verify-payment') {
          const err = new Error('ambiguous ' + status);
          err.status = status;
          throw err;
        }
        return null;
      }
    });
    h.sandbox.Razorpay = function (opts) {
      checkoutOpts = opts;
      this.open = () => {};
    };

    await h.sandbox.__test.startPlanCheckout();
    checkoutOpts.handler({
      razorpay_order_id: 'order_amb_' + status,
      razorpay_payment_id: 'pay_amb_' + status,
      razorpay_signature: 'sig_amb'
    });
    await flushMicrotasks();

    const html = h.elements.planGrid.innerHTML;
    assert(html.includes('Do not start another payment'), 'Notice must warn against duplicate payment');
    assert(html.includes('Retry Verification'), 'Notice and button must offer Retry Verification');
    assert(html.includes('Refresh'), 'Notice must direct user to Refresh subscription status');
    assert(html.includes('support@civiclink.in'), 'Notice must provide support contact');
    assert(!/reconcile.*automatically/i.test(html), 'Notice must not promise automatic webhook reconciliation');
    assert(!/SUBSCRIPTION_RECONCILIATION_ENABLED|MANUAL_REVIEW|UNRESOLVED/.test(html), 'Notice must not expose internal flags');

    assert.strictEqual(h.toasts.length, 1);
    assert(h.toasts[0].msg.includes('Do not start another payment'));
    assert(h.toasts[0].msg.includes('support@civiclink.in'));
    assert(!/reconcile.*automatically/i.test(h.toasts[0].msg));
    assert.strictEqual(h.apiCalls.filter((c) => c.path === '/subscriptions/create-order').length, 1, 'No automatic duplicate create-order');
  }
});

test('session-expired (401) verification clears state, preserves account isolation, and explains payment confirmation', async () => {
  // Path A: real Api.js order — samaaj:unauthorized fires synchronously before 401 rejection.
  let checkoutOptsA = null;
  const hEvent = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_401_evt', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        hEvent.sandbox.dispatchEvent('samaaj:unauthorized');
        const err = new Error('Unauthorized');
        err.status = 401;
        throw err;
      }
      return null;
    }
  });
  hEvent.sandbox.Razorpay = function (opts) {
    checkoutOptsA = opts;
    this.open = () => {};
  };

  await hEvent.sandbox.__test.startPlanCheckout();
  checkoutOptsA.handler({
    razorpay_order_id: 'order_401_evt',
    razorpay_payment_id: 'pay_401_evt',
    razorpay_signature: 'sig_401'
  });
  await flushMicrotasks();

  assert.strictEqual(hEvent.sandbox.__test.getPendingVerification(), null);
  assert.strictEqual(hEvent.sandbox.__test.getOrderAttempt(), null);
  assert.strictEqual(hEvent.sandbox.__test.getInFlight(), false);
  assert.strictEqual(hEvent.getSessionClearCount(), 1);
  assert.strictEqual(hEvent.authMessages.length, 1);
  assert(hEvent.authMessages[0].includes('Do not start another payment yet'));
  assert(hEvent.authMessages[0].includes('Plan & Billing'));
  assert(hEvent.authMessages[0].includes('support@civiclink.in'));
  assert(!/reconcile.*automatically/i.test(hEvent.authMessages[0]));
  assert.strictEqual(hEvent.apiCalls.filter((c) => c.path === '/subscriptions/create-order').length, 1);

  // Path B: direct 401 without samaaj:unauthorized still clears state and warns the user.
  let checkoutOptsB = null;
  const hDirect = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_401_dir', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        const err = new Error('Unauthorized');
        err.status = 401;
        throw err;
      }
      return null;
    }
  });
  hDirect.sandbox.Razorpay = function (opts) {
    checkoutOptsB = opts;
    this.open = () => {};
  };

  await hDirect.sandbox.__test.startPlanCheckout();
  checkoutOptsB.handler({
    razorpay_order_id: 'order_401_dir',
    razorpay_payment_id: 'pay_401_dir',
    razorpay_signature: 'sig_401'
  });
  await flushMicrotasks();

  assert.strictEqual(hDirect.sandbox.__test.getPendingVerification(), null);
  assert.strictEqual(hDirect.sandbox.__test.getOrderAttempt(), null);
  assert.strictEqual(hDirect.getSessionClearCount(), 1);
  assert.strictEqual(hDirect.authMessages.length, 1);
  assert(hDirect.authMessages[0].includes('Do not start another payment yet'));

  // Path C: unrelated 401 without pendingVerification preserves the standard message.
  const hPlain = createHarness();
  hPlain.sandbox.dispatchEvent('samaaj:unauthorized');
  assert.deepStrictEqual(hPlain.authMessages, ['Your session has expired. Please sign in again.']);
});

test('new session after unresolved 401 inherits no checkout state, reflects active server subscription, and triggers no create-order', async () => {
  let checkoutOpts = null;
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_prev', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        h.sandbox.dispatchEvent('samaaj:unauthorized');
        const err = new Error('Unauthorized');
        err.status = 401;
        throw err;
      }
      if (p === '/users/me') {
        return { firstName: 'New', lastName: 'Admin', email: 'new@soc2.test', role: 'ADMIN' };
      }
      if (p === '/societies/me') {
        return {
          name: 'Society Two',
          joinCode: 'SOC2',
          totalFlats: 100,
          occupiedFlats: 80,
          plan: 'STANDARD',
          subscriptionStatus: 'ACTIVE',
          trialEndsAt: null,
          subscriptionEndsAt: '2027-01-29T00:00:00Z'
        };
      }
      return null;
    }
  });
  h.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };

  await h.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_prev',
    razorpay_payment_id: 'pay_prev',
    razorpay_signature: 'sig_prev'
  });
  await flushMicrotasks();

  // Re-authenticate into a new session.
  h.sandbox.Session.societyId = 'soc-2';
  await h.sandbox.__test.bootstrapPortal();
  h.sandbox.__test.renderPlanGrid();

  assert.strictEqual(h.sandbox.__test.getPendingVerification(), null, 'New session must not inherit pendingVerification');
  assert.strictEqual(h.sandbox.__test.getOrderAttempt(), null, 'New session must not inherit pendingOrderAttempt');
  assert.strictEqual(h.sandbox.__test.getInFlight(), false);
  assert.strictEqual(h.sandbox.state.society.plan, 'STANDARD');
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, 'ACTIVE');
  assert(h.elements.planGrid.innerHTML.includes('Renew for 28 days'));
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/subscriptions/create-order').length, 1, 'Login must not auto-trigger create-order');
});

test('webhook activation reflected via refreshBilling updates billing summary and plan grid', async () => {
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/me') {
        return {
          plan: 'STANDARD',
          subscriptionStatus: 'ACTIVE',
          trialEndsAt: null,
          subscriptionEndsAt: '2027-01-29T00:00:00Z'
        };
      }
      return null;
    }
  });

  await h.sandbox.window.refreshBilling();

  assert.strictEqual(h.elements.billingCurrentPlan.textContent, 'STANDARD');
  assert.strictEqual(h.elements.billingStatus.textContent, 'ACTIVE');
  assert.strictEqual(h.elements.billingExpiryLabel.textContent, 'Expires on');
  assert.strictEqual(h.elements.billingExpiry.textContent, '2027-01-29T00:00:00Z');
  assert(h.elements.planGrid.innerHTML.includes('Renew for 28 days'));
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/subscriptions/create-order').length, 0);
});

test('User A logout clears all tenant/user state and rendered society/billing elements', async () => {
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/users/me') {
        return { firstName: 'Alice', lastName: 'Admin', email: 'alice@soca.test', role: 'ADMIN', apartmentNumber: 'A-101' };
      }
      if (p === '/societies/me') {
        return {
          id: 'soc-a',
          name: 'Alpha Heights',
          joinCode: 'ALPHA1',
          totalFlats: 120,
          occupiedFlats: 110,
          plan: 'STANDARD',
          subscriptionStatus: 'ACTIVE',
          trialEndsAt: null,
          subscriptionEndsAt: '2027-02-01T00:00:00Z'
        };
      }
      return null;
    }
  });
  h.elements.platformAdminEmailDisplay = { textContent: '' };
  h.elements.shieldUserEmail = { textContent: '' };

  await h.sandbox.__test.bootstrapPortal();
  h.sandbox.state.complaints = [{ id: 'c-a' }];
  h.sandbox.state.bills = [{ id: 'b-a' }];
  assert.strictEqual(h.sandbox.state.society.name, 'Alpha Heights');
  assert.strictEqual(h.elements.billingCurrentPlan.textContent, 'STANDARD');
  assert.strictEqual(h.elements.billingStatus.textContent, 'ACTIVE');

  h.sandbox.window.logout();

  assert.strictEqual(h.getSessionClearCount(), 1);
  assert.strictEqual(h.sandbox.state.user.email, '');
  assert.strictEqual(h.sandbox.state.society.id, '');
  assert.strictEqual(h.sandbox.state.society.name, '');
  assert.strictEqual(h.sandbox.state.society.code, '');
  assert.strictEqual(h.sandbox.state.society.plan, null);
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, null);
  assert.strictEqual(h.sandbox.state.society.subscriptionEndsAt, null);
  assert.strictEqual(Array.isArray(h.sandbox.state.complaints), true);
  assert.strictEqual(h.sandbox.state.complaints.length, 0);
  assert.strictEqual(Array.isArray(h.sandbox.state.bills), true);
  assert.strictEqual(h.sandbox.state.bills.length, 0);
  assert.strictEqual(h.sandbox.societySwitcherCard.textContent, 'Your society');
  assert.strictEqual(h.sandbox.sidebarSocietyCode.textContent, '');
  assert.strictEqual(h.elements.platformAdminEmailDisplay.textContent, '');
  assert.strictEqual(h.elements.shieldUserEmail.textContent, '');
  assert.strictEqual(h.elements.billingSocietyName.textContent, 'your society');
  assert.strictEqual(h.elements.billingCurrentPlan.textContent, '—');
  assert.strictEqual(h.elements.billingStatus.textContent, '—');
  assert.strictEqual(h.elements.billingExpiry.textContent, '—');
});

test('User B initial /societies/me 500 displays unavailable state with no User A data leakage, then recovers on refresh', async () => {
  let activeUser = 'A';
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/users/me') {
        return activeUser === 'A'
          ? { firstName: 'Alice', lastName: 'Admin', email: 'alice@soca.test', role: 'ADMIN' }
          : { firstName: 'Bob', lastName: 'Admin', email: 'bob@socb.test', role: 'ADMIN' };
      }
      if (p === '/societies/me') {
        if (activeUser === 'A') {
          return {
            id: 'soc-a',
            name: 'Alpha Heights',
            joinCode: 'ALPHA1',
            totalFlats: 120,
            occupiedFlats: 110,
            plan: 'STANDARD',
            subscriptionStatus: 'ACTIVE',
            trialEndsAt: null,
            subscriptionEndsAt: '2027-02-01T00:00:00Z'
          };
        }
        if (activeUser === 'B_FAIL') {
          const err = new Error('Server error');
          err.status = 500;
          throw err;
        }
        return {
          id: 'soc-b',
          name: 'Beta Gardens',
          joinCode: 'BETA02',
          totalFlats: 40,
          occupiedFlats: 35,
          plan: 'TRIAL',
          subscriptionStatus: 'TRIAL',
          trialEndsAt: '2027-01-15T00:00:00Z',
          subscriptionEndsAt: null
        };
      }
      return null;
    }
  });

  await h.sandbox.__test.bootstrapPortal();
  assert.strictEqual(h.sandbox.state.society.name, 'Alpha Heights');

  h.sandbox.window.logout();
  activeUser = 'B_FAIL';
  h.sandbox.Session.token = 'token-b';
  h.sandbox.Session.societyId = 'soc-b';
  h.sandbox.Session.profile = { firstName: 'Bob', lastName: 'Admin', email: 'bob@socb.test', role: 'ADMIN' };
  await h.sandbox.__test.bootstrapPortal();

  assert.strictEqual(h.sandbox.state.society.name, '');
  assert.strictEqual(h.sandbox.state.society.plan, null);
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, null);
  assert.strictEqual(h.sandbox.__test.getBillingLoadError(), true);
  assert.strictEqual(h.elements.billingSocietyName.textContent, 'your society');
  assert.strictEqual(h.elements.billingCurrentPlan.textContent, 'Unavailable');
  assert.strictEqual(h.elements.billingStatus.textContent, 'Unavailable');
  assert.strictEqual(h.elements.billingExpiry.textContent, '—');
  assert(h.elements.planGrid.innerHTML.includes('Subscription status could not be loaded right now.'));
  assert(h.elements.planGrid.innerHTML.includes('disabled'), 'Subscribe button must be disabled while billing status is unavailable');
  assert(!h.elements.planGrid.innerHTML.includes('Alpha Heights'));
  assert(!h.elements.planGrid.innerHTML.includes('Renew for 28 days'));

  // Scenario D: User B refreshes and loads correct User B information.
  activeUser = 'B_OK';
  await h.sandbox.window.refreshBilling();

  assert.strictEqual(h.sandbox.__test.getBillingLoadError(), false);
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens');
  assert.strictEqual(h.sandbox.state.society.code, 'BETA02');
  assert.strictEqual(h.sandbox.state.society.plan, 'TRIAL');
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, 'TRIAL');
  assert.strictEqual(h.elements.billingSocietyName.textContent, 'Beta Gardens');
  assert.strictEqual(h.elements.billingCurrentPlan.textContent, 'TRIAL');
  assert.strictEqual(h.elements.billingStatus.textContent, 'TRIAL');
  assert.strictEqual(h.elements.billingExpiryLabel.textContent, 'Trial ends on');
  assert.strictEqual(h.elements.billingExpiry.textContent, '2027-01-15T00:00:00Z');
  assert(h.elements.planGrid.innerHTML.includes('Subscribe —'));
  assert(!h.elements.planGrid.innerHTML.includes('disabled'));
});

test('User A delayed /users/me and /societies/me responses cannot overwrite User B state', async () => {
  const userADeferredMe = createDeferred();
  const userADeferredSociety = createDeferred();
  let phase = 'A';
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/users/me') {
        if (phase === 'A') return userADeferredMe.promise;
        return { firstName: 'Bob', lastName: 'Admin', email: 'bob@socb.test', role: 'ADMIN' };
      }
      if (p === '/societies/me') {
        if (phase === 'A_SOC') return userADeferredSociety.promise;
        return {
          id: 'soc-b',
          name: 'Beta Gardens',
          joinCode: 'BETA02',
          totalFlats: 40,
          occupiedFlats: 35,
          plan: 'STANDARD',
          subscriptionStatus: 'ACTIVE',
          trialEndsAt: null,
          subscriptionEndsAt: '2027-02-10T00:00:00Z'
        };
      }
      return null;
    }
  });

  // Start User A bootstrap, pause at /users/me.
  const bootA1 = h.sandbox.__test.bootstrapPortal();
  await flushMicrotasks();

  // User A logs out and User B logs in cleanly.
  h.sandbox.window.logout();
  phase = 'B';
  h.sandbox.Session.token = 'token-b';
  h.sandbox.Session.societyId = 'soc-b';
  await h.sandbox.__test.bootstrapPortal();

  // Now User A's delayed /users/me resolves; must NOT overwrite Session.profile or state.
  userADeferredMe.resolve({ firstName: 'Alice', lastName: 'Admin', email: 'alice@soca.test', role: 'ADMIN' });
  await bootA1;
  assert.strictEqual(h.sandbox.state.user.email, 'bob@socb.test');
  assert.strictEqual(h.sandbox.Session.profile.email, 'bob@socb.test');
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens');

  // Now test delayed /societies/me from User A arriving after User B logged in.
  phase = 'A_SOC';
  const bootA2 = h.sandbox.__test.bootstrapPortal();
  await flushMicrotasks();
  // Resolve /users/me immediately? Wait: phase is A_SOC so /users/me resolved as Bob synchronously; bootA2 pauses at /societies/me.
  h.sandbox.window.logout();
  phase = 'B';
  h.sandbox.Session.token = 'token-b2';
  h.sandbox.Session.societyId = 'soc-b';
  await h.sandbox.__test.bootstrapPortal();

  userADeferredSociety.resolve({
    id: 'soc-a',
    name: 'Alpha Heights',
    joinCode: 'ALPHA1',
    plan: 'STANDARD',
    subscriptionStatus: 'ACTIVE',
    subscriptionEndsAt: '2027-02-01T00:00:00Z'
  });
  await bootA2;
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens');
  assert.strictEqual(h.sandbox.state.society.id, 'soc-b');
  assert.strictEqual(h.elements.billingSocietyName.textContent, 'Beta Gardens');
});

test('stale samaaj:unauthorized events and delayed api.js 401 responses cannot clear a newer session', async () => {
  // Part 1: app.js listener ignores events carrying a stale token.
  const h = createHarness();
  h.sandbox.window.logout();
  h.sandbox.Session.token = 'token-b';
  h.sandbox.state.society.name = 'Beta Gardens';
  const authCountBeforeStale = h.authMessages.length;
  const genBeforeStale = h.sandbox.__test.getGeneration();

  h.sandbox.dispatchEvent('samaaj:unauthorized', { token: 'token-a' });
  assert.strictEqual(h.sandbox.Session.token, 'token-b');
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens');
  assert.strictEqual(h.sandbox.__test.getGeneration(), genBeforeStale);
  assert.strictEqual(h.authMessages.length, authCountBeforeStale);

  // Part 2: real frontend/api.js ignores delayed 401 from token-a after token-b is active.
  const store = new Map([['samaaj_token', 'token-a']]);
  Object.defineProperty(h.sandbox.Session, 'token', {
    get: () => (store.has('samaaj_token') ? store.get('samaaj_token') : null),
    set: (v) => {
      if (v === null || v === undefined) store.delete('samaaj_token');
      else store.set('samaaj_token', v);
    },
    configurable: true
  });
  const apiEvents = [];
  const fetchDeferred = createDeferred();
  const apiSandbox = {
    console,
    Date,
    Math,
    JSON,
    String,
    Object,
    Error,
    Promise,
    CustomEvent: function (type, opts) {
      this.type = type;
      this.detail = opts ? opts.detail : undefined;
    },
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k)
    },
    location: { protocol: 'http:', hostname: 'localhost', port: '8080', origin: 'http://localhost:8080' },
    fetch: () => fetchDeferred.promise,
    dispatchEvent: (evt) => {
      apiEvents.push(evt);
      h.sandbox.dispatchEvent(evt.type, evt.detail);
    }
  };
  apiSandbox.window = apiSandbox;
  vm.runInNewContext(apiSource, apiSandbox);

  const reqA = apiSandbox.Api.get('/societies/me');
  // User A logs out and User B logs in before User A's 401 arrives.
  store.set('samaaj_token', 'token-b');
  fetchDeferred.resolve({
    ok: false,
    status: 401,
    headers: { get: () => null },
    text: async () => JSON.stringify({ message: 'Expired' })
  });
  await assert.rejects(reqA, (err) => err && err.status === 401);
  assert.strictEqual(store.get('samaaj_token'), 'token-b', 'Stale 401 must not delete User B token');
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens', 'Stale 401 must not clear User B state');
  assert.strictEqual(h.sandbox.__test.getGeneration(), genBeforeStale);
  assert.strictEqual(apiEvents.length, 0, 'Stale 401 must not dispatch samaaj:unauthorized for User B');
});

test('genuine current-session 401 clears credentials and state, and duplicate 401 events do not corrupt auth message', async () => {
  const store = new Map([['samaaj_token', 'token-a']]);
  let checkoutOpts = null;
  let observedTokenDuringEvent = undefined;
  let dispatchedDetail = null;
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/subscriptions/create-order') {
        return { razorpayOrderId: 'order_cur_401', amount: 499900, currency: 'INR', keyId: 'rzp_test_key' };
      }
      if (p === '/subscriptions/verify-payment') {
        return apiSandbox.Api.post('/subscriptions/verify-payment', {});
      }
      return null;
    }
  });
  h.sandbox.Session.token = 'token-a';
  // Keep Session.token synchronized with the shared localStorage map like real Session.js.
  Object.defineProperty(h.sandbox.Session, 'token', {
    get: () => (store.has('samaaj_token') ? store.get('samaaj_token') : null),
    set: (v) => {
      if (v === null || v === undefined) store.delete('samaaj_token');
      else store.set('samaaj_token', v);
    },
    configurable: true
  });
  const origClear = h.sandbox.Session.clear.bind(h.sandbox.Session);
  h.sandbox.Session.clear = () => {
    store.delete('samaaj_token');
    origClear();
  };

  const apiSandbox = {
    console,
    Date,
    Math,
    JSON,
    String,
    Object,
    Error,
    Promise,
    CustomEvent: function (type, opts) {
      this.type = type;
      this.detail = opts ? opts.detail : undefined;
    },
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k)
    },
    location: { protocol: 'http:', hostname: 'localhost', port: '8080', origin: 'http://localhost:8080' },
    fetch: async () => ({
      ok: false,
      status: 401,
      headers: { get: () => null },
      text: async () => JSON.stringify({ message: 'Expired' })
    }),
    dispatchEvent: (evt) => {
      observedTokenDuringEvent = store.has('samaaj_token') ? store.get('samaaj_token') : null;
      dispatchedDetail = evt.detail;
      h.sandbox.dispatchEvent(evt.type, evt.detail);
    }
  };
  apiSandbox.window = apiSandbox;
  vm.runInNewContext(apiSource, apiSandbox);

  h.sandbox.Razorpay = function (opts) {
    checkoutOpts = opts;
    this.open = () => {};
  };
  await h.sandbox.__test.startPlanCheckout();
  checkoutOpts.handler({
    razorpay_order_id: 'order_cur_401',
    razorpay_payment_id: 'pay_cur_401',
    razorpay_signature: 'sig_cur_401'
  });
  await flushMicrotasks();

  assert.strictEqual(observedTokenDuringEvent, 'token-a', 'Event must fire while active token is still readable');
  assert.strictEqual(dispatchedDetail.token, 'token-a');
  assert.strictEqual(dispatchedDetail.sessionGeneration, undefined, 'api.js emits { token } only, without sessionGeneration');
  assert.strictEqual(store.has('samaaj_token'), false, 'Current-session 401 must remove stored token');
  assert.strictEqual(h.sandbox.__test.getPendingVerification(), null);
  assert.strictEqual(h.sandbox.state.society.plan, null);
  assert.strictEqual(h.sandbox.state.society.subscriptionStatus, null);
  assert.strictEqual(h.authMessages.length, 1);
  assert(h.authMessages[0].includes('Do not start another payment yet'));

  // Duplicate 401 events (stale token, empty detail, or no detail) must no-op and preserve the message.
  const genAfterFirst401 = h.sandbox.__test.getGeneration();
  h.sandbox.dispatchEvent('samaaj:unauthorized', { token: 'token-a' });
  h.sandbox.dispatchEvent('samaaj:unauthorized', {});
  h.sandbox.dispatchEvent('samaaj:unauthorized');
  assert.strictEqual(h.sandbox.__test.getGeneration(), genAfterFirst401);
  assert.strictEqual(h.authMessages.length, 1);
  assert(h.authMessages[0].includes('Do not start another payment yet'));
});

test('api.js-generated non-payment 401 clears session and normal login-logout-login works cleanly', async () => {
  const store = new Map([['samaaj_token', 'token-a']]);
  let emittedEvent = null;
  let activeProfile = { firstName: 'Alice', lastName: 'Admin', email: 'alice@soca.test', role: 'ADMIN' };
  let activeSociety = { id: 'soc-a', name: 'Alpha', joinCode: 'ALPHA', plan: 'STANDARD', subscriptionStatus: 'ACTIVE', subscriptionEndsAt: '2027-02-01T00:00:00Z' };

  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/users/me') return activeProfile;
      if (p === '/societies/me') return activeSociety;
      return null;
    }
  });
  Object.defineProperty(h.sandbox.Session, 'token', {
    get: () => (store.has('samaaj_token') ? store.get('samaaj_token') : null),
    set: (v) => {
      if (v === null || v === undefined) store.delete('samaaj_token');
      else store.set('samaaj_token', v);
    },
    configurable: true
  });
  const origClear = h.sandbox.Session.clear.bind(h.sandbox.Session);
  h.sandbox.Session.clear = () => {
    store.delete('samaaj_token');
    origClear();
  };

  const apiSandbox = {
    console,
    Date,
    Math,
    JSON,
    String,
    Object,
    Error,
    Promise,
    CustomEvent: function (type, opts) {
      this.type = type;
      this.detail = opts ? opts.detail : undefined;
    },
    localStorage: {
      getItem: (k) => (store.has(k) ? store.get(k) : null),
      setItem: (k, v) => store.set(k, String(v)),
      removeItem: (k) => store.delete(k)
    },
    location: { protocol: 'http:', hostname: 'localhost', port: '8080', origin: 'http://localhost:8080' },
    fetch: async () => ({
      ok: false,
      status: 401,
      headers: { get: () => null },
      text: async () => JSON.stringify({ message: 'Expired' })
    }),
    dispatchEvent: (evt) => {
      emittedEvent = evt;
      h.sandbox.dispatchEvent(evt.type, evt.detail);
    }
  };
  apiSandbox.window = apiSandbox;
  vm.runInNewContext(apiSource, apiSandbox);

  // Normal login initializes state.
  await h.sandbox.__test.bootstrapPortal();
  assert.strictEqual(h.sandbox.state.society.name, 'Alpha');

  // Production api.js-generated 401 (no pendingVerification) is accepted by listener.
  await assert.rejects(() => apiSandbox.Api.get('/complaints'), (err) => err && err.status === 401);
  assert.strictEqual(emittedEvent.type, 'samaaj:unauthorized');
  assert.strictEqual(emittedEvent.detail.token, 'token-a');
  assert.strictEqual(emittedEvent.detail.sessionGeneration, undefined);
  assert.strictEqual(store.has('samaaj_token'), false);
  assert.strictEqual(h.sandbox.state.society.name, '');
  assert.deepStrictEqual(h.authMessages, ['Your session has expired. Please sign in again.']);

  // Subsequent login -> logout -> login works cleanly with no stale state.
  store.set('samaaj_token', 'token-b');
  activeProfile = { firstName: 'Bob', lastName: 'Admin', email: 'bob@socb.test', role: 'ADMIN' };
  activeSociety = { id: 'soc-b', name: 'Beta', joinCode: 'BETA', plan: 'TRIAL', subscriptionStatus: 'TRIAL', trialEndsAt: '2027-01-20T00:00:00Z' };
  await h.sandbox.__test.bootstrapPortal();
  assert.strictEqual(h.sandbox.state.user.email, 'bob@socb.test');
  assert.strictEqual(h.sandbox.state.society.name, 'Beta');
  h.sandbox.window.logout();
  assert.strictEqual(store.has('samaaj_token'), false);
  assert.strictEqual(h.sandbox.state.society.name, '');
});

test('delayed non-billing domain loaders from User A cannot repopulate User B state', async () => {
  const deferred = {
    complaints: createDeferred(),
    bills: createDeferred(),
    issues: createDeferred(),
    announcements: createDeferred(),
    residents: createDeferred(),
    stats: createDeferred(),
    group: createDeferred(),
    adminUsers: createDeferred()
  };
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/groups/my-group') return deferred.group.promise;
      return null;
    }
  });
  h.sandbox.Data.loadComplaints = () => deferred.complaints.promise;
  h.sandbox.Data.loadBills = () => deferred.bills.promise;
  h.sandbox.Data.loadIssues = () => deferred.issues.promise;
  h.sandbox.Data.loadAnnouncements = () => deferred.announcements.promise;
  h.sandbox.Data.loadResidents = () => deferred.residents.promise;
  h.sandbox.Data.loadDashboardStats = () => deferred.stats.promise;
  h.sandbox.Data.loadAdminUsers = () => deferred.adminUsers.promise;

  // Start all User A loaders before logout.
  const pendingLoads = [
    h.sandbox.__test.loadComplaints(0),
    h.sandbox.__test.loadBills(0),
    h.sandbox.__test.loadIssues(0),
    h.sandbox.__test.loadAnnouncements(0),
    h.sandbox.__test.loadResidents(0),
    h.sandbox.__test.loadDashboardStats(),
    h.sandbox.__test.loadMyGroup(),
    h.sandbox.__test.loadAdminUsers(0)
  ];
  await flushMicrotasks();

  // User A logs out and User B enters workspace.
  h.sandbox.window.logout();
  h.sandbox.state.complaints = [{ id: 'b-complaint' }];
  h.sandbox.state.bills = [{ id: 'b-bill' }];
  h.sandbox.state.issues = [{ id: 'b-issue' }];
  h.sandbox.state.announcements = [{ id: 'b-notice' }];
  h.sandbox.state.residents = [{ id: 'b-resident' }];
  h.sandbox.state.stats = { total: 1 };
  h.sandbox.state.chatGroups = [{ id: 'b-group' }];
  h.sandbox.state.adminUsers = [{ id: 'b-user' }];

  // Resolve all delayed User A responses.
  deferred.complaints.resolve({ items: [{ id: 'a-complaint' }] });
  deferred.bills.resolve({ items: [{ id: 'a-bill' }] });
  deferred.issues.resolve({ items: [{ id: 'a-issue' }] });
  deferred.announcements.resolve({ items: [{ id: 'a-notice' }] });
  deferred.residents.resolve({ items: [{ id: 'a-resident' }] });
  deferred.stats.resolve({ total: 999 });
  deferred.group.resolve({ id: 'a-group', name: 'Alpha Group', members: [{ id: 'a-member' }] });
  deferred.adminUsers.resolve({ items: [{ id: 'a-user' }] });
  await Promise.all(pendingLoads);

  assert.strictEqual(h.sandbox.state.complaints[0].id, 'b-complaint');
  assert.strictEqual(h.sandbox.state.bills[0].id, 'b-bill');
  assert.strictEqual(h.sandbox.state.issues[0].id, 'b-issue');
  assert.strictEqual(h.sandbox.state.announcements[0].id, 'b-notice');
  assert.strictEqual(h.sandbox.state.residents[0].id, 'b-resident');
  assert.strictEqual(h.sandbox.state.stats.total, 1);
  assert.strictEqual(h.sandbox.state.chatGroups[0].id, 'b-group');
  assert.strictEqual(h.sandbox.state.adminUsers[0].id, 'b-user');
});

test('platform state and DOM are cleared on logout and stale platform responses cannot affect a newer session', async () => {
  const societiesDeferred = createDeferred();
  const metricsDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies') return societiesDeferred.promise;
      if (p === '/platform/overview') return metricsDeferred.promise;
      return null;
    }
  });
  h.elements.platformSocietiesTableBody = { innerHTML: '<tr><td>old</td></tr>' };
  h.elements.platformTotalSocieties = { textContent: '5' };
  h.elements.platformActiveSocieties = { textContent: '4' };
  h.elements.platformPendingSocieties = { textContent: '1' };
  h.elements.infraJvmUsed = { textContent: '512 MB / 4096 MB' };
  h.elements.infraUptime = { textContent: '9 hrs, 10 mins' };
  h.sandbox.state.platformSocieties = [{ id: 'soc-old', name: 'Old Society' }];

  const socReqA = h.sandbox.__test.loadPlatformSocieties();
  const metricsReqA = h.sandbox.__test.fetchLivePlatformMetrics();
  await flushMicrotasks();

  // Logout clears platformSocieties and resets platform DOM.
  h.sandbox.window.logout();
  assert.strictEqual(Array.isArray(h.sandbox.state.platformSocieties), true);
  assert.strictEqual(h.sandbox.state.platformSocieties.length, 0);
  assert.strictEqual(h.elements.platformTotalSocieties.textContent, 0);
  assert.strictEqual(h.elements.platformActiveSocieties.textContent, 0);
  assert.strictEqual(h.elements.platformPendingSocieties.textContent, 0);
  assert.strictEqual(h.elements.infraJvmUsed.textContent, '—');
  assert.strictEqual(h.elements.infraUptime.textContent, '—');
  assert(h.elements.platformSocietiesTableBody.innerHTML.includes('No societies registered yet'));

  // Session B logs in; delayed responses from Session A resolve.
  h.sandbox.Session.token = 'token-b';
  societiesDeferred.resolve({
    content: [{ id: 'soc-a', name: 'Alpha Registry', status: 'ACTIVE', totalFlats: 100, occupiedFlats: 90 }]
  });
  metricsDeferred.resolve({ usedMemoryMb: 2048, maxMemoryMb: 4096, uptimeSeconds: 7200 });
  await Promise.all([socReqA, metricsReqA]);

  assert.strictEqual(h.sandbox.state.platformSocieties.length, 0, 'Stale societies response must not restore state');
  assert.strictEqual(h.elements.platformTotalSocieties.textContent, 0);
  assert.strictEqual(h.elements.infraJvmUsed.textContent, '—');
  assert.strictEqual(h.elements.infraUptime.textContent, '—');
  assert(!h.elements.platformSocietiesTableBody.innerHTML.includes('Alpha Registry'));

  // Also ensure stale failure (status 0) does not emit a toast in Session B.
  const failDeferred = createDeferred();
  const hFail = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies') return failDeferred.promise;
      return null;
    }
  });
  const failReqA = hFail.sandbox.__test.loadPlatformSocieties();
  await flushMicrotasks();
  hFail.sandbox.window.logout();
  const err = new Error('offline');
  err.status = 0;
  failDeferred.reject(err);
  await failReqA;
  assert.strictEqual(hFail.toasts.length, 0, 'Stale platform load error must not toast in new session');
});

test('delayed lookupJoinCode from User A cannot modify User B society state, sidebar, modal, or toasts', async () => {
  const joinDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/join/ALPHA1') return joinDeferred.promise;
      if (p === '/societies/join/BETA02') return { name: 'Beta Verified', joinCode: 'BETA02' };
      return null;
    }
  });

  const lookupA = h.sandbox.__test.lookupJoinCode('ALPHA1', 'Alpha');
  await flushMicrotasks();

  h.sandbox.window.logout();
  h.sandbox.Session.token = 'token-b';
  h.sandbox.state.society.name = 'Beta Gardens';
  h.sandbox.state.society.code = 'BETA02';
  h.sandbox.societySwitcherCard.textContent = 'Beta Gardens';
  h.sandbox.sidebarSocietyCode.textContent = 'BETA02';

  joinDeferred.resolve({ name: 'Alpha Heights', joinCode: 'ALPHA1' });
  const resultA = await lookupA;

  assert.strictEqual(resultA, false);
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Gardens');
  assert.strictEqual(h.sandbox.state.society.code, 'BETA02');
  assert.strictEqual(h.sandbox.societySwitcherCard.textContent, 'Beta Gardens');
  assert.strictEqual(h.sandbox.sidebarSocietyCode.textContent, 'BETA02');
  assert.strictEqual(h.closedModals.length, 0);
  assert.strictEqual(h.toasts.length, 0);

  // Active session lookup still works normally.
  const resultB = await h.sandbox.__test.lookupJoinCode('BETA02', 'Fallback');
  assert.strictEqual(resultB, true);
  assert.strictEqual(h.sandbox.state.society.name, 'Beta Verified');
  assert.strictEqual(h.sandbox.societySwitcherCard.textContent, 'Beta Verified');
  assert.deepStrictEqual(h.closedModals, ['societyModal']);
  assert.strictEqual(h.toasts.length, 1);
  assert(h.toasts[0].msg.includes('Beta Verified'));

  // Stale lookupJoinCode failure must also not toast in User B's session.
  const joinFailDeferred = createDeferred();
  const hFail = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/join/BAD') return joinFailDeferred.promise;
      return null;
    }
  });
  const failA = hFail.sandbox.__test.lookupJoinCode('BAD', null);
  await flushMicrotasks();
  hFail.sandbox.window.logout();
  const err = new Error('not found');
  err.status = 404;
  joinFailDeferred.reject(err);
  assert.strictEqual(await failA, false);
  assert.strictEqual(hFail.toasts.length, 0);
});

test('refreshBilling overwrites non-zero flat counts with 0 and preserves counts only when omitted or null', async () => {
  let payload = {
    id: 'soc-1',
    name: 'Test Society',
    joinCode: 'TEST01',
    totalFlats: 0,
    occupiedFlats: 0,
    plan: 'STANDARD',
    subscriptionStatus: 'ACTIVE',
    trialEndsAt: null,
    subscriptionEndsAt: '2027-02-01T00:00:00Z'
  };
  const h = createHarness({
    apiHandler: async (_m, p) => {
      if (p === '/societies/me') return payload;
      return null;
    }
  });
  h.sandbox.state.society.totalFlats = 120;
  h.sandbox.state.society.occupiedFlats = 95;

  await h.sandbox.window.refreshBilling();
  assert.strictEqual(h.sandbox.state.society.totalFlats, 0, 'Backend 0 must overwrite previous non-zero totalFlats');
  assert.strictEqual(h.sandbox.state.society.occupiedFlats, 0, 'Backend 0 must overwrite previous non-zero occupiedFlats');

  // Non-zero values update, then null/omitted fields preserve existing values.
  payload = Object.assign({}, payload, { totalFlats: 80, occupiedFlats: 60 });
  await h.sandbox.window.refreshBilling();
  assert.strictEqual(h.sandbox.state.society.totalFlats, 80);
  assert.strictEqual(h.sandbox.state.society.occupiedFlats, 60);

  payload = {
    id: 'soc-1',
    name: 'Test Society',
    joinCode: 'TEST01',
    totalFlats: null,
    plan: 'STANDARD',
    subscriptionStatus: 'ACTIVE',
    trialEndsAt: null,
    subscriptionEndsAt: '2027-02-01T00:00:00Z'
  };
  await h.sandbox.window.refreshBilling();
  assert.strictEqual(h.sandbox.state.society.totalFlats, 80, 'null totalFlats must preserve existing value');
  assert.strictEqual(h.sandbox.state.society.occupiedFlats, 60, 'omitted occupiedFlats must preserve existing value');
});

test('handleVerifySociety ignores delayed success/error after session switch and updates normally in active session', async () => {
  // Stale success after logout/login must not mutate User B state, re-render stale data, or toast.
  const patchDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (m, p) => {
      if (m === 'PATCH' && p === '/societies/soc-a/verify') return patchDeferred.promise;
      return null;
    }
  });
  h.elements.platformSocietiesTableBody = { innerHTML: '' };
  h.elements.platformTotalSocieties = { textContent: '0' };
  h.elements.platformActiveSocieties = { textContent: '0' };
  h.elements.platformPendingSocieties = { textContent: '0' };
  const socA = { id: 'soc-a', name: 'Alpha', code: 'REG-A', status: 'PENDING_VERIFICATION', flats: 10, occupiedFlats: 5 };
  h.sandbox.state.platformSocieties = [socA];

  await h.sandbox.window.handleVerifySociety('soc-a', true);
  await flushMicrotasks();

  h.sandbox.window.logout();
  h.sandbox.Session.token = 'token-b';
  const socB = { id: 'soc-b', name: 'Beta', code: 'REG-B', status: 'PENDING_VERIFICATION', flats: 20, occupiedFlats: 12 };
  h.sandbox.state.platformSocieties = [socB];
  h.sandbox.window.renderPlatformSocieties();
  const tableBefore = h.elements.platformSocietiesTableBody.innerHTML;

  patchDeferred.resolve({});
  await flushMicrotasks();

  assert.strictEqual(socA.status, 'PENDING_VERIFICATION', 'Stale verify must not mutate old society object');
  assert.strictEqual(socB.status, 'PENDING_VERIFICATION', 'Stale verify must not mutate User B society');
  assert.strictEqual(h.elements.platformSocietiesTableBody.innerHTML, tableBefore);
  assert.strictEqual(h.toasts.length, 0);

  // Stale failure after logout must not toast in User B's session.
  const patchFailDeferred = createDeferred();
  const hFail = createHarness({
    apiHandler: async (m, p) => {
      if (m === 'PATCH' && p === '/societies/soc-a/verify') return patchFailDeferred.promise;
      return null;
    }
  });
  hFail.sandbox.state.platformSocieties = [{ id: 'soc-a', name: 'Alpha', code: 'REG-A', status: 'PENDING_VERIFICATION' }];
  await hFail.sandbox.window.handleVerifySociety('soc-a', false);
  await flushMicrotasks();
  hFail.sandbox.window.logout();
  patchFailDeferred.reject(new Error('server error'));
  await flushMicrotasks();
  assert.strictEqual(hFail.toasts.length, 0);

  // Active-session success updates status, re-renders table, and shows toast.
  const hOk = createHarness({
    apiHandler: async (m, p) => (m === 'PATCH' && p === '/societies/soc-ok/verify' ? {} : null)
  });
  hOk.elements.platformSocietiesTableBody = { innerHTML: '' };
  hOk.elements.platformTotalSocieties = { textContent: '0' };
  hOk.elements.platformActiveSocieties = { textContent: '0' };
  hOk.elements.platformPendingSocieties = { textContent: '0' };
  hOk.sandbox.state.platformSocieties = [{ id: 'soc-ok', name: 'Gamma', code: 'REG-G', status: 'PENDING_VERIFICATION', flats: 30, occupiedFlats: 25 }];

  await hOk.sandbox.window.handleVerifySociety('soc-ok', true);
  await flushMicrotasks();
  assert.strictEqual(hOk.sandbox.state.platformSocieties[0].status, 'ACTIVE');
  assert.strictEqual(hOk.elements.platformActiveSocieties.textContent, 1);
  assert.strictEqual(hOk.elements.platformPendingSocieties.textContent, 0);
  assert.strictEqual(hOk.toasts.length, 1);
  assert(hOk.toasts[0].msg.includes('Approved society: Gamma'));
});

test('handleOnboardSocietySubmit ignores delayed response after session switch, always re-enables button, and succeeds when active', async () => {
  const registerDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (m, p) => {
      if (m === 'POST' && p === '/societies/register') return registerDeferred.promise;
      if (m === 'GET' && p === '/societies') return { content: [{ id: 'soc-stale', name: 'Stale Society', status: 'PENDING_VERIFICATION' }] };
      return null;
    }
  });
  h.elements.newSocietyName = { value: 'Alpha New' };
  h.elements.newSocietyFlats = { value: '50' };
  const submitBtn = { disabled: false };
  const fakeEvent = {
    preventDefault() {},
    target: { querySelector: (sel) => (sel === 'button[type="submit"]' ? submitBtn : null) }
  };

  const runA = h.sandbox.window.handleOnboardSocietySubmit(fakeEvent);
  assert.strictEqual(submitBtn.disabled, true, 'Button must disable while request is in flight');
  await flushMicrotasks();

  h.sandbox.window.logout();
  h.sandbox.Session.token = 'token-b';
  h.sandbox.state.platformSocieties = [{ id: 'soc-b', name: 'Beta Existing', status: 'ACTIVE' }];

  registerDeferred.resolve({});
  await runA;

  assert.strictEqual(submitBtn.disabled, false, 'finally block must re-enable submit button even after session switch');
  assert.strictEqual(h.closedModals.length, 0, 'Stale onboarding must not close User B modal');
  assert.strictEqual(h.toasts.length, 0, 'Stale onboarding must not emit toast in User B session');
  assert.strictEqual(h.apiCalls.filter((c) => c.path === '/societies').length, 0, 'Stale onboarding must not reload societies');
  assert.strictEqual(h.sandbox.state.platformSocieties[0].id, 'soc-b');

  // Stale error must not toast and must still re-enable button.
  const failDeferred = createDeferred();
  const hFail = createHarness({
    apiHandler: async (m, p) => (m === 'POST' && p === '/societies/register' ? failDeferred.promise : null)
  });
  const failBtn = { disabled: false };
  const failRun = hFail.sandbox.window.handleOnboardSocietySubmit({
    preventDefault() {},
    target: { querySelector: () => failBtn }
  });
  await flushMicrotasks();
  hFail.sandbox.window.logout();
  failDeferred.reject(new Error('boom'));
  await failRun;
  assert.strictEqual(failBtn.disabled, false);
  assert.strictEqual(hFail.toasts.length, 0);

  // Active-session success closes modal, toasts, reloads platform societies, and re-enables button.
  const hOk = createHarness({
    apiHandler: async (m, p) => {
      if (m === 'POST' && p === '/societies/register') return {};
      if (m === 'GET' && p === '/societies') return { content: [{ id: 'soc-new', name: 'Gamma New', status: 'PENDING_VERIFICATION' }] };
      return null;
    }
  });
  hOk.elements.newSocietyName = { value: 'Gamma New' };
  hOk.elements.newSocietyFlats = { value: '80' };
  hOk.elements.platformSocietiesTableBody = { innerHTML: '' };
  hOk.elements.platformTotalSocieties = { textContent: '0' };
  hOk.elements.platformActiveSocieties = { textContent: '0' };
  hOk.elements.platformPendingSocieties = { textContent: '0' };
  const okBtn = { disabled: false };

  await hOk.sandbox.window.handleOnboardSocietySubmit({
    preventDefault() {},
    target: { querySelector: () => okBtn }
  });
  assert.strictEqual(okBtn.disabled, false);
  assert.deepStrictEqual(hOk.closedModals, ['onboardSocietyModal']);
  assert.strictEqual(hOk.toasts.length, 1);
  assert(hOk.toasts[0].msg.includes('Gamma New'));
  assert.strictEqual(hOk.sandbox.state.platformSocieties[0].id, 'soc-new');
});

test('handleSendPlatformBroadcast ignores delayed response after session switch without clearing User B inputs or toasting', async () => {
  const broadcastDeferred = createDeferred();
  const h = createHarness({
    apiHandler: async (m, p) => (m === 'POST' && p === '/platform/broadcast' ? broadcastDeferred.promise : null)
  });
  h.elements.platformBroadcastCategory = { value: 'SYSTEM_UPDATE' };
  h.elements.platformBroadcastHeadline = { value: 'User A Notice' };
  h.elements.platformBroadcastVersion = { value: 'v2.6' };
  h.elements.platformBroadcastNotes = { value: 'User A notes' };

  const runA = h.sandbox.window.handleSendPlatformBroadcast({ preventDefault() {} });
  await flushMicrotasks();

  // Logout clears User A's optimistic notification; User B types a new draft.
  h.sandbox.window.logout();
  h.sandbox.Session.token = 'token-b';
  h.elements.platformBroadcastHeadline.value = 'User B Draft';
  h.elements.platformBroadcastNotes.value = 'User B draft notes';
  const notifRendersBeforeStale = h.getNotificationRenderCount();

  broadcastDeferred.resolve({});
  await runA;

  assert.strictEqual(h.elements.platformBroadcastHeadline.value, 'User B Draft', 'Stale broadcast must not clear User B headline');
  assert.strictEqual(h.elements.platformBroadcastNotes.value, 'User B draft notes', 'Stale broadcast must not clear User B notes');
  assert.strictEqual(h.sandbox.state.notifications.length, 0, 'Stale broadcast must not repopulate notifications');
  assert.strictEqual(h.getNotificationRenderCount(), notifRendersBeforeStale);
  assert.strictEqual(h.toasts.length, 0, 'Stale broadcast must not toast in User B session');

  // Stale error must not toast or clear User B inputs.
  const failDeferred = createDeferred();
  const hFail = createHarness({
    apiHandler: async (m, p) => (m === 'POST' && p === '/platform/broadcast' ? failDeferred.promise : null)
  });
  hFail.elements.platformBroadcastCategory = { value: 'SYSTEM_UPDATE' };
  hFail.elements.platformBroadcastHeadline = { value: 'Old' };
  hFail.elements.platformBroadcastVersion = { value: 'v2.6' };
  hFail.elements.platformBroadcastNotes = { value: 'Old notes' };
  const failRun = hFail.sandbox.window.handleSendPlatformBroadcast({ preventDefault() {} });
  await flushMicrotasks();
  hFail.sandbox.window.logout();
  hFail.elements.platformBroadcastHeadline.value = 'New User Headline';
  hFail.elements.platformBroadcastNotes.value = 'New User Notes';
  failDeferred.reject(new Error('network error'));
  await failRun;
  assert.strictEqual(hFail.toasts.length, 0);
  assert.strictEqual(hFail.elements.platformBroadcastHeadline.value, 'New User Headline');
  assert.strictEqual(hFail.elements.platformBroadcastNotes.value, 'New User Notes');

  // Active-session success toasts and clears inputs.
  const hOk = createHarness({
    apiHandler: async (m, p) => (m === 'POST' && p === '/platform/broadcast' ? {} : null)
  });
  hOk.elements.platformBroadcastCategory = { value: 'SYSTEM_UPDATE' };
  hOk.elements.platformBroadcastHeadline = { value: 'Maintenance' };
  hOk.elements.platformBroadcastVersion = { value: 'v2.7' };
  hOk.elements.platformBroadcastNotes = { value: 'Scheduled window' };

  await hOk.sandbox.window.handleSendPlatformBroadcast({ preventDefault() {} });
  assert.strictEqual(hOk.toasts.length, 1);
  assert(hOk.toasts[0].msg.includes('Global Platform Broadcast dispatched'));
  assert.strictEqual(hOk.elements.platformBroadcastHeadline.value, '');
  assert.strictEqual(hOk.elements.platformBroadcastNotes.value, '');
  assert.strictEqual(hOk.sandbox.state.notifications.length, 1);
});

test('logout clears floating toast timer and DOM, stale toast callback cannot dismiss User B toast, and new-session toast works', () => {
  const h = createHarness();
  const classes = new Set();
  const toastEl = {
    classList: {
      add: (c) => classes.add(c),
      remove: (c) => classes.delete(c),
      toggle: (c, force) => {
        if (force) classes.add(c);
        else classes.delete(c);
      },
      contains: (c) => classes.has(c)
    }
  };
  const toastMsgEl = { textContent: '' };
  h.elements.appFloatingToast = toastEl;
  h.elements.floatingToastMsg = toastMsgEl;
  h.elements.toastIconSuccess = { style: { display: '' } };
  h.elements.toastIconError = { style: { display: '' } };

  // User A sees the payment-pending error toast.
  h.sandbox.__test.realShowFloatingToast(
    'Payment was submitted, but confirmation is delayed or still pending.',
    'error'
  );
  assert.strictEqual(classes.has('show'), true);
  assert.strictEqual(classes.has('is-error'), true);
  assert(toastMsgEl.textContent.includes('confirmation is delayed'));
  assert.strictEqual(h.timers.size, 1);
  const timerA = Array.from(h.timers.values())[0];
  assert.strictEqual(timerA.delay, 6500);
  const staleCallbackA = timerA.fn;

  // User A logs out before the 6.5s timer expires.
  h.sandbox.window.logout();
  assert.strictEqual(classes.has('show'), false, 'Logout must hide floating toast');
  assert.strictEqual(classes.has('is-error'), false, 'Logout must clear error toast class');
  assert.strictEqual(toastMsgEl.textContent, '', 'Logout must clear toast message text');
  assert.strictEqual(h.timers.size, 0, 'Logout must cancel pending toast timer');
  assert.strictEqual(h.clearedTimers.includes(timerA.id), true);
  assert.strictEqual(h.sandbox.__test.getToastTimer(), null);

  // User B logs in and triggers a legitimate new-session toast.
  h.sandbox.Session.token = 'token-b';
  h.sandbox.__test.realShowFloatingToast('Welcome to Beta Gardens.', 'success');
  assert.strictEqual(classes.has('show'), true);
  assert.strictEqual(classes.has('is-error'), false);
  assert.strictEqual(toastMsgEl.textContent, 'Welcome to Beta Gardens.');
  assert.strictEqual(h.timers.size, 1);
  const timerB = Array.from(h.timers.values())[0];
  assert.strictEqual(timerB.delay, 2800);

  // A retained stale callback from User A must not dismiss User B's toast or clear User B's timer.
  staleCallbackA();
  assert.strictEqual(classes.has('show'), true, 'Stale toast callback must not hide User B toast');
  assert.strictEqual(toastMsgEl.textContent, 'Welcome to Beta Gardens.');
  assert.strictEqual(h.sandbox.__test.getToastTimer(), timerB.id);

  // User B's own timer dismisses cleanly.
  h.fireAllTimers();
  assert.strictEqual(classes.has('show'), false);
  assert.strictEqual(h.timers.size, 0);
  assert.strictEqual(h.sandbox.__test.getToastTimer(), null);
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
  console.log(`\nALL ${passed}/${tests.length} RAZORPAY LOADER TESTS PASSED`);
})().catch((err) => {
  console.error('FAIL:', err);
  process.exit(1);
});

#!/usr/bin/env node
'use strict';

/*
 * Offline, real-Chrome, same-origin iframe check for the huoke workbench.
 *
 * The test starts Vite itself with HUOKE_UI_BASE=/huoke/. It serves the
 * test-only host page (huoke-iframe-host.html) and every /huoke/api response
 * through Playwright routes, so no Java app, backend, account, or network
 * service is involved. The host sets a per-run synthetic token in
 * sessionStorage before creating the iframe; every API fixture rejects any
 * request whose Authorization header does not carry exactly that token.
 *
 * Requirements: Node 22+, frontend node_modules already installed, Google
 * Chrome, and Playwright for Node. If Playwright is not in node_modules, make
 * it resolvable (for example with NODE_PATH or PLAYWRIGHT_MODULE), then run:
 *
 *   node tests/check-huoke-iframe.cjs
 *
 * CHROME may override the Chrome executable path.
 */

const crypto = require('node:crypto');
const fs = require('node:fs');
const net = require('node:net');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');
const { isDeepStrictEqual } = require('node:util');

const ROOT = path.resolve(__dirname, '..');
const FRONTEND = path.join(ROOT, 'modules', 'huoke', 'frontend');
const HOST_PAGE = path.join(__dirname, 'huoke-iframe-host.html');
const HOST_PATH = '/__huoke-iframe-host';
const CHROME = process.env.CHROME || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const PREFERRED_PORT = 5173;
const CONFLICT_DETAIL = '群聊选择已过期：另一个窗口已更新选群，请刷新后重试。';

const NOW = '2026-12-29T04:30:00+08:00';

const GROUPS = {
  sources: {
    qq: {
      device_id: 'test-pc', account: 'qq-test', online: true, checked: NOW,
      status: '只读就绪',
      groups: { 88: { name: '测试群' }, 89: { name: '安静群' } },
      selected: ['88', '89'], version: 3,
      health: {
        88: {
          last_read: '2026-12-29T04:29:00+08:00', last_new: '2026-12-29T04:28:00+08:00',
          last_attempt: '2026-12-29T04:29:30+08:00', status: 'ready', fault: '',
          baseline: true, pending: 0,
        },
        89: {
          last_read: null, last_new: null, last_attempt: '2026-12-29T04:29:20+08:00',
          status: 'error', fault: 'binding_missing', baseline: false, pending: 0,
        },
      },
      binding_mode: 'bound', bound_rooms: ['88'],
      stats: { 88: { today: 3, pending: 1, oldest: '2026-12-29T03:00:00+08:00', leads: 2 } },
      gaps: { 88: { count: 1, last: '2026-12-29T03:30:00+08:00' } },
    },
    wechat: {
      device_id: 'test-pc', account: 'wx-test', online: true, checked: NOW,
      status: '只读就绪', groups: { w88: { name: '微信测试群' } }, selected: ['w88'],
      version: 2, binding_mode: 'foreground', bound_rooms: [], stats: {}, gaps: {},
    },
    telegram_reader: {
      device_id: 'test-pc', account: '123456', online: true, checked: NOW,
      status: '只读就绪', groups: { '-1001234567890': { name: 'Telegram 测试群' } },
      selected: [], version: 1, stats: {}, gaps: {},
    },
    ai: { status: '等待消息', checked: NOW },
    telegram: { status: '已绑定', checked: NOW, bound: true, report: '汇总平台已接受' },
  },
  counts: { pending: 1, ready: 1 },
  leads: [], page: 1, total: 0, customers: 0, unverified_leads: 0,
  notifications: { pending: 0, sent: 1, unconfirmed: 1, unknown: 0, blocked: 0 },
  switches: { ai: true, notify: false, read: true },
};

const FIXTURES = {
  '/overview': {
    role: 'reviewer', paused: true, real_send_enabled: false,
    cost: { estimated_usd: 0, unresolved_reserved_usd: 0 },
    product: { description: '', evidence: '', version: 1, unknown: [] },
    integrations: {},
  },
  '/messages': [],
  '/activity': { runs: [], events: [] },
  '/workspace/metrics': {
    counts: { review: 2, contact: 0, reply: 0, followup: 0 },
    outreach: {}, acquisition: { total: 2 }, channels: [],
  },
};

let passed = 0;
let failed = false;
let reporter;
let server;

class CheckFailure extends Error {}

function check(condition, label, detail = '') {
  if (!condition) throw new CheckFailure(`${label}${detail ? ` (${detail})` : ''}`);
  passed += 1;
  console.log(`PASS ${String(passed).padStart(2, '0')}  ${label}${detail ? ` — ${detail}` : ''}`);
}

function shortError(error) {
  return String(error && error.message ? error.message : error).split('\n')[0];
}

async function waitVisible(locator, label, timeout = 20000) {
  try {
    await locator.waitFor({ state: 'visible', timeout });
  } catch (error) {
    throw new CheckFailure(`${label}: ${shortError(error)}`);
  }
  check(true, label);
}

function loadPlaywright() {
  const moduleName = process.env.PLAYWRIGHT_MODULE || 'playwright';
  try {
    return require(moduleName);
  } catch (error) {
    throw new Error(
      `Cannot load Playwright (${moduleName}). Install it or set NODE_PATH/PLAYWRIGHT_MODULE ` +
      `to a node_modules directory containing playwright. ${error.message}`
    );
  }
}

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function canListen(port) {
  return new Promise(resolve => {
    const socket = net.createServer();
    socket.once('error', () => resolve(false));
    socket.listen(port, '127.0.0.1', () => socket.close(() => resolve(true)));
  });
}

async function freeEphemeralPort() {
  return new Promise((resolve, reject) => {
    const socket = net.createServer();
    socket.once('error', reject);
    socket.listen(0, '127.0.0.1', () => {
      const { port } = socket.address();
      socket.close(() => resolve(port));
    });
  });
}

async function choosePort() {
  if (await canListen(PREFERRED_PORT)) return PREFERRED_PORT;
  return freeEphemeralPort();
}

function portIsOpen(port) {
  return new Promise(resolve => {
    const socket = net.connect({ host: '127.0.0.1', port });
    let settled = false;
    const finish = value => {
      if (settled) return;
      settled = true;
      socket.destroy();
      resolve(value);
    };
    socket.once('connect', () => finish(true));
    socket.once('error', () => finish(false));
    socket.setTimeout(500, () => finish(false));
  });
}

function httpGet(url) {
  return new Promise((resolve, reject) => {
    const request = http.get(url, { agent: false, timeout: 3000 }, response => {
      const chunks = [];
      response.on('data', chunk => chunks.push(chunk));
      response.on('end', () => resolve({
        status: response.statusCode,
        headers: response.headers,
        body: Buffer.concat(chunks).toString('utf8'),
      }));
    });
    request.once('timeout', () => request.destroy(new Error('request timed out')));
    request.once('error', reject);
  });
}

function logTail(logPath, max = 4000) {
  try {
    const log = fs.readFileSync(logPath, 'utf8');
    return log.slice(-max);
  } catch {
    return '(no Vite log)';
  }
}

async function startVite(port) {
  const viteBin = path.join(FRONTEND, 'node_modules', 'vite', 'bin', 'vite.js');
  if (!fs.existsSync(viteBin)) throw new Error(`Vite is not installed at ${viteBin}`);
  const logPath = path.join(os.tmpdir(), `huoke-iframe-vite-${process.pid}-${port}.log`);
  const logFd = fs.openSync(logPath, 'w');
  const child = spawn(
    process.execPath,
    [viteBin, '--host', '127.0.0.1', '--port', String(port), '--strictPort'],
    {
      cwd: FRONTEND,
      env: { ...process.env, HUOKE_UI_BASE: '/huoke/' },
      stdio: ['ignore', logFd, logFd],
      windowsHide: true,
    }
  );
  fs.closeSync(logFd);
  child.once('error', () => {});
  const origin = `http://127.0.0.1:${port}`;
  const deadline = Date.now() + 45000;
  let last = '';
  while (Date.now() < deadline) {
    if (child.exitCode !== null) {
      throw new Error(`Vite exited during startup.\n${logTail(logPath)}`);
    }
    try {
      const response = await httpGet(`${origin}/huoke/embed`);
      if (response.status === 200 && /id=["']root["']/.test(response.body)) {
        return { child, port, origin, logPath };
      }
      last = `HTTP ${response.status}`;
    } catch (error) {
      last = shortError(error);
    }
    await sleep(200);
  }
  throw new Error(`Vite did not serve /huoke/embed within 45s (${last}).\n${logTail(logPath)}`);
}

async function stopVite(instance) {
  const { child, port, logPath } = instance;
  if (child.exitCode === null) {
    if (process.platform === 'win32') {
      spawnSync('taskkill', ['/PID', String(child.pid), '/T', '/F'], { stdio: 'ignore' });
    } else {
      child.kill('SIGTERM');
    }
  }
  const deadline = Date.now() + 10000;
  while (child.exitCode === null && Date.now() < deadline) await sleep(100);
  if (child.exitCode === null) {
    try { child.kill('SIGKILL'); } catch { /* already gone */ }
  }
  let open = true;
  const portDeadline = Date.now() + 10000;
  while (Date.now() < portDeadline) {
    open = await portIsOpen(port);
    if (!open) break;
    await sleep(100);
  }
  try { fs.unlinkSync(logPath); } catch { /* best effort */ }
  if (open) throw new Error(`Vite process ${child.pid} did not release port ${port}`);
}

function json(route, status, value) {
  return route.fulfill({
    status,
    contentType: 'application/json',
    body: JSON.stringify(value),
  });
}

function apiState() {
  return {
    groups: structuredClone(GROUPS),
    conflictNextSave: false,
    apiRequests: [],
    authFailures: [],
    localAuth: [],
    unexpectedApi: [],
    external: [],
    groupPosts: [],
    switchPosts: [],
  };
}

async function routeRequest(route, request, state, setup) {
  const requestUrl = request.url();
  const url = new URL(requestUrl);
  if (url.origin !== setup.origin) {
    state.external.push(requestUrl);
    await route.abort('blockedbyclient');
    return;
  }
  if (url.pathname === HOST_PATH) {
    await route.fulfill({
      status: 200,
      contentType: 'text/html; charset=utf-8',
      headers: { 'Cache-Control': 'no-store' },
      body: setup.hostHtml,
    });
    return;
  }
  if (url.pathname.startsWith('/huoke/api/')) {
    await fulfillApi(route, request, url, state, setup);
    return;
  }
  await route.continue();
}

async function fulfillApi(route, request, url, state, setup) {
  const method = request.method();
  const apiPath = url.pathname.slice('/huoke/api'.length);
  let body = null;
  if (request.postData() !== null) {
    try { body = request.postDataJSON(); } catch { body = request.postData(); }
  }
  const authorization = request.headers().authorization || '';
  const call = { method, path: apiPath, query: url.search, authorization, body };
  state.apiRequests.push(call);

  if (authorization !== `Bearer ${setup.token}`) {
    state.authFailures.push(call);
    call.status = 401;
    await json(route, 401, { detail: 'synthetic fixture token mismatch' });
    return;
  }
  if (apiPath.startsWith('/auth/')) {
    state.localAuth.push(call);
    call.status = 404;
    await json(route, 404, { detail: 'local auth endpoint is not available in tower-token mode' });
    return;
  }

  if (method === 'GET') {
    if (apiPath === '/groups') {
      call.status = 200;
      await json(route, 200, structuredClone(state.groups));
      return;
    }
    if (Object.prototype.hasOwnProperty.call(FIXTURES, apiPath)) {
      call.status = 200;
      await json(route, 200, structuredClone(FIXTURES[apiPath]));
      return;
    }
  } else if (method === 'POST' && apiPath === '/groups/switches') {
    state.switchPosts.push(body);
    const switches = state.groups.switches;
    const valid = body && typeof body === 'object' &&
      Object.keys(body).length === 1 && ['ai', 'notify', 'read'].includes(Object.keys(body)[0]) &&
      typeof body[Object.keys(body)[0]] === 'boolean';
    if (!valid) {
      call.status = 400;
      await json(route, 400, { detail: 'invalid switch fixture request' });
      return;
    }
    switches[Object.keys(body)[0]] = body[Object.keys(body)[0]];
    call.status = 200;
    await json(route, 200, {});
    return;
  } else if (method === 'POST' && apiPath === '/groups') {
    state.groupPosts.push(body);
    const source = body && state.groups.sources[body.platform];
    if (!source || !Array.isArray(body.groups) || !Number.isInteger(body.version)) {
      call.status = 400;
      await json(route, 400, { detail: 'invalid group fixture request' });
      return;
    }
    if (state.conflictNextSave) {
      // Simulate another window changing the selection between open and save.
      state.conflictNextSave = false;
      source.version += 1;
      call.status = 409;
      await json(route, 409, { detail: CONFLICT_DETAIL });
      return;
    }
    if (body.version !== source.version) {
      call.status = 409;
      await json(route, 409, { detail: CONFLICT_DETAIL });
      return;
    }
    source.selected = body.groups.slice();
    source.version += 1;
    call.status = 200;
    await json(route, 200, { ok: true });
    return;
  }

  state.unexpectedApi.push(call);
  call.status = 404;
  await json(route, 404, { detail: 'unexpected fixture API call' });
}

async function verifySameOriginAndToken(page, frame, token) {
  const values = await page.evaluate(() => {
    const iframe = document.querySelector('iframe[title="获客工作台"]');
    const child = iframe.contentWindow;
    return {
      hostOrigin: location.origin,
      childOrigin: child.location.origin,
      hostIsTop: window.top === window,
      childParentIsHost: child.parent === window,
      childTopIsHost: child.top === window,
      childPath: child.location.pathname,
      childSearch: child.location.search,
      srcAttribute: iframe.getAttribute('src'),
      hostToken: sessionStorage.getItem('poolguard-token'),
      childToken: child.sessionStorage.getItem('poolguard-token'),
      childReady: iframe.contentDocument.readyState,
    };
  });

  check(values.hostIsTop && values.childParentIsHost && values.childTopIsHost,
    'the workbench is loaded in a nested same-origin iframe, not as the top-level page');
  check(values.hostOrigin === values.childOrigin,
    'host page and workbench iframe have the same origin', values.hostOrigin);
  check(values.srcAttribute === '/huoke/embed' && values.childPath === '/huoke/embed' && values.childSearch === '',
    '/huoke/embed loaded without ?auth=local or any query string',
    `src=${values.srcAttribute}, frame=${values.childPath}${values.childSearch}`);
  check(values.hostToken === token && values.childToken === token,
    'host set the synthetic poolguard-token and the iframe can read it from sessionStorage');
  const frameUrl = new URL(frame.url());
  check(frameUrl.pathname === '/huoke/embed' && !frameUrl.searchParams.has('auth'),
    'Playwright observes the iframe URL as tower-token /huoke/embed', frameUrl.pathname);
}

async function runChecks(browser, setup, hostUrl) {
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
  });
  reporter.context = context;
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(String(error)));
  const state = apiState();
  reporter.page = page;
  reporter.state = state;
  await page.route('**/*', route => routeRequest(route, route.request(), state, setup));

  await page.goto(hostUrl, { waitUntil: 'domcontentloaded', timeout: 60000 });
  const frameLocator = page.frameLocator('iframe[title="获客工作台"]');
  await waitVisible(frameLocator.getByRole('heading', { name: '今日待办', exact: true }),
    'tower-token workbench rendered inside the iframe', 90000);
  await waitVisible(frameLocator.getByText('所有者审核', { exact: true }),
    'reviewer overview loaded without a local login screen');
  await waitVisible(frameLocator.getByRole('navigation', { name: '获客工作台' }),
    'workbench navigation is present inside the iframe');

  const iframeHandle = await page.locator('iframe[title="获客工作台"]').elementHandle();
  const frame = await iframeHandle.contentFrame();
  check(Boolean(frame), 'Playwright attached to the real child frame');
  if (!frame) throw new CheckFailure('child frame unavailable');

  await verifySameOriginAndToken(page, frame, setup.token);

  check((await frame.locator('.login').count()) === 0,
    'the local token/password login screen is not rendered in tower mode');
  check(!state.apiRequests.some(call => call.path === '/auth/mode'),
    'the iframe did not probe /auth/mode, so it took the tower-entry branch');
  check(state.apiRequests.some(call => call.path === '/overview') &&
    state.apiRequests.some(call => call.path === '/messages') &&
    state.apiRequests.some(call => call.path === '/activity') &&
    state.apiRequests.some(call => call.path === '/workspace/metrics'),
  'initial workbench APIs came from the offline fixture routing',
  `${state.apiRequests.length} calls so far`);
  check(state.apiRequests.length > 0 &&
    state.apiRequests.every(call => call.authorization === `Bearer ${setup.token}`),
  'every initial API request carried the synthetic sessionStorage token in Authorization');
  check(state.authFailures.length === 0,
    'no fixture API request arrived without the exact synthetic Authorization header');

  // Deep-link/navigation check: navigate the already-mounted iframe straight
  // to the embed URL. The host is not reloaded; the token remains host-owned.
  const beforeDeepLink = state.apiRequests.length;
  await frame.goto(`${setup.origin}/huoke/embed`, { waitUntil: 'domcontentloaded', timeout: 90000 });
  await waitVisible(frameLocator.getByRole('heading', { name: '今日待办', exact: true }),
    'direct iframe deep-link navigation to /huoke/embed rendered the workbench', 90000);
  await waitVisible(frameLocator.getByText('所有者审核', { exact: true }),
    'deep-linked iframe reloaded the reviewer overview');
  const deepLinkCalls = state.apiRequests.slice(beforeDeepLink);
  check(page.url() === hostUrl,
    'host document stayed loaded while only the iframe navigated to the deep link');
  const deepLinkUrl = new URL(frame.url());
  check(deepLinkUrl.pathname === '/huoke/embed' && !deepLinkUrl.searchParams.has('auth'),
    'the iframe stayed on /huoke/embed without a local-auth query after deep linking');
  check(deepLinkCalls.length > 0 &&
    deepLinkCalls.every(call => call.authorization === `Bearer ${setup.token}`),
  'APIs after direct iframe navigation still used the host-owned synthetic token',
  `${deepLinkCalls.length} calls`);
  check(deepLinkCalls.some(call => call.path === '/overview'),
    'direct iframe navigation re-fetched the fixture overview');

  const nav = frame.getByRole('navigation', { name: '获客工作台' });
  await nav.getByRole('button', { name: '群聊获客', exact: true }).click();
  await waitVisible(frame.getByRole('heading', { name: '群聊获客运行开关', exact: true }),
    'group inbox opened for the reviewer inside the iframe');

  // Pause/resume the collector read switch through the authenticated fixture.
  await frame.getByRole('button', { name: '采集读取：已启用', exact: true }).click();
  await waitVisible(frame.getByRole('button', { name: '采集读取：已暂停', exact: true }),
    '采集读取 switch showed paused after the authenticated POST');
  await frame.getByRole('button', { name: '采集读取：已暂停', exact: true }).click();
  await waitVisible(frame.getByRole('button', { name: '采集读取：已启用', exact: true }),
    '采集读取 switch resumed after the authenticated POST');
  check(isDeepStrictEqual(state.switchPosts, [{ read: false }, { read: true }]),
    'pause/resume posted the expected switch bodies through the fixture',
    JSON.stringify(state.switchPosts));

  // Open the group chooser, let the fixture advance the server version, then
  // save with the stale version to produce a deterministic 409 conflict.
  await frame.getByRole('button', { name: /^选择群聊/ }).first().click();
  await waitVisible(frame.getByRole('heading', { name: 'QQ · 选择采集群', exact: true }),
    'QQ group selection dialog opened');
  const choices = frame.locator('.group-choice input[type="checkbox"]');
  check((await choices.count()) === 2, 'the QQ fixture offered both groups', `${await choices.count()} checkboxes`);
  check(await choices.nth(0).isChecked(), 'the first selected QQ group started checked');
  await choices.nth(0).uncheck();
  await waitVisible(frame.getByRole('button', { name: '保存 1 个群', exact: true }),
    'unchecking one group updated the save action to 1 group');

  state.conflictNextSave = true;
  await frame.getByRole('button', { name: '保存 1 个群', exact: true }).click();
  await waitVisible(frame.getByRole('alert').filter({ hasText: CONFLICT_DETAIL }),
    'a stale group selection surfaced the 409 conflict detail',
    'the fixture returned the conflict once');
  check(await frame.getByRole('heading', { name: 'QQ · 选择采集群', exact: true }).isVisible(),
    'the group chooser stayed open after the conflict');
  check(!(await choices.nth(0).isChecked()),
    'the unsaved group checkbox choice survived the conflict');
  check(isDeepStrictEqual(state.groupPosts[0], { platform: 'qq', groups: ['89'], version: 3 }),
    'the conflicting save posted the old version 3 with the edited selection',
    JSON.stringify(state.groupPosts[0]));
  check(state.groups.sources.qq.version === 4 &&
    isDeepStrictEqual(state.groups.sources.qq.selected, ['88', '89']),
  'the simulated concurrent writer advanced the fixture version without saving this draft');

  await frame.getByRole('button', { name: '取消', exact: true }).click();
  await frame.getByRole('heading', { name: 'QQ · 选择采集群', exact: true })
    .waitFor({ state: 'detached' });

  // Reinstate the component, fetch version 4, and save again successfully.
  await nav.getByRole('button', { name: '今日待办', exact: true }).click();
  await waitVisible(frame.getByRole('heading', { name: '今日待办', exact: true }),
    'navigated away from the group inbox to refetch current state');
  await nav.getByRole('button', { name: '群聊获客', exact: true }).click();
  await waitVisible(frame.getByRole('heading', { name: '群聊获客运行开关', exact: true }),
    'group inbox reopened with the updated fixture version');
  await frame.getByRole('button', { name: /^选择群聊/ }).first().click();
  await waitVisible(frame.getByRole('heading', { name: 'QQ · 选择采集群', exact: true }),
    'QQ group selection dialog reopened for retry');
  const retryChoices = frame.locator('.group-choice input[type="checkbox"]');
  check(await retryChoices.nth(0).isChecked(), 'the retried dialog reflects the still-current selection');
  await retryChoices.nth(0).uncheck();
  await waitVisible(frame.getByRole('button', { name: '保存 1 个群', exact: true }),
    'the retried dialog offers the 1-group save');
  await frame.getByRole('button', { name: '保存 1 个群', exact: true }).click();
  await frame.getByRole('heading', { name: 'QQ · 选择采集群', exact: true })
    .waitFor({ state: 'detached' });
  await waitVisible(frame.getByRole('button', { name: /^选择群聊.*已选 1/ }).first(),
    'the group inbox shows the saved one-group selection');
  check(state.groupPosts.length === 2 &&
    isDeepStrictEqual(state.groupPosts[1], { platform: 'qq', groups: ['89'], version: 4 }),
  'the retry posted the refreshed version 4 and succeeded',
  JSON.stringify(state.groupPosts[1]));
  check(isDeepStrictEqual(state.groups.sources.qq.selected, ['89']) &&
    state.groups.sources.qq.version === 5,
  'the fixture accepted the retried selection and advanced to version 5');

  // Width checks are made in both the host and the iframe document.
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    await sleep(250);
    const hostMetrics = await page.evaluate(() => {
      const iframe = document.querySelector('iframe[title="获客工作台"]');
      const root = document.documentElement;
      return {
        innerWidth: window.innerWidth,
        clientWidth: root.clientWidth,
        scrollWidth: root.scrollWidth,
        iframeWidth: iframe.getBoundingClientRect().width,
      };
    });
    const frameMetrics = await frame.evaluate(() => {
      const root = document.documentElement;
      return {
        innerWidth: window.innerWidth,
        clientWidth: root.clientWidth,
        scrollWidth: root.scrollWidth,
        bodyScrollWidth: document.body.scrollWidth,
      };
    });
    check(Math.abs(hostMetrics.iframeWidth - width) < 1,
      `the iframe fills the host at ${width}px`, `iframe=${hostMetrics.iframeWidth}px`);
    check(Math.max(frameMetrics.scrollWidth, frameMetrics.bodyScrollWidth) <= frameMetrics.clientWidth,
      `the workbench has no horizontal overflow at ${width}px`,
      `scrollWidth=${Math.max(frameMetrics.scrollWidth, frameMetrics.bodyScrollWidth)}, clientWidth=${frameMetrics.clientWidth}`);
    check(hostMetrics.scrollWidth <= hostMetrics.clientWidth,
      `the host page has no horizontal overflow at ${width}px`,
      `scrollWidth=${hostMetrics.scrollWidth}, clientWidth=${hostMetrics.clientWidth}`);
  }

  check(state.apiRequests.every(call => call.authorization === `Bearer ${setup.token}`),
    'all fixture API traffic used the exact synthetic token from the host sessionStorage',
    `${state.apiRequests.length} request(s)`);
  check(state.authFailures.length === 0,
    'no unauthorized API fixture request was observed');
  check(state.localAuth.length === 0,
    'no local /auth endpoint was called in tower-token mode');
  check(state.unexpectedApi.length === 0,
    'all API fixture calls were expected',
    state.unexpectedApi.map(call => `${call.method} ${call.path}`).join(', ') || 'none');
  check(state.external.length === 0,
    'no external page request was attempted; only the local Vite server was contacted',
    state.external.join(', ') || 'none');
  check(pageErrors.length === 0, 'no uncaught page errors were reported',
    pageErrors.join(' | ') || 'none');

  const groupCall = state.apiRequests.find(call => call.method === 'POST' && call.path === '/groups' && call.status === 200);
  check(Boolean(groupCall) && groupCall.authorization === `Bearer ${setup.token}`,
    'the successful group-selection POST carried the synthetic Authorization header');
  const switchCall = state.apiRequests.find(call => call.method === 'POST' && call.path === '/groups/switches');
  check(Boolean(switchCall) && switchCall.authorization === `Bearer ${setup.token}`,
    'the pause/resume POST carried the synthetic Authorization header');
  check(state.groupPosts.length === 2 && state.switchPosts.length === 2,
    'the fixture recorded exactly two group saves and two switch actions',
    `groupPosts=${state.groupPosts.length}, switchPosts=${state.switchPosts.length}`);
}

async function main() {
  reporter = {};
  if (!fs.existsSync(CHROME)) {
    throw new Error(`Chrome executable not found: ${CHROME}`);
  }
  const hostHtml = fs.readFileSync(HOST_PAGE, 'utf8');
  const token = `synthetic-${crypto.randomBytes(18).toString('hex')}`;
  const playwright = loadPlaywright();
  const port = await choosePort();
  server = await startVite(port);
  const setup = { origin: server.origin, token, hostHtml };
  reporter.setup = setup;
  console.log(`Vite: ${server.origin} (HUOKE_UI_BASE=/huoke/, port ${port === PREFERRED_PORT ? '5173 chosen' : 'ephemeral chosen because 5173 was busy'})`);

  const browser = await playwright.chromium.launch({
    executablePath: CHROME,
    headless: true,
    args: ['--no-first-run', '--no-default-browser-check', '--disable-background-networking'],
  });
  reporter.browser = browser;
  console.log(`Browser: ${await browser.version()} at ${CHROME}`);
  const hostUrl = `${server.origin}${HOST_PATH}?token=${encodeURIComponent(token)}`;
  await runChecks(browser, setup, hostUrl);
}

process.on('unhandledRejection', error => {
  console.error(error && error.stack ? error.stack : error);
  process.exitCode = 1;
});

(async () => {
  try {
    await main();
  } catch (error) {
    failed = true;
    console.error(`\nFAIL  ${error instanceof CheckFailure ? error.message : (error && error.stack ? error.stack : error)}`);
    if (reporter && reporter.state) {
      console.error(`Fixture API calls so far: ${reporter.state.apiRequests.length}; auth failures: ${reporter.state.authFailures.length}`);
    }
  } finally {
    if (reporter && reporter.context) {
      await reporter.context.close().catch(() => {});
    }
    if (reporter && reporter.browser) {
      await reporter.browser.close().catch(() => {});
    }
    if (server) {
      try {
        await stopVite(server);
        console.log(`Cleanup: Vite stopped and port ${server.port} released`);
      } catch (error) {
        failed = true;
        console.error(`FAIL  Cleanup: ${shortError(error)}`);
      }
    }
  }
  console.log(`RESULT: ${passed} passed, ${failed ? 1 : 0} failed`);
  process.exitCode = failed ? 1 : 0;
})();

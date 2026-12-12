import { loadFinance, financeView, bindFinanceEvents, clearFinance } from './finance.js?v=liandong-reconciliation';
import { loadIntegrationStandard, integrationStandardView, bindIntegrationStandardEvents } from './integration-standard.js';
import { loadAlerts, alertsView, bindAlertEvents, hasAlertDraft } from './alerts.js';

const brandName = '青鸟塔台';
const workspaces = [
  { key: 'accounts', label: '号池与渠道', icon: 'users', summary: '查看账号和渠道的运行状态' },
  { key: 'alerts', label: '质量监控', icon: 'pulse', summary: '查看降智检测趋势和告警' },
  { key: 'finance', label: '资金与额度', icon: 'wallet', summary: '核对订单、兑换和额度异常' },
];
const navigation = [
  { key: 'overview', label: '运营概览', icon: 'grid' },
  ...workspaces,
  { key: 'checks', label: '检测策略', icon: 'sliders' },
  { key: 'history', label: '检测记录', icon: 'clock' },
  { key: 'huoke', label: '获客工作台', icon: 'users' },
  { key: 'settings', label: '系统设置', icon: 'sliders' },
  { key: 'integration', label: '接入标准', icon: 'book' },
];

const state = {
  loggedIn: false, currentView: 'overview', projectFilter: 'all', search: '',
  scheduleValue: 5, scheduleUnit: 'minutes', restorePasses: 1, disableFailures: 2,
  checks: [], accounts: [], accountCatalog: [], accountTotal: 0, accountSummary: {}, plan: {}, policyRevision: '', audit: {items:[],page:1,total:0}, archives: {files:[]}, running: false, history: [], projects: [], mode: 'LIVE',
  nextRunAt: null,
  historyFilters: {}, historyApplied: {}, historyPage: { items: [], total: 0, page: 1, pageSize: 20, totalPages: 0 },
  historyLoading: false, historyError: '',
  modelSelections: {}, accountStatus: 'all', accountSort: 'status', accountPage: 1, accountPageSize: 20,
  settingsDraft: null, savedChecks: [], lastUpdated: null, connectionError: '',
};
const projectCodes = () => [...new Set([...state.projects.map(p => p.code), ...state.accounts.map(a => a.project)])];
let token = sessionStorage.getItem('poolguard-token') || '';
let renderedView = '';
const viewPositions = new Map();
let navigationRequest = 0;
let pollTimer;
let busy = false;
let historyRequest = 0;
let accountRequest = 0, accountSearchTimer;
async function api(path, method = 'GET', data) {
  let response;
  try { response = await fetch(`/api${path}`, {
    method, headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}) },
    ...(data === undefined ? {} : { body: JSON.stringify(data) }),
  }); } catch { throw new Error('无法连接服务，请检查网络后重试'); }
  if (response.status === 401) {
    if (path === '/auth/login') throw new Error('账号或密码错误，请重新输入');
    token = ''; sessionStorage.removeItem('poolguard-token'); state.loggedIn = false; clearFinance(); clearTimeout(pollTimer);
    document.querySelectorAll('dialog').forEach(dialog => dialog.close()); render();
    throw new Error('登录已过期，请重新登录');
  }
  const text = await response.text();
  let body;
  try { body = text ? JSON.parse(text) : null; } catch { throw new Error('后端响应异常，请通过 Java 服务地址打开页面'); }
  if (!response.ok) {
    throw new Error(body?.message || `请求失败（${response.status}）`);
  }
  return body;
}
function notice(message, error = false) {
  document.querySelector('#notice')?.remove();
  const element = document.createElement('div');
  element.id = 'notice'; element.className = `notice ${error ? 'error' : ''}`;
  element.setAttribute('role', 'status'); element.textContent = message;
  (document.querySelector('dialog[open]') || document.body).append(element); setTimeout(() => element.remove(), error ? 10000 : 6000);
}
function updateBusy() {
  document.querySelectorAll('[data-busy-disabled]').forEach(button => { button.disabled = false; delete button.dataset.busyDisabled; });
  if (busy) document.querySelectorAll('#run-check, #sync-accounts, #save-settings, #save-checks, #discard-draft, #add-check, [data-delete-check], [data-check-field], [data-check-active], [data-check-observe], #preview-checks, #scheduler-enabled, #parallelism, #max-run-minutes, #max-checks, #retention-days, #schedule-value, #schedule-unit, #restore-passes, #disable-failures, [data-account-action], #dialog-sync-models, #model-form input, #model-form textarea, dialog button[type="submit"], #alert-rule-form input, #alert-rule-form select, #alert-rule-form textarea, #alert-rule-form button, button[form="alert-rule-form"], #login-form button[type="submit"]').forEach(button => {
    if (!button.disabled) { button.disabled = true; button.dataset.busyDisabled = 'true'; }
  });
  document.body.classList.toggle('is-working', busy);
  const activity = document.querySelector('#activity-status');
  if (activity) activity.textContent = busy ? '正在处理操作…' : state.connectionError ? '连接中断 · 自动重试中' : state.lastUpdated ? `已更新 ${new Date(state.lastUpdated).toLocaleTimeString('zh-CN', {hour12:false})}` : '正在连接';
}
async function perform(action) {
  if (busy) { notice('上一项操作正在处理，请稍候'); return; }
  busy = true; updateBusy();
  try { await action(); } catch (error) { notice(error.message, true); }
  finally { busy = false; updateBusy(); updateDraftStatus(); }
}
function checksDirty() { return JSON.stringify(state.checks) !== JSON.stringify(state.savedChecks); }
function hasDrafts() { return checksDirty() || !!state.settingsDraft || hasAlertDraft(); }
function updateDraftStatus() {
  const label = document.querySelector('[data-draft-status]');
  const discard = document.querySelector('#discard-draft');
  if (discard) discard.disabled = busy || !(state.currentView === 'checks' ? checksDirty() : state.settingsDraft);
  if (label) label.textContent = (state.currentView === 'checks' ? checksDirty() : !!state.settingsDraft) ? '有未保存修改 · 切换页面保留草稿' : '所有修改已保存';
}
async function navigate(view, replace = false) {
  if (!navigation.some(item => item.key === view)) view = 'overview';
  if (view !== state.currentView) document.querySelectorAll('dialog[open]').forEach(dialog => dialog.close());
  const request = ++navigationRequest;
  state.currentView = view;
  if (location.hash !== `#${view}`) window.history[replace ? 'replaceState' : 'pushState'](null, '', `#${view}`);
  if (view === 'history') state.historyLoading = true;
  render();
  try {
    if (view === 'history') await loadHistory();
    if (view === 'alerts') await loadAlerts(api);
    if (view === 'finance') await loadFinance(api);
    if (view === 'integration') await loadIntegrationStandard(api);
    if (request === navigationRequest && state.loggedIn) render();
  } catch (error) { if (request === navigationRequest) notice(error.message, true); }
}
function time(value) { return value ? new Date(value).toLocaleString('zh-CN', { hour12: false }) : '尚未检测'; }
function duration(ms) {
  if (ms == null || !Number.isFinite(ms)) return '未记录';
  if (ms < 1000) return `${ms} 毫秒`;
  if (ms < 60000) return `${(ms / 1000).toFixed(2)} 秒`;
  return `${Math.floor(ms / 60000)} 分 ${((ms % 60000) / 1000).toFixed(1)} 秒`;
}
async function loadHistory(page = state.historyPage.page) {
  const request = ++historyRequest;
  state.historyLoading = true; state.historyError = '';
  try {
    const params = new URLSearchParams({ page: String(page), pageSize: String(state.historyPage.pageSize) });
    for (const [key, value] of Object.entries(state.historyApplied)) {
      if (value) params.set(key, ['from', 'to'].includes(key) ? new Date(value).toISOString() : value.trim());
    }
    const result = await api(`/detection-runs/search?${params}`);
    if (request !== historyRequest) return;
    state.historyPage = result;
    [state.audit,state.archives] = await Promise.all([api('/operations/audit?page='+state.audit.page),api('/operations/archives')]);

  } catch (error) {
    if (request === historyRequest) state.historyError = error.message;
  } finally {
    if (request === historyRequest) state.historyLoading = false;
  }
}
async function loadData(full = true) {
  const request = ++accountRequest;
  const accountParams = new URLSearchParams({page:state.accountPage,pageSize:state.accountPageSize,project:state.projectFilter,search:state.search,status:state.accountStatus,sort:state.accountSort});
  const [accounts, history, catalog, plan] = await Promise.all([api('/accounts/page?'+accountParams),api('/detection-runs'),api('/accounts/catalog'),api('/accounts/plan')]);
  if(request !== accountRequest) return;
  state.accountTotal=accounts.total; state.accountSummary=accounts.summary;state.accountCatalog=catalog;state.plan=plan;
  state.accounts = accounts.items.map(a => ({ ...a, status: a.status.toLowerCase(), lastCheckAt: a.lastCheck, lastCheck: time(a.lastCheck),
    enabled: a.enabled ?? (!a.disabledByGuard && a.status !== 'DISABLED'), detectionModels: a.detectionModels || (a.projectCode === 'new-api' ? [] : [a.model]),
    upstreamModels: a.upstreamModels || [],
    latency: a.latencyMs == null ? '—' : `${a.latencyMs} ms` }));
  state.history = history; state.running = history.some(r => r.status === 'RUNNING');
  state.lastUpdated = Date.now(); state.connectionError = '';
  if (full) {
    const [settings, checks, system] = await Promise.all([api('/settings'), api('/check-policies/catalog'), api('/system')]);
    Object.assign(state, settings, system); state.checks = checks.items; state.savedChecks = structuredClone(checks.items); state.policyRevision = checks.revision;
  }
}
function schedulePoll() {
  clearTimeout(pollTimer);
  pollTimer = setTimeout(async () => {
    if (!state.loggedIn) return;
    if (busy || document.hidden) { schedulePoll(); return; }
    try {
      const wasRunning = state.running;
      await loadData(false);
      if (state.currentView === 'history') await loadHistory();
      if (!busy && !document.querySelector('dialog[open]') && !document.activeElement?.matches('input, textarea, select') && ['overview', 'accounts', 'history'].includes(state.currentView)) render();
      else refreshLiveStatus();
      if (wasRunning && !state.running) notice('检测已结束，可打开检测详情查看结果');
      const resultsDialog = document.querySelector('#results-dialog');
      if (resultsDialog && !resultsDialog.querySelector('[data-results-retry]') && (wasRunning || state.running)) await refreshResults(resultsDialog);
    } catch (error) { state.connectionError = error.message; refreshLiveStatus(); }
    if (state.loggedIn) schedulePoll();
  }, state.running ? 1500 : 15000);
}

const icons = {
  book: '<svg viewBox="0 0 24 24"><path d="M4 4h6a3 3 0 0 1 3 3v14a4 4 0 0 0-3-2H4V4ZM13 7a3 3 0 0 1 3-3h5v15h-5a4 4 0 0 0-3 2"/></svg>',
  grid: '<svg viewBox="0 0 24 24"><rect x="3" y="3" width="7" height="7" rx="1.4"/><rect x="14" y="3" width="7" height="7" rx="1.4"/><rect x="3" y="14" width="7" height="7" rx="1.4"/><rect x="14" y="14" width="7" height="7" rx="1.4"/></svg>',
  users: '<svg viewBox="0 0 24 24"><path d="M16 20v-1.8a3.8 3.8 0 0 0-3.8-3.8H6.8A3.8 3.8 0 0 0 3 18.2V20"/><circle cx="9.5" cy="7.3" r="3.3"/><path d="M21 20v-1.7a3.7 3.7 0 0 0-2.7-3.6M16.5 4.1a3.3 3.3 0 0 1 0 6.4"/></svg>',
  wallet: '<svg viewBox="0 0 24 24"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="M21 10h-5a2 2 0 0 0 0 4h5M16 12h.01"/></svg>',
  pulse: '<svg viewBox="0 0 24 24"><path d="M3 12h4l2.2-7 4.2 14 2.3-7H21"/></svg>',
  sliders: '<svg viewBox="0 0 24 24"><path d="M4 6h16M4 12h16M4 18h16"/><circle cx="9" cy="6" r="2"/><circle cx="15" cy="12" r="2"/><circle cx="11" cy="18" r="2"/></svg>',
  search: '<svg viewBox="0 0 24 24"><circle cx="11" cy="11" r="6.5"/><path d="m16 16 4.5 4.5"/></svg>',
  arrow: '<svg viewBox="0 0 24 24"><path d="M5 12h14M13 6l6 6-6 6"/></svg>',
  check: '<svg viewBox="0 0 24 24"><path d="m5 12 4 4L19 6"/></svg>',
  play: '<svg viewBox="0 0 24 24"><path d="m8 5 11 7-11 7V5Z"/></svg>',
  pause: '<svg viewBox="0 0 24 24"><path d="M7 5v14M17 5v14"/></svg>',
  logout: '<svg viewBox="0 0 24 24"><path d="M10 5H5v14h5M14 8l4 4-4 4M18 12H9"/></svg>',
  bell: '<svg viewBox="0 0 24 24"><path d="M18 9a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"/></svg>',
  clock: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="8.5"/><path d="M12 7v5l3.2 2"/></svg>',
};

function icon(name) { return `<span class="icon">${icons[name] || ''}</span>`; }
function escapeHtml(value) { return String(value).replace(/[&<>'"]/g, (char) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', "'": '&#039;', '"': '&quot;' }[char])); }
function statusMeta(status) {
  return ({
    watching: ['异常观察', 'amber'], error: ['检测异常', 'red'], stale: ['结果已过期', 'amber'], untested: ['待检测', 'gray'], healthy: ['正常', 'green'], degraded: ['降智风险', 'amber'], recovering: ['恢复观察', 'blue'], disabled: ['已禁用', 'red'],
  })[status] || ['未知', 'gray'];
}
function filteredAccounts() { return state.accounts; }
function count(status) { return state.accountSummary[status] ?? state.accounts.filter(a => a.status === status).length; }
function intervalText() { return `每 ${state.scheduleValue} ${{ minutes: '分钟', hours: '小时', days: '天' }[state.scheduleUnit]}`; }
function detectionPlanView() {
  const p=state.plan;
  return `<details class="panel detection-plan" data-preserve="detection-plan"><summary>检测方案 <span>${state.schedulerEnabled?'自动巡检已启用':'自动巡检已暂停'}</span></summary><div><p>完成一轮后等待 ${state.scheduleValue} ${{minutes:'分钟',hours:'小时',days:'天'}[state.scheduleUnit]} · ${p.accounts||0} 个监测账号 · ${p.models||0} 个模型组合 · 每轮预计 <strong>${p.calls||0} 次答题</strong></p><p>最多 ${state.parallelism||2} 个账号并行，每个账号最多 4 次答题并发；每批最多 ${state.maxChecks||20000} 次调用、${state.maxRunMinutes||120} 分钟。可在检测记录中停止任务。</p><p>仅诊断与试运行题不改变启停和连续计数；正式管控使用全部配置模型，接口异常暂停失败计数。题库通过率仅代表当前题集表现。</p><small>按已保存的题目适用范围估算，实际计划以批次同步后为准。</small></div></details>`;
}
function nextRunTime() { return !state.schedulerEnabled ? '自动巡检已暂停' : state.running ? '当前批次完成后重新计算' : state.nextRunAt ? time(state.nextRunAt) : '等待下一次调度'; }
function nextRunRelative() { return state.schedulerEnabled ? '完成后等待设定间隔，不连续补跑' : '可手动检测，或在系统设置开启'; }
function runLabel(run) { return run.status==='RUNNING' && run.stopRequested ? '正在停止' : ({RUNNING:'检测中',SUCCEEDED:'已完成',FAILED:'执行异常',CANCELLED:'已停止',INTERRUPTED:'执行中断',SKIPPED:'无可执行项'})[run.status] || run.status; }
function stopButton(run) { return run?.status==='RUNNING' ? `<button class="secondary-button danger" data-stop-run="${run.id}" ${run.stopRequested?'disabled':''}>${run.stopRequested?'正在停止…':'停止检测'}</button>` : ''; }
function bindStopButtons(root=document) { root.querySelectorAll('[data-stop-run]').forEach(button => button.onclick=() => confirmAction('停止本次检测','保留已完成结果，停止后续题目与账号。已经完成的启停不会撤销；已发出的上游请求可能仍在处理。',() => perform(async () => {
  const stopped=await api('/detection-runs/'+button.dataset.stopRun+'/stop','POST');await loadData(false);if(state.currentView==='history') await loadHistory();render();
  const dialog=document.querySelector('#results-dialog');if(dialog) await refreshResults(dialog);notice(stopped.status==='RUNNING'?'已请求停止，可在检测记录查看最终状态':stopped.status==='CANCELLED'?'检测已停止，已完成结果保留':'任务已结束，保留原最终状态');schedulePoll();
}))); }
async function refreshAccountPage() { try {await loadData(false);render();} catch(error) {notice(error.message,true);} }

function render() {
  if (state.loggedIn && state.currentView === 'huoke' && renderedView === 'huoke'
      && document.querySelector('iframe[title="获客工作台"]')) {
    refreshLiveStatus();
    return;
  }
  const focused = document.activeElement;
  const focusKey = focused && document.querySelector('#app')?.contains(focused) ? focused.id ? `#${CSS.escape(focused.id)}` : ['view','accountDetail','editModels','runId'].find(key => focused.dataset[key]) : null;
  const focusSelector = focusKey?.startsWith('#') ? focusKey : focusKey ? `[data-${focusKey.replace(/[A-Z]/g, c => '-'+c.toLowerCase())}="${CSS.escape(focused.dataset[focusKey])}"]` : null;
  const sameView = renderedView === state.currentView;
  const previous = document.querySelector('.view-scroll');
  if (previous && renderedView) viewPositions.set(renderedView, {
    top: previous.scrollTop,
    tables: [...previous.querySelectorAll('.table-wrap')].map(el => [el.scrollLeft, el.scrollTop]),
    details: [...previous.querySelectorAll('details[data-preserve][open]')].map(el => el.dataset.preserve),
  });
  document.querySelector('#app').innerHTML = state.loggedIn ? dashboardTemplate() : loginTemplate();
  renderedView = state.loggedIn ? state.currentView : '';
  const saved = viewPositions.get(renderedView);
  const current = document.querySelector('.view-scroll');
  if (saved && current) {
    current.querySelectorAll('details[data-preserve]').forEach(el => { el.open = saved.details.includes(el.dataset.preserve); });
    current.scrollTop = saved.top;
    current.querySelectorAll('.table-wrap').forEach((el,i) => { if(saved.tables[i]) [el.scrollLeft,el.scrollTop] = saved.tables[i]; });
  }
  bindEvents(); updateBusy(); updateDraftStatus();
  if (sameView && focusSelector && !document.querySelector('dialog[open]')) document.querySelector(focusSelector)?.focus({preventScroll:true});
}
function liveStatusView() {
  const run = state.history.find(r => r.status === 'RUNNING') || state.history[0];
  return `<span class="environment-tag ${state.mode === 'DEMO' ? 'demo' : ''}">${state.mode === 'DEMO' ? '演示环境' : '实时接入'}</span><span id="activity-status" role="status"></span>${run ? `<button class="run-indicator ${state.running ? 'running' : ''}" data-run-id="${run.id}">${icon(state.running ? 'pulse' : 'check')}<span>${state.running ? `${run.stopRequested ? '正在停止' : '检测中'} · ${run.completedChecks ?? 0} / ${run.plannedChecks ?? '—'} 题` : '最近检测详情'}</span>${icon('arrow')}</button>` : ''}`;
}
function refreshLiveStatus() {
  const el = document.querySelector('#live-status');
  if (el) { el.innerHTML = liveStatusView(); el.querySelector('[data-run-id]')?.addEventListener('click', e => openResults(e.currentTarget.dataset.runId)); }
  updateBusy();
  document.querySelectorAll('#run-check').forEach(button => { button.disabled = busy || state.running; });
}
function brandMark() {
  return `<div class="brand-mark"><span class="brand-symbol" aria-hidden="true"></span><span>${brandName}</span></div>`;
}

function loginTemplate() {
  return `<main class="login-shell">
    <section class="login-visual" aria-label="青鸟 API 运营控制台">
      ${brandMark()}
      <div class="visual-copy">
        <h2>青鸟 API<br>运营控制台</h2>
        <ul class="login-workspaces">${workspaces.map(({ icon: name, label, summary }) => `
          <li>${icon(name)}<div><strong>${label}</strong><span>${summary}</span></div></li>`).join('')}</ul>
      </div>
    </section>
    <section class="login-panel"><div class="login-form-wrap">
      <div class="mobile-brand">${brandMark()}</div>
      <h1>管理员登录</h1><p class="form-subtitle">进入青鸟 API 运营控制台</p>
      <form id="login-form" action="/api/auth/login" method="post" autocomplete="on">
        <label>管理员账号<input id="login-user" name="username" type="text" required autocomplete="username" autocapitalize="none" spellcheck="false" placeholder="输入管理员账号"></label>
        <label>登录密码<div class="password-wrap"><input id="login-password" name="password" type="password" required autocomplete="current-password" placeholder="输入密码"><button type="button" class="eye-button" aria-label="显示密码">◉</button></div></label>
        <button class="primary-button login-button" type="submit">登录 ${icon('arrow')}</button>
      </form>
    </div></section>
  </main>`;
}

function acquisitionView() {
  return `<iframe title="获客工作台" src="/huoke/embed" style="display:block;width:100%;height:max(540px,calc(100dvh - 108px));border:0"></iframe>`;
}

function dashboardTemplate() {
  const active = state.currentView;
  const title = navigation.find(item => item.key === active).label;
  const views = {
    overview: overviewView, accounts: accountsView, checks: checksView, history: historyView,
    alerts: () => alertsView(state.accountCatalog, state.projects), finance: financeView,
    integration: integrationStandardView, settings: settingsView, huoke: acquisitionView,
  };
  return `<a class="skip-link" href="#main-view">跳到主要内容</a>
  <main class="app-shell">
    <aside class="sidebar">${brandMark()}
      <nav aria-label="主导航">${navigation.map(({ key, label, icon: name }) => `
        <button class="nav-item ${active === key ? 'active' : ''}" data-view="${key}" title="${label}" aria-label="${label}" ${active === key ? 'aria-current="page"' : ''}>
          ${icon(name)}<span>${label}</span>${key === 'accounts' ? `<b class="nav-count">${state.accountSummary.total || 0}</b>` : ''}
        </button>`).join('')}
      </nav>
      <div class="sidebar-bottom"><button id="logout" class="nav-item logout">${icon('logout')}<span>退出登录</span></button></div>
    </aside>
    <section class="main-content">
      <header class="topbar">
        <div><p class="breadcrumb">${brandName}</p><h1>${title}</h1></div>
        <div class="top-actions" id="live-status">${liveStatusView()}</div>
      </header>
      <div class="view-scroll" id="main-view" tabindex="-1">
        ${state.mode === 'DEMO' ? '<div class="mode-banner">演示模式：账号、回答和禁用动作均为模拟；数据在服务重启后重置。</div>' : ''}
        ${views[active]()}
      </div>
    </section>
  </main>`;
}

function overviewView() {
  const latest = state.history[0];
  const metrics = [['账号总数',state.accountSummary.total||0],['检测通过',state.accountSummary.healthy||0],['自动隔离 / 观察',(state.accountSummary.degraded||0)+(state.accountSummary.recovering||0)],['已禁用（含自动）',state.accountSummary.disabled||0]];
  return `<div class="view-body"><section class="hero-row"><div><p class="section-kicker">${new Date().toLocaleDateString('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'long' })}</p><h2>号池与渠道状态</h2><p class="muted">${latest ? `最近批次：${({RUNNING:'检测中',SUCCEEDED:'已完成',FAILED:'执行异常'})[latest.status] || escapeHtml(latest.status)} · ${time(latest.startedAt)}` : '同步账号与渠道后，运行第一轮检测。'}</p></div><button id="run-check" class="primary-button" ${state.running ? 'disabled' : ''}>${icon('play')}${state.running ? '检测中…' : '立即检测'}</button></section>
  <section class="overview-workspaces" aria-label="运营模块">${workspaces.map(({ key, label, icon: name, summary }) => `
    <button type="button" class="workspace-card" data-view="${key}">
      <span class="workspace-icon" aria-hidden="true">${icon(name)}</span>
      <span class="workspace-copy"><strong>${label}</strong><small>${summary}</small></span>
      <span class="workspace-arrow" aria-hidden="true">${icon('arrow')}</span>
    </button>`).join('')}</section>
  <section class="metric-grid">${metrics.map(([label, value]) => `<div class="metric-card"><div class="metric-label">${label}</div><strong>${value}</strong></div>`).join('')}</section>
  <div class="content-grid"><section class="panel"><div class="panel-heading"><div><h3>项目账号</h3><p>当前同步目录中的状态</p></div><button id="sync-accounts" class="secondary-button">同步账号与渠道</button></div>${projectCodes().map(project => { const all = state.accounts.filter(a => a.project === project); return `<div class="connection-row"><div><strong>${escapeHtml(project)}</strong><small>共 ${all.length} 个 · ${all.filter(a => a.status === 'healthy').length} 个通过 · ${all.filter(a => a.failureReason).length} 个有待处理记录</small></div></div>`; }).join('')}</section>
  <section class="panel schedule-panel"><div class="panel-heading"><div><h3>检测调度</h3><p>${intervalText()}</p></div>${icon('clock')}</div><div class="next-run"><strong>${nextRunTime()}</strong><span>${nextRunRelative()}</span></div><button id="edit-interval" class="secondary-button">调整周期和禁用／恢复阈值</button></section></div>
  <section class="panel recent-panel"><div class="panel-heading"><div><h3>优先关注的账号与渠道</h3><p>答题结果与接口异常分别记录</p></div><button class="text-button" data-view="history">检测记录 ${icon('arrow')}</button></div>${recentRows()}</section></div>`;
}

function recentRows() { return `<div class="table-wrap"><table class="account-table"><thead><tr><th>账号 / 渠道</th><th>项目</th><th>模型</th><th>通过率</th><th>状态</th><th>检测时间</th><th>操作</th></tr></thead><tbody>${[...state.accounts].sort((a,b) => Number(!!b.failureReason || b.disabledByGuard) - Number(!!a.failureReason || a.disabledByGuard)).slice(0, 4).map(accountRow).join('') || '<tr><td colspan="7">暂无账号，请先同步</td></tr>'}</tbody></table></div>`; }

function accountsView() {
  const rows = filteredAccounts(), pages = Math.max(1, Math.ceil(state.accountTotal / state.accountPageSize));
  state.accountPage = Math.min(state.accountPage, pages);
  const from = (state.accountPage - 1) * state.accountPageSize;
  return `<div class="view-body accounts-view"><div class="page-intro"><div><h2>账号与渠道</h2><p class="muted">集中查看运行状态，优先处理异常对象。</p></div><div class="toolbar-actions"><button id="sync-accounts" class="secondary-button" ${state.running ? 'disabled title="当前检测结束后可同步"' : ''}>${icon('users')}同步账号</button><button id="run-check" class="primary-button small" ${state.running ? 'disabled' : ''}>${icon('play')}${state.running ? '检测进行中' : '全量检测'}</button></div></div>
    <section class="panel account-panel"><div class="account-filters"><div class="filter-tabs" aria-label="按项目筛选"><button class="${state.projectFilter === 'all' ? 'selected' : ''}" data-project="all">全部项目 <b>${state.accountSummary.total||0}</b></button>${projectCodes().map(project => `<button class="${state.projectFilter === project ? 'selected' : ''}" data-project="${escapeHtml(project)}">${escapeHtml(project)} <b>${state.accountCatalog.filter(a => a.project === project).length}</b></button>`).join('')}</div>
    <div class="account-filter-row"><label class="search-box">${icon('search')}<input id="account-search" aria-label="搜索账号、渠道、模型或 ID" value="${escapeHtml(state.search)}" placeholder="搜索账号、渠道、模型或 ID" /></label><label>状态<select id="account-status">${[['all','全部状态'],['attention','需要关注'],['enabled','已启用'],['disabled','已禁用'],['paused','监测暂停'],['untested','待检测'],['healthy','检测正常'],['watching','异常观察'],['error','检测异常'],['stale','结果过期']].map(([key,label]) => `<option value="${key}" ${state.accountStatus === key ? 'selected' : ''}>${label}</option>`).join('')}</select></label><label>排序<select id="account-sort">${[['status','运行状态排序'],['attention','异常优先'],['recent','最近检测'],['name','名称排序']].map(([key,label]) => `<option value="${key}" ${state.accountSort === key ? 'selected' : ''}>${label}</option>`).join('')}</select></label><button id="reset-accounts" class="text-button">清空筛选</button><span class="table-summary">共 ${state.accountTotal} 个对象</span></div></div>
    <div class="table-wrap account-table-scroll"><table class="account-table"><thead><tr><th>账号 / 渠道</th><th>项目</th><th>检测模型</th><th>通过率</th><th>运行状态</th><th>最近检测</th><th>操作</th></tr></thead><tbody>${rows.length ? rows.map(accountRow).join('') : `<tr><td colspan="7" class="empty-state"><strong>${state.accountSummary.total ? '没有符合条件的账号' : '还没有账号与渠道'}</strong><p>${state.accountSummary.total ? '试试其他关键词，或清空筛选条件。' : '点击上方「同步账号」，拉取已连接项目的目录。'}</p></td></tr>`}</tbody></table></div>
    <div class="history-pagination"><span>${rows.length ? `${from + 1}–${Math.min(from + state.accountPageSize, state.accountTotal)} / ${state.accountTotal}` : '0 个对象'}</span><div><label>每页 <select id="account-page-size">${[10,20,50].map(n => `<option ${n === state.accountPageSize ? 'selected' : ''}>${n}</option>`).join('')}</select></label><button class="secondary-button" data-account-page="${state.accountPage - 1}" ${state.accountPage === 1 ? 'disabled' : ''}>上一页</button><span>${state.accountPage} / ${pages}</span><button class="secondary-button" data-account-page="${state.accountPage + 1}" ${state.accountPage >= pages ? 'disabled' : ''}>下一页</button></div></div></section>${detectionPlanView()}</div>`;
}

const accessTypes = [['','未设置'],['gpt','GPT'],['gemini','Gemini'],['claude','Claude'],['newapi','New API'],['sub2api','sub2api'],['deepseek','DeepSeek'],['qwen','Qwen'],['other','其他']];
function accessTypeLabel(value) { return accessTypes.find(([key]) => key === value)?.[1] || '未设置'; }
function accessTypeTag(account) {
  return account.project === 'new-api' && account.accessType
    ? `<span class="access-type-tag" title="接入类型">${escapeHtml(accessTypeLabel(account.accessType))}</span>` : '';
}
function accessTypeEditor(account) {
  if(account.project !== 'new-api') return '';
  return `<div class="access-type-editor"><label class="retest-model">接入类型<select data-access-type>${accessTypes.map(([key,label]) => `<option value="${key}" ${key === (account.accessType || '') ? 'selected' : ''}>${label}</option>`).join('')}</select></label><button class="secondary-button" data-save-access-type>保存标签</button></div>`;
}
function accountDisplayState(account) {
  const oldUpstreamPause = account.pauseReason === '上游已停用；重新启用后请按需恢复监测';
  let pauseReason = account.pauseReason;
  if (!account.monitoring && account.enabled) {
    if (account.pauseCause === 'LEGACY' || (oldUpstreamPause && !account.pauseCause)) {
      pauseReason = '渠道当前已启用。青鸟塔台保留了旧版本的监测暂停记录，尚未恢复检测。点击“只恢复监测”即可继续，不会改变渠道启停。';
    } else if (account.pauseCause === 'UPSTREAM_MANUAL' || oldUpstreamPause) {
      pauseReason = '渠道当前已启用。青鸟塔台此前因上游停用而暂停监测，目前仍未恢复。确认后可点击“只恢复监测”。';
    }
  } else if (!account.monitoring && account.pauseCause === 'LEGACY') {
    pauseReason = '渠道当前未启用；青鸟塔台同时保留了旧版本的监测暂停记录。请确认上游状态，再选择是否恢复监测。';
  }
  return {...account, pauseReason,
    failureReason: account.failureReason && account.failureReason === account.pauseReason ? pauseReason : account.failureReason};
}
function accountRow(account) {
  account = accountDisplayState(account);
  const [healthLabel, healthTone] = statusMeta(account.status);
  const label = account.enabled ? '已启用' : account.disabledByGuard ? '自动隔离' : account.upstreamStatus === 3 ? '上游自动停用' : '人工停用';
  const tone = account.enabled ? 'green' : 'red', id = escapeHtml(account.id);
  return `<tr><td><div class="account-cell"><span class="account-avatar ${tone}">${escapeHtml(account.email.slice(0,1))}</span><div><strong title="${escapeHtml(account.email)}">${escapeHtml(account.email)}</strong><small>${escapeHtml(account.externalId)}</small>${accessTypeTag(account)}</div></div></td><td data-label="项目"><span class="project-pill">${escapeHtml(account.project)}</span></td><td data-label="检测模型"><div class="account-models"><span class="mono" title="${escapeHtml(account.detectionModels.join(', '))}">${escapeHtml(account.detectionModels[0] || '未配置')}${account.detectionModels.length > 1 ? ` +${account.detectionModels.length - 1}` : ''}</span><button class="row-action" data-edit-models="${id}">配置模型</button></div></td><td data-label="通过率"><strong class="score-value ${healthTone}">${account.lastValidCheckAt ? `${account.score}%` : '—'}</strong><small class="cell-caption">${healthLabel}${account.lastOutcome==='ERROR'?' · 上次有效评分':''}</small></td><td data-label="运行状态"><span class="status ${tone}"><i></i>${label}</span><small class="cell-caption">${account.monitoring ? (account.observeOnly?'仅观察':'自动管控') : account.pauseCause === 'LEGACY' ? '监测暂停（历史遗留）' : '监测暂停'}</small>${account.failureReason ? `<button class="reason-preview" data-account-detail="${id}" title="${escapeHtml(account.failureReason)}">${escapeHtml(account.failureReason)}</button>` : ''}</td><td class="date-cell" data-label="最近检测">${account.lastCheck}</td><td class="row-operations"><button class="row-action" data-account-detail="${id}">管理 / 复检</button></td></tr>`;
}

function openAccount(account) {
  account = accountDisplayState(account);
  const dialog = document.createElement('dialog'); dialog.className = 'model-dialog account-dialog';
  dialog.setAttribute('aria-label', '账号管理');
  const id = escapeHtml(account.id), selected = state.modelSelections[account.id] || '';
  const actionButton=(action,label)=>`<button class="secondary-button ${action==='disable'?'danger':''}" data-account-action="${action}">${label}</button>`;
  dialog.innerHTML = `<div class="dialog-heading"><div><h3>账号管理</h3><p>${escapeHtml(account.email)} · ${escapeHtml(account.project)}</p></div><button class="icon-button" data-close aria-label="关闭账号管理">×</button></div><div class="dialog-content">${accessTypeEditor(account)}<dl class="account-facts"><dt>远端状态</dt><dd>${account.enabled?'已启用':account.disabledByGuard?'系统隔离':account.upstreamStatus===3?'上游自动停用':'已停用'}</dd><dt>监测模式</dt><dd>${account.monitoring?'持续监测':account.pauseCause==='LEGACY'?'已暂停（历史遗留）':'已暂停'} · ${account.observeOnly?'仅观察':account.monitoring?'参与自动管控':'恢复后参与自动管控'}</dd><dt>最近有效全量结果</dt><dd>${time(account.lastValidCheckAt)}${account.stale?' · 已过期 / 尚未验证':''}</dd><dt>连续失败 / 通过</dt><dd>${account.failStreak} / ${account.passStreak}</dd></dl>${account.pauseReason?`<p class="inline-warning">${escapeHtml(account.pauseReason)}</p>`:''}${account.failureReason && account.failureReason !== account.pauseReason?`<p class="inline-warning">${escapeHtml(account.failureReason)}</p>`:''}<label class="retest-model">检测范围<select data-retest-model="${id}">${retestModelOptions(account,selected)}</select></label><label class="remember"><input type="checkbox" data-apply-control>参与自动管控（仅全部配置模型，使用设定阈值）</label><p>默认仅诊断：保存答题记录，不改变远端启停和连续计数。暂停监测、停用账号也可以诊断。</p><button class="primary-button small" data-account-action="retest" ${state.running?'disabled':''}>${state.running?'已有检测执行中':'开始检测'}</button><hr><h4>人工管理</h4><label>操作原因（可选）<input data-action-reason maxlength="500" placeholder="记录到操作审计"></label><div class="dialog-actions">${actionButton(account.monitoring?'pause':'resume',account.monitoring?'只暂停监测':'只恢复监测')}${actionButton(account.observeOnly?'control':'observe',account.observeOnly?'开启自动管控':'切换仅观察')}${actionButton(account.enabled?'disable':'restore',account.enabled?'停用并暂停监测':'强制启用并监测')}</div><p>暂停或恢复监测不改变远端启停。强制启用会立即恢复流量，不等待质量验证。</p></div>`;
  dialog.querySelector('[data-close]').onclick=()=>dialog.close();
  dialog.querySelector('[data-save-access-type]')?.addEventListener('click', () => perform(async () => {
    await api(`/accounts/${account.id}/access-type`, 'PUT', {accessType:dialog.querySelector('[data-access-type]').value});
    dialog.close(); await loadData(false); render(); notice('接入类型标签已保存');
  }));
  const modelSelect=dialog.querySelector('[data-retest-model]'), control=dialog.querySelector('[data-apply-control]');
  modelSelect.onchange=()=>{state.modelSelections[account.id]=modelSelect.value;control.disabled=!!modelSelect.value && account.detectionModels.length>1 || !account.monitoring;if(control.disabled) control.checked=false;};modelSelect.onchange();
  dialog.querySelectorAll('[data-account-action]').forEach(button => button.onclick=()=>{
    const action=button.dataset.accountAction;
    const execute=()=>perform(async()=>{
      const result=await api(`/accounts/${account.id}/actions`,'POST',{action,model:modelSelect.value||null,applyControl:action==='retest'&&control.checked,reason:dialog.querySelector('[data-action-reason]').value});
      dialog.close();await loadData(false);render();schedulePoll();
      if(action==='retest'){notice('检测已开始');openResults(result.id);}else notice('操作已完成并记录');
    });
    if(action==='retest'&&!control.checked) execute();else confirmAction(button.textContent,action==='retest'?'本次全量结果参与账号启停，使用系统配置的连续阈值。':action==='restore'?'将立即启用远端账号并恢复监测。':action==='disable'?'将停用远端账号并暂停监测。':'仅更新监测或管控模式，远端启停保持不变。',execute);
  });
  dialog.addEventListener('close', () => dialog.remove()); document.body.append(dialog); dialog.showModal(); updateBusy();
}
function confirmAction(title, description, action) {
  const dialog = document.createElement('dialog'); dialog.className = 'model-dialog'; dialog.setAttribute('aria-label', title);
  dialog.innerHTML = `<h3>${escapeHtml(title)}</h3><p>${escapeHtml(description)}</p><div class="dialog-actions"><button class="secondary-button" data-cancel autofocus>取消</button><button class="primary-button small" data-confirm>确认${escapeHtml(title)}</button></div>`;
  dialog.querySelector('[data-cancel]').onclick = () => dialog.close();
  dialog.querySelector('[data-confirm]').onclick = () => { dialog.close(); action(); };
  dialog.addEventListener('close', () => dialog.remove()); document.body.append(dialog); dialog.showModal();
}

function retestModels(account) { return [...new Set([...account.detectionModels, ...account.upstreamModels])]; }
function retestModelOptions(account, selected) {
  const options = models => models.map(m => `<option value="${escapeHtml(m)}" ${selected === m ? 'selected' : ''}>${escapeHtml(m)}</option>`).join('');
  const upstream = account.upstreamModels.filter(m => !account.detectionModels.includes(m));
  return `<option value="">全部定时检测模型</option><optgroup label="已配置定时检测">${options(account.detectionModels)}</optgroup>${upstream.length ? `<optgroup label="上游模型（仅本次复检）">${options(upstream)}</optgroup>` : ''}`;
}

function editAccountModels(account) {
  document.querySelector('#model-dialog')?.remove();
  const dialog = document.createElement('dialog');
  dialog.id = 'model-dialog'; dialog.className = 'model-dialog';
  dialog.innerHTML = `<form id="model-form"><h3>配置检测模型</h3><p>${escapeHtml(account.email)} · ${escapeHtml(account.externalId)}</p><section class="upstream-catalog"><div class="panel-heading"><h4>上游模型</h4><button type="button" id="dialog-sync-models" class="secondary-button">拉取上游模型</button></div><p>${account.modelsSyncedAt ? `最近拉取：${time(account.modelsSyncedAt)}。勾选后保存，加入定时检测。` : '尚未拉取，点击右侧按钮读取目录；也可在下方手动填写。'}</p>${account.upstreamModels.length ? `<button type="button" id="select-all-models" class="row-action">加入全部上游模型</button><div class="upstream-model-list">${account.upstreamModels.map(m => `<label><input type="checkbox" data-upstream-model="${escapeHtml(m)}" ${account.detectionModels.includes(m) ? 'checked' : ''} /><span>${escapeHtml(m)}</span></label>`).join('')}</div>` : account.modelsSyncedAt ? '<p>上游目录为空。</p>' : ''}<small>目录由上游返回，实际调用是否通过以检测结果为准。</small></section><label for="detection-models">定时检测模型 ID（每行一个，最多 20 个）</label><textarea id="detection-models" rows="6" required spellcheck="false">${escapeHtml(account.detectionModels.join('\n'))}</textarea><p>填写目标项目可用的实际模型 ID。保存后，定时检测逐个模型运行适用范围内的启用题目；手动复检可选择单个模型。</p><p>启停作用于整个账号或渠道。无接口异常时，任一模型的正式题答错会按策略禁用账号；自动恢复要求全部配置模型通过。单模型通过不会提前恢复多模型账号。</p><div class="dialog-actions"><button type="button" id="cancel-models" class="secondary-button">取消</button><button type="submit" class="primary-button small">保存模型</button></div></form>`;
  document.body.append(dialog);
  const textarea = dialog.querySelector('textarea');
  const selectedModels = () => [...new Set(textarea.value.split(/\r?\n/).map(m => m.trim()).filter(Boolean))];
  const refreshChecks = () => dialog.querySelectorAll('[data-upstream-model]').forEach(input => { input.checked = selectedModels().includes(input.dataset.upstreamModel); });
  dialog.querySelectorAll('[data-upstream-model]').forEach(input => input.addEventListener('change', () => {
    const selected = new Set(selectedModels());
    if (input.checked) selected.add(input.dataset.upstreamModel); else selected.delete(input.dataset.upstreamModel);
    textarea.value = [...selected].join('\n');
  }));
  textarea.addEventListener('input', refreshChecks);
  dialog.querySelector('#select-all-models')?.addEventListener('click', () => {
    const selected = [...new Set([...selectedModels(), ...account.upstreamModels])];
    if (selected.length > 20) { notice('定时检测最多配置 20 个模型，请逐个勾选', true); return; }
    textarea.value = selected.join('\n'); refreshChecks();
  });
  dialog.querySelector('#cancel-models').addEventListener('click', () => dialog.close());
  dialog.addEventListener('close', () => dialog.remove());
  dialog.querySelector('form').addEventListener('submit', event => {
    event.preventDefault();
    perform(async () => {
      const models = [...new Set(dialog.querySelector('textarea').value.split(/\r?\n/).map(m => m.trim()).filter(Boolean))];
      if (!models.length || models.length > 20 || models.some(m => m.length > 200 || /\s/.test(m))) throw new Error('请填写 1～20 个模型 ID，每行一个，模型 ID 内不能有空白');
      await api(`/accounts/${account.id}/models`, 'PUT', { models });
      delete state.modelSelections[account.id];
      dialog.close(); await loadData(false); render(); notice('检测模型已保存，后续同步不会覆盖');
    });
  });
  dialog.querySelector('#dialog-sync-models').onclick = () => perform(async () => {
    await api(`/accounts/${account.id}/models/sync`, 'POST'); await loadData(false);
    if (!dialog.open) return;
    const draft = textarea.value;
    dialog.close(); editAccountModels(state.accounts.find(a => a.id === account.id));
    const current = document.querySelector('#model-dialog textarea'); current.value = draft; current.dispatchEvent(new Event('input'));
    notice('上游目录已更新，未保存的模型选择已保留');
  });
  dialog.showModal();
}

function checksView() {
  return `<div class="view-body"><div class="hero-row compact"><div><p class="section-kicker">DETECTION ENGINE</p><h2>检测策略</h2><p class="muted">默认模糊匹配：回答包含标准答案即可，允许附带解释；数字按完整数值匹配，拒绝直接否定标准答案的表述；复杂语义仍应使用明确输出格式。精确匹配要求整段回答与标准答案一致。建议优先使用精确、数值或 JSON 判分。有限答案集合每行一个；新题默认试运行，验证后再取消试运行。</p></div><button id="run-check" class="primary-button" ${state.running ? 'disabled' : ''}>${icon('play')}${state.running ? '检测进行中' : '立即运行全量检测'}</button></div><div class="save-bar"><span data-draft-status></span><div><button id="preview-checks" class="secondary-button" ${state.running?'disabled':''}>全量诊断 / 验证题库</button><button id="add-check" class="secondary-button">＋新增题目</button><button id="discard-draft" class="secondary-button">放弃修改</button><button id="save-checks" class="primary-button small">保存问题集</button></div></div><section class="strategy-layout"><div class="panel strategy-list"><div class="panel-heading"><div><h3>当前问题集</h3><p>共 ${state.checks.length} 道 · 正式题参与评分，试运行题仅记录</p></div></div><div class="check-editor-list">${state.checks.map((check, index) => `<div class="check-editor" data-check-editor="${index}"><div class="check-editor-head"><span class="check-index">0${index + 1}</span><button class="delete-check" data-delete-check="${index}" ${state.checks.length === 1 ? 'disabled' : ''}>删除</button></div><label>检测题目<input data-check-field="title" data-check-index="${index}" value="${escapeHtml(check.title)}" /></label><label>匹配方式<select data-check-field="matchMode" data-check-index="${index}"><option value="FUZZY" ${(!check.matchMode || check.matchMode === 'FUZZY') ? 'selected' : ''}>模糊匹配（包含答案）</option><option value="EXACT" ${check.matchMode === 'EXACT' ? 'selected' : ''}>精确匹配（整段一致）</option>${[["NUMERIC","数值与容差"],["ONE_OF","有限答案集合"],["JSON","JSON 结构一致"]].map(([key,label])=>`<option value="${key}" ${check.matchMode===key?"selected":""}>${label}</option>`).join("")}</select></label><label>标准答案 / 评分要点<textarea data-check-field="answer" data-check-index="${index}" rows="3">${escapeHtml(check.answer)}</textarea></label><label class="remember check-enabled"><input type="checkbox" data-check-active="${index}" ${check.active !== false ? 'checked' : ''} />启用此题</label><label>适用项目（留空为全部）<input data-check-field="projectScope" data-check-index="${index}" value="${escapeHtml(check.projectScope||'')}" placeholder="项目代码，逗号分隔" /></label><label>适用模型（留空为全部）<input data-check-field="modelScope" data-check-index="${index}" value="${escapeHtml(check.modelScope||'')}" placeholder="模型 ID，逗号分隔" /></label><label>数值容差<input type="number" min="0" step="any" data-check-field="tolerance" data-check-index="${index}" value="${check.tolerance||0}" /></label><label class="remember"><input type="checkbox" data-check-observe="${index}" ${check.observeOnly?'checked':''}>试运行题：记录结果，不参与评分与启停</label><label>能力标签<input data-check-field="model" data-check-index="${index}" value="${escapeHtml(check.model)}" /></label></div>`).join('')}</div></div><div class="panel policy-panel"><div class="panel-heading"><div><h3>判定策略</h3><p>账号与渠道状态如何变化</p></div></div><div class="policy-step"><span class="policy-number green-bg">1</span><div><strong>通过检测</strong><p>全部适用正式题通过，保留在生产号池。</p></div></div><div class="policy-step"><span class="policy-number amber-bg">2</span><div><strong>连续未通过</strong><p>本轮无接口异常时，任一模型的正式题答错计为一轮未通过；连续 ${state.disableFailures} 轮未通过后自动禁用，下轮继续复检。仅诊断不改变计数；参与管控时使用相同阈值。</p></div></div><div class="policy-step"><span class="policy-number red-bg">3</span><div><strong>接口异常</strong><p>记录 ERROR 与检测异常状态，保持启停；失败证据在有效期内保留。</p></div></div><div class="policy-step"><span class="policy-number blue-bg">4</span><div><strong>恢复观察</strong><p>${state.restorePasses === 1 ? '一轮全部题目通过后自动恢复。' : `连续 ${state.restorePasses} 轮全部通过后自动恢复。`}仅恢复系统自动禁用的账号。</p></div></div></div></section></div>`;
}

function settingsView() {
  const settings = state.settingsDraft || state;
  return `<div class="view-body"><div class="save-bar"><span data-draft-status></span><div><button id="discard-draft" class="secondary-button">放弃修改</button><button class="primary-button small" id="save-settings">保存设置</button></div></div><section class="settings-grid"><div class="panel settings-card"><div class="panel-heading"><div><h3>检测调度</h3><p>自动巡检的运行节奏</p></div>${icon('clock')}</div><label class="remember"><input id="scheduler-enabled" type="checkbox" ${settings.schedulerEnabled?'checked':''}>启用自动巡检</label><p>完成一轮后等待设定间隔；修改阈值不会推迟下一次检测。</p><label class="setting-label">检测间隔<div class="interval-input"><input id="schedule-value" type="number" min="1" max="999" value="${settings.scheduleValue}" /><select id="schedule-unit"><option value="minutes" ${settings.scheduleUnit === 'minutes' ? 'selected' : ''}>分钟</option><option value="hours" ${settings.scheduleUnit === 'hours' ? 'selected' : ''}>小时</option><option value="days" ${settings.scheduleUnit === 'days' ? 'selected' : ''}>天</option></select></div><small class="setting-help">支持 1 分钟至 999 天，保存后用于下一次自动巡检。</small></label><label class="setting-label">连续未通过轮数<input id="disable-failures" type="number" min="1" max="20" step="1" value="${settings.disableFailures}" /><small class="setting-help">支持 1–20 轮。设为 1 时，一轮未通过即禁用整个账号或渠道；接口异常不计入。保存后从下一轮生效，已有连续失败次数保留。人工参与管控时使用相同阈值；仅诊断不影响计数。</small></label><label class="setting-label">恢复观察次数<select id="restore-passes"><option value="1" ${settings.restorePasses === 1 ? 'selected' : ''}>连续 1 次通过</option><option value="2" ${settings.restorePasses === 2 ? 'selected' : ''}>连续 2 次通过</option><option value="3" ${settings.restorePasses === 3 ? 'selected' : ''}>连续 3 次通过</option><option value="5" ${settings.restorePasses === 5 ? 'selected' : ''}>连续 5 次通过</option></select></label><label class="setting-label">并行账号数（1–4）<input id="parallelism" type="number" min="1" max="4" value="${settings.parallelism||2}"><small>每个账号最多同时答 4 题，优先覆盖不同模型；默认 2 个账号并行。</small></label><label class="setting-label">批次时长上限（分钟）<input id="max-run-minutes" type="number" min="1" max="1440" value="${settings.maxRunMinutes||120}"></label><label class="setting-label">批次调用上限<input id="max-checks" type="number" min="1" max="100000" value="${settings.maxChecks||20000}"></label><label class="setting-label">在线历史保留天数（0 为永久）<input id="retention-days" type="number" min="0" max="3650" value="${settings.retentionDays||0}"><small>先保存压缩归档，再移出在线明细；始终保留告警统计窗口。归档可在检测记录下载。</small></label></div><div class="panel settings-card"><div class="panel-heading"><div><h3>项目连接</h3><p>New API 支持在线配置，保存后立即生效</p></div></div>${state.projects.map(project => `<div class="connection-row"><div><strong>${escapeHtml(project.code)}</strong><small>${project.enabled ? '已配置' : '未配置'} · ${escapeHtml(project.capability)}</small></div></div>`).join('')}<div class="dialog-actions"><button id="configure-newapi" class="secondary-button">配置 New API</button><button id="configure-smtp" class="secondary-button">邮件与通知（SMTP）</button><button id="sync-accounts" class="secondary-button">同步并检查连接</button></div></div></section>${detectionPlanView()}</div>`;
}

function historyView() {
  const f = state.historyFilters, h = state.historyPage;
  const options = (key, items) => items.map(([value, label]) => `<option value="${value}" ${(f[key] || '') === value ? 'selected' : ''}>${label}</option>`).join('');
  const triggerLabel = value => ({ MANUAL: '手动检测', SCHEDULED: '定时检测', RETEST: '单账号复检' }[value] || value);
  const active=state.history.find(r=>r.status==='RUNNING');
  return `<div class="view-body history-view">${active?`<section class="panel active-detection"><div><strong>${runLabel(active)} · ${active.diagnostic?'仅诊断':'参与管控'}</strong><p>${active.completedChecks||0} / ${active.plannedChecks||0} 题 · 停止后保留已完成记录</p></div>${stopButton(active)}</section>`:''}<section class="panel history-panel"><div class="panel-heading"><div><h3>检测批次</h3><p>按批次开始时间查询 · 账号及答题结果筛选命中批次，详情展示整批记录</p></div>${state.historyLoading ? '<span class="history-loading" role="status">正在更新…</span>' : ''}</div>
    <details class="history-filter-panel" data-preserve="history-filters"><summary>筛选检测记录 <span>${Object.values(state.historyApplied).filter(Boolean).length ? `已应用 ${Object.values(state.historyApplied).filter(Boolean).length} 项条件` : '时间、项目、账号与结果'}</span></summary><form id="history-query" class="history-filters">
      <label>开始时间<input type="datetime-local" step="1" data-history-filter="from" value="${escapeHtml(f.from || '')}" /></label>
      <label>结束时间<input type="datetime-local" step="1" data-history-filter="to" value="${escapeHtml(f.to || '')}" /></label>
      <label>触发方式<select data-history-filter="triggerType">${options('triggerType', [['', '全部方式'], ['MANUAL', '手动检测'], ['SCHEDULED', '定时检测'], ['RETEST', '单账号复检']])}</select></label>
      <label>批次状态<select data-history-filter="status">${options('status', [['', '全部状态'], ['RUNNING', '检测中'], ['SUCCEEDED', '已完成'], ['FAILED', '执行异常'],['CANCELLED','已停止'],['INTERRUPTED','执行中断'],['SKIPPED','无可执行项']])}</select></label>
      <label>所属项目<select data-history-filter="project">${options('project', [['', '全部项目'], ...projectCodes().map(code => [code, code])])}</select></label>
      <label>答题结果<select data-history-filter="outcome">${options('outcome', [['', '全部结果'], ['PASS', '通过'], ['FAIL', '答错'], ['ERROR', '异常']])}</select></label>
      <label class="history-account">账号<input data-history-filter="account" maxlength="200" placeholder="账号 ID 或完整邮箱" value="${escapeHtml(f.account || '')}" /></label>
      <div class="history-filter-actions"><button type="submit" class="primary-button small" ${state.historyLoading ? 'disabled' : ''}>查询</button><button type="button" id="history-reset" class="secondary-button" ${state.historyLoading ? 'disabled' : ''}>重置</button></div>
    </form></details>
    ${state.historyError ? `<p class="history-error" role="alert">${escapeHtml(state.historyError)}</p>` : ''}
    <div class="table-wrap" aria-busy="${state.historyLoading}"><table><thead><tr><th>开始时间</th><th>触发</th><th>状态</th><th>批次耗时</th><th>答题进度</th><th>账号数 / 通过 / 答错 / 异常</th><th>详情</th></tr></thead><tbody>${state.historyLoading && !h.items.length ? '<tr><td colspan="7" class="empty-state">正在查询…</td></tr>' : state.historyError ? '<tr><td colspan="7" class="empty-state">查询失败，请调整条件或重试</td></tr>' : h.items.map(run => `<tr><td>${time(run.startedAt)}</td><td>${escapeHtml(triggerLabel(run.triggerType))}<small>${run.diagnostic?'仅诊断':'参与管控'}</small></td><td>${escapeHtml(runLabel(run))}<small class="account-reason">${escapeHtml(run.errorMessage || '')}</small></td><td>${duration(run.durationMs)}${run.status === 'RUNNING' ? '<small class="account-reason">进行中</small>' : ''}</td><td class="check-progress">${run.plannedChecks == null ? '未记录' : `${run.completedChecks ?? 0} / ${run.plannedChecks}`}<small class="account-reason">${run.plannedChecks == null ? '历史批次' : run.status === 'RUNNING' ? '已记录 / 计划答题' : run.completedChecks < run.plannedChecks ? (run.status==='CANCELLED'?'已停止，保留完成记录':'未完整执行，请查看异常') : '全部记录（含异常）'}</small></td><td>${run.total} / ${run.passed} / ${run.failed} / ${run.errors}</td><td><button class="row-action" data-run-id="${run.id}">查看答题记录</button>${stopButton(run)}</td></tr>`).join('') || '<tr><td colspan="7" class="empty-state">没有符合条件的检测记录</td></tr>'}</tbody></table></div>
    <div class="history-pagination"><span>${state.historyError ? '查询未完成' : `共 ${h.total} 个批次 · 第 ${h.page} / ${Math.max(1, h.totalPages)} 页 · 每页 ${h.pageSize} 条`}</span><div><button class="secondary-button" data-history-page="${h.page - 1}" ${state.historyLoading || state.historyError || h.page <= 1 ? 'disabled' : ''}>上一页</button><button class="secondary-button" data-history-page="${h.page + 1}" ${state.historyLoading || state.historyError || h.page >= h.totalPages ? 'disabled' : ''}>下一页</button></div></div>
  </section>${auditView()}</div>`;
}

function auditView() {
  const a=state.audit;
  return `<details class="panel audit-panel" data-preserve="audit"><summary>操作审计与历史归档</summary><div class="table-wrap"><table><thead><tr><th>时间 / 操作人</th><th>操作 / 对象</th><th>说明</th></tr></thead><tbody>${a.items.map(x=>`<tr><td>${time(x.createdAt)}<small>${escapeHtml(x.actor)}</small></td><td>${escapeHtml(x.action)}<small>${escapeHtml(x.target)}</small></td><td>${escapeHtml(x.detail||'')}</td></tr>`).join('')}</tbody></table></div><div class="history-pagination"><span>${a.total} 条 · 第 ${a.page} 页</span><div><button class="secondary-button" data-audit-page="${a.page-1}" ${a.page<=1?'disabled':''}>上一页</button><button class="secondary-button" data-audit-page="${a.page+1}" ${a.page*20>=a.total?'disabled':''}>下一页</button></div></div><p>等待汇总告警的账号轮次：${state.archives.pendingAlertRounds||0}</p><div class="archive-list">${state.archives.files.map(name=>`<button class="row-action" data-archive="${escapeHtml(name)}">下载 ${escapeHtml(name)}</button>`).join('')||'<p>暂无归档；在线保留期在系统设置中配置。</p>'}</div></details>`;
}
function bindEvents() {
  bindStopButtons();
  document.querySelector('#preview-checks')?.addEventListener('click',()=>perform(async()=>{if(checksDirty())throw new Error('请先保存题库');const run=await api('/detection-runs?diagnostic=true','POST');await loadData(false);render();schedulePoll();openResults(run.id);}));
  document.querySelectorAll('[data-audit-page]').forEach(b=>b.onclick=()=>perform(async()=>{state.audit=await api('/operations/audit?page='+b.dataset.auditPage);render();}));
  document.querySelectorAll('[data-archive]').forEach(b=>b.onclick=()=>perform(async()=>{const response=await fetch('/api/operations/archives/'+encodeURIComponent(b.dataset.archive),{headers:{Authorization:'Bearer '+token}});if(!response.ok)throw new Error('下载归档失败');const url=URL.createObjectURL(await response.blob());const a=document.createElement('a');a.href=url;a.download=b.dataset.archive;a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);}));
  bindFinanceEvents({ api, perform, render, notice });
  bindAlertEvents({ api, perform, notice, render, accounts: state.accountCatalog });
  bindIntegrationStandardEvents({ perform, notice, reload: async () => { await loadIntegrationStandard(api); render(); } });
  document.querySelectorAll('[data-view]').forEach(button => button.addEventListener('click', () => navigate(button.dataset.view)));
  document.querySelectorAll('[data-history-filter]').forEach(input => {
    const capture = () => { state.historyFilters[input.dataset.historyFilter] = input.value; };
    input.addEventListener('input', capture); input.addEventListener('change', capture);
  });
  document.querySelector('#history-query')?.addEventListener('submit', event => {
    event.preventDefault(); perform(async () => {
      state.historyFilters = Object.fromEntries([...document.querySelectorAll('[data-history-filter]')].map(input => [input.dataset.historyFilter, input.value]));
      const {from,to} = state.historyFilters;
      if (from && to && new Date(from) > new Date(to)) throw new Error('开始时间不能晚于结束时间');
      document.querySelector('.history-panel .table-wrap')?.scrollTo(0,0);
      state.historyApplied = { ...state.historyFilters };
      state.historyLoading = true; render(); await loadHistory(1); render();
    });
  });
  document.querySelector('#history-reset')?.addEventListener('click', () => perform(async () => {
    document.querySelector('.history-panel .table-wrap')?.scrollTo(0,0);
    state.historyFilters = {}; state.historyApplied = {};
    state.historyLoading = true; render(); await loadHistory(1); render();
  }));
  document.querySelectorAll('[data-history-page]').forEach(button => button.addEventListener('click', () => perform(async () => {
    document.querySelector('.history-panel .table-wrap')?.scrollTo(0,0);
    const page = Number(button.dataset.historyPage);
    state.historyLoading = true; render(); await loadHistory(page); render();
  })));
  document.querySelectorAll('[data-project]').forEach(button => button.addEventListener('click', () => { state.projectFilter = button.dataset.project; state.accountPage = 1; refreshAccountPage(); }));
  document.querySelector('#logout')?.addEventListener('click', () => perform(async () => { await api('/auth/logout', 'POST'); token = ''; sessionStorage.removeItem('poolguard-token'); state.loggedIn = false; clearFinance(); clearTimeout(pollTimer); render(); }));
  document.querySelector('#login-form')?.addEventListener('submit', event => { event.preventDefault(); perform(async () => {
    const login = await api('/auth/login', 'POST', { username: document.querySelector('#login-user').value, password: document.querySelector('#login-password').value });
    token = login.token; sessionStorage.setItem('poolguard-token', token); await loadData(); state.loggedIn = true; await navigate(location.hash.slice(1)); schedulePoll();
  }); });
  document.querySelector('.eye-button')?.addEventListener('click', () => { const input = document.querySelector('#login-password'); input.type = input.type === 'password' ? 'text' : 'password'; });
  document.querySelector('#account-search')?.addEventListener('input', event => { state.search=event.target.value;state.accountPage=1;clearTimeout(accountSearchTimer);accountSearchTimer=setTimeout(refreshAccountPage,300); });
  bindUsabilityEvents();
  document.querySelector('#save-settings')?.addEventListener('click', () => perform(async () => {
    const value = Number(document.querySelector('#schedule-value').value);
    if (!Number.isInteger(value) || value < 1 || value > 999) throw new Error('间隔必须是 1 到 999 的整数');
    const disableFailures = Number(document.querySelector('#disable-failures').value);
    if (!Number.isInteger(disableFailures) || disableFailures < 1 || disableFailures > 20) throw new Error('连续未通过轮数必须是 1 到 20 的整数');
    Object.assign(state, await api('/settings', 'PATCH', { scheduleValue: value, scheduleUnit: document.querySelector('#schedule-unit').value, restorePasses: Number(document.querySelector('#restore-passes').value), disableFailures,...advancedSettings() }));
    state.settingsDraft = null; render(); notice('检测设置已保存');
  }));
  document.querySelector('#add-check')?.addEventListener('click', () => { state.checks.push({ title: '', answer: '', model: '自定义能力', active: true, matchMode: 'EXACT', observeOnly: true, projectScope: '', modelScope: '', tolerance: 0 }); render(); document.querySelector('.check-editor:last-child')?.scrollIntoView({block:'center'}); document.querySelector('.check-editor:last-child input')?.focus({preventScroll:true}); });
  document.querySelectorAll('[data-delete-check]').forEach(button => button.addEventListener('click', () => { state.checks.splice(Number(button.dataset.deleteCheck), 1); render(); }));
  document.querySelectorAll('[data-check-field]').forEach(input => input.addEventListener('input', event => { state.checks[Number(event.target.dataset.checkIndex)][event.target.dataset.checkField] = event.target.dataset.checkField==='tolerance'?Number(event.target.value):event.target.value; updateDraftStatus(); }));
  document.querySelectorAll('[data-check-active]').forEach(input => input.addEventListener('change', event => { state.checks[Number(event.target.dataset.checkActive)].active = event.target.checked; updateDraftStatus(); }));
  document.querySelectorAll('[data-check-observe]').forEach(input=>input.onchange=()=>{state.checks[Number(input.dataset.checkObserve)].observeOnly=input.checked;updateDraftStatus();});
  document.querySelector('#save-checks')?.addEventListener('click', () => perform(async () => {
    if (state.checks.some(c => !c.title.trim() || !c.answer.trim() || !c.model.trim())) throw new Error('请补齐题目、答案和能力标签');
    state.checks = await api('/check-policies?revision='+encodeURIComponent(state.policyRevision), 'PUT', state.checks.map(check => ({
      id: check.id || null, policy: { title: check.title, answer: check.answer, model: check.model, active: check.active !== false, matchMode: check.matchMode || 'FUZZY',projectScope:check.projectScope||'',modelScope:check.modelScope||'',observeOnly:!!check.observeOnly,tolerance:Number(check.tolerance||0) }
    })));
    const catalog=await api('/check-policies/catalog');state.checks=catalog.items;state.policyRevision=catalog.revision;state.savedChecks = structuredClone(state.checks); render(); notice('问题集已保存');
  }));
  document.querySelector('#edit-interval')?.addEventListener('click', () => { navigate('settings'); });
  document.querySelector('#configure-newapi')?.addEventListener('click', () => perform(editNewApiConnection));
  document.querySelector('#configure-smtp')?.addEventListener('click', () => perform(editSmtpConfig));
  document.querySelector('#sync-accounts')?.addEventListener('click', () => perform(async () => {
    const reports = await api('/accounts/sync', 'POST'); await loadData(false); render();
    notice(reports.length ? reports.map(r => `${r.project}：${r.success ? `同步 ${r.accounts} 个账号` : r.message}`).join('；') : '尚未配置项目管理 API Key', !reports.length || reports.some(r => !r.success));
  }));
  document.querySelectorAll('[data-edit-models]').forEach(button => button.addEventListener('click', () => editAccountModels(state.accounts.find(a => a.id === button.dataset.editModels))));
  document.querySelector('#run-check')?.addEventListener('click', () => perform(async () => {
    if (state.running) throw new Error('已有检测正在执行，请等待当前批次结束');
    if (checksDirty()) throw new Error('问题集有未保存修改，请先保存再开始检测');
    const run = await api('/detection-runs', 'POST'); await loadData(false); render(); schedulePoll(); notice('检测批次已开始'); openResults(run.id);
  }));
  document.querySelectorAll('button[data-run-id]').forEach(button => button.addEventListener('click', () => openResults(button.dataset.runId)));
}

function advancedSettings() { return {schedulerEnabled:document.querySelector('#scheduler-enabled').checked,parallelism:Number(document.querySelector('#parallelism').value),maxRunMinutes:Number(document.querySelector('#max-run-minutes').value),maxChecks:Number(document.querySelector('#max-checks').value),retentionDays:Number(document.querySelector('#retention-days').value)}; }
function bindUsabilityEvents() {
  document.querySelectorAll('#app .table-wrap').forEach(table => { table.tabIndex = 0; table.setAttribute('role', 'region'); table.setAttribute('aria-label', '数据列表，可滚动查看'); });
  document.querySelector('.skip-link')?.addEventListener('click', event => { event.preventDefault(); document.querySelector('#main-view')?.focus(); });
  document.querySelector('#discard-draft')?.addEventListener('click', () => confirmAction('放弃未保存修改', '将恢复为上次保存的内容。', () => { if (state.currentView === 'checks') state.checks = structuredClone(state.savedChecks); else state.settingsDraft = null; render(); }));
  document.querySelectorAll('[data-account-detail]').forEach(button => button.onclick = () => openAccount(state.accounts.find(a => a.id === button.dataset.accountDetail)));
  for (const [selector, key] of [['#account-status','accountStatus'],['#account-sort','accountSort'],['#account-page-size','accountPageSize']]) {
    document.querySelector(selector)?.addEventListener('change', event => { state[key] = key === 'accountPageSize' ? Number(event.target.value) : event.target.value; state.accountPage = 1; refreshAccountPage(); });
  }
  document.querySelector('#reset-accounts')?.addEventListener('click', () => { Object.assign(state, {search:'',projectFilter:'all',accountStatus:'all',accountPage:1}); refreshAccountPage(); });
  document.querySelectorAll('[data-account-page]').forEach(button => button.onclick = () => { state.accountPage = Number(button.dataset.accountPage); refreshAccountPage(); const table = document.querySelector('.account-table-scroll'); if(table) table.scrollTop = 0; });
  document.querySelectorAll('#schedule-value, #schedule-unit, #restore-passes, #disable-failures, #scheduler-enabled, #parallelism, #max-run-minutes, #max-checks, #retention-days').forEach(input => input.addEventListener('input', () => {
    const draft = {scheduleValue: document.querySelector('#schedule-value').value, scheduleUnit: document.querySelector('#schedule-unit').value, restorePasses: Number(document.querySelector('#restore-passes').value), disableFailures: document.querySelector('#disable-failures').value,...advancedSettings()};
    state.settingsDraft = Object.entries(draft).every(([key,value]) => String(state[key]) === String(value)) ? null : draft;
    updateDraftStatus();
  }));
}

function resultRows(dialog) {
  const rows=dialog.results||[];const pages=Math.max(1,dialog.resultTotalPages||1);
  dialog.resultPage=dialog.resultPage||1;
  const container = dialog.querySelector('.results-list');
  const scroll = container.scrollTop;
  const open = [...container.querySelectorAll('details[open]')].map(el => el.dataset.resultKey);
  container.innerHTML = rows.map((r,index) => {
    const key = String(r.id || `${r.accountId}-${r.model}-${r.policyId}-${index}`);
    return `<article class="result-card"><div class="result-card-heading"><span class="result-badge ${r.outcome.toLowerCase()}">${({PASS:'通过',FAIL:'答错',ERROR:'接口异常'})[r.outcome] || escapeHtml(r.outcome)}</span><strong>${escapeHtml(state.accountCatalog.find(a => a.id === r.accountId)?.email || r.accountId)}</strong><span>${duration(r.latencyMs)}</span></div><p class="result-timing">${escapeHtml(r.model || '未记录模型')} · ${time(r.createdAt)}</p><p class="result-question">${escapeHtml(r.question || '状态回写')}</p>${r.reason ? `<p class="inline-warning">${escapeHtml(r.reason)}</p>` : ''}<details data-result-key="${escapeHtml(key)}" ${open.includes(key) || (r.outcome !== 'PASS' && !dialog.hasRendered) ? 'open' : ''}><summary>标准答案与实际回答 · ${r.matchMode === 'FUZZY' ? '模糊匹配' : r.matchMode === 'EXACT' ? '精确匹配' : '历史结果'}</summary><p>标准答案：${escapeHtml(r.expectedAnswer || '—')}</p><pre>${escapeHtml(r.answerExcerpt || '无回答')}</pre></details></article>`;
  }).join('') || '<div class="empty-state">暂无符合条件的逐题记录。检测进行中时会自动更新。</div>';
  container.scrollTop = scroll; dialog.hasRendered = true;
  dialog.querySelector('[data-result-count]').textContent = `共 ${dialog.resultTotal||0} 条 · 第 ${dialog.resultPage} / ${pages} 页`;
  dialog.querySelector('[data-result-prev]').disabled = dialog.resultPage <= 1;
  dialog.querySelector('[data-result-next]').disabled = dialog.resultPage >= pages;
  const run = dialog.run || state.history.find(r => r.id === dialog.dataset.runId) || state.historyPage.items.find(r => r.id === dialog.dataset.runId);
  const counters = ['PASS','FAIL','ERROR'].map(key => `${({PASS:'通过',FAIL:'答错',ERROR:'异常'})[key]} ${(dialog.results || []).filter(r => r.outcome === key).length}`).join(' · ');
  dialog.querySelector('[data-result-stop]').innerHTML=stopButton(run);bindStopButtons(dialog);
  dialog.querySelector('[data-result-summary]').textContent = `${run?runLabel(run)+' · ':''}${run?.diagnostic?'仅诊断 · ':''}当前页：${counters}${run?.plannedChecks != null ? ` · 进度 ${run.completedChecks ?? 0}/${run.plannedChecks}` : ''}`;
}
async function refreshResults(dialog) {
  if (!dialog.open) return;
  if (dialog.loading) { dialog.refreshQueued = true; return; }
  dialog.loading = true;
  try {
    const params=new URLSearchParams({page:dialog.resultPage||1,outcome:dialog.querySelector('[data-result-outcome]').value,search:dialog.querySelector('[data-result-search]').value.trim()});
    const rows = await api(`/detection-runs/${dialog.dataset.runId}/results-page?${params}`);
    if (!dialog.open || dialog.refreshQueued) return;
    dialog.results=rows.items;dialog.resultTotal=rows.total;dialog.resultTotalPages=rows.totalPages;dialog.run=rows.run;resultRows(dialog);
  } catch(error) {
    if (!dialog.open) return;
    dialog.querySelector('.results-list').innerHTML = `<div class="empty-state"><p class="history-error">${escapeHtml(error.message)}</p><button class="secondary-button" data-results-retry>重新加载</button></div>`;
    dialog.querySelector('[data-results-retry]').onclick = () => refreshResults(dialog);
  } finally {
    dialog.loading = false;
    if (dialog.refreshQueued && dialog.open) { dialog.refreshQueued = false; await refreshResults(dialog); }
  }
}
function openResults(id) {
  if (!id) return;
  document.querySelector('#results-dialog')?.close();
  const opener = document.activeElement;
  const dialog = document.createElement('dialog'); dialog.id = 'results-dialog'; dialog.className = 'results-dialog'; dialog.dataset.runId = id;
  dialog.setAttribute('aria-labelledby','results-title');
  dialog.innerHTML = `<div class="dialog-heading"><div><h3 id="results-title">检测详情</h3><p data-result-summary>正在加载逐题记录…</p></div><button class="icon-button" data-close aria-label="关闭检测详情" autofocus>×</button></div><div class="result-filters"><label class="search-box">${icon('search')}<input data-result-search aria-label="搜索逐题记录" placeholder="搜索账号、模型、题目或回答"></label><label>结果<select data-result-outcome><option value="">全部结果</option><option value="FAIL">仅答错</option><option value="ERROR">仅接口异常</option><option value="PASS">仅通过</option></select></label><button class="secondary-button" data-results-refresh>刷新</button><span data-result-stop></span></div><div class="results-list"><div class="empty-state">正在加载…</div></div><div class="history-pagination"><span data-result-count>批次 ${escapeHtml(id.slice(0,8))}</span><div><button class="secondary-button" data-result-prev disabled>上一页</button><button class="secondary-button" data-result-next disabled>下一页</button><button class="primary-button small" data-close>关闭详情</button></div></div>`;
  dialog.querySelectorAll('[data-close]').forEach(button => button.onclick = () => dialog.close());
  dialog.querySelector('[data-results-refresh]').onclick = () => refreshResults(dialog);
  for (const selector of ['[data-result-search]','[data-result-outcome]']) dialog.querySelector(selector).addEventListener('input', () => { dialog.resultPage=1;clearTimeout(dialog.searchTimer);dialog.searchTimer=setTimeout(()=>refreshResults(dialog),250); dialog.querySelector('.results-list').scrollTop = 0; });
  for (const [selector, delta] of [['[data-result-prev]',-1],['[data-result-next]',1]]) dialog.querySelector(selector).onclick = () => { dialog.resultPage += delta; refreshResults(dialog); dialog.querySelector('.results-list').scrollTop = 0; };
  dialog.addEventListener('close', () => { dialog.remove(); if (state.loggedIn) render(); if (opener?.isConnected) opener.focus({preventScroll:true}); else document.querySelector('[data-run-id]')?.focus({preventScroll:true}); });
  document.body.append(dialog); dialog.showModal(); refreshResults(dialog);
}
window.addEventListener('beforeunload', event => { if (state.loggedIn && hasDrafts()) { event.preventDefault(); event.returnValue = ''; } });
window.addEventListener('hashchange', () => { if (state.loggedIn) navigate(location.hash.slice(1), true); });

render();
(async () => {
  try {
    const system = await api('/system'); Object.assign(state, system);
    if (token) { await loadData(); state.loggedIn = true; schedulePoll(); }
    if (state.loggedIn) await navigate(location.hash.slice(1), true);
  } catch (error) { notice(error.message, true); }
})();


async function editSmtpConfig() {
  const config=await api('/settings/smtp');
  const dialog=document.createElement('dialog');
  dialog.className='model-dialog connection-dialog';dialog.setAttribute('aria-labelledby','smtp-title');
  dialog.innerHTML=`<form><h3 id="smtp-title">邮件与通知 · SMTP</h3>
    <p>保存后立即用于后续邮件发送。${config.source==='SERVER'?'当前使用服务器配置。':'当前使用页面保存的配置。'}</p>
    <label class="remember"><input name="enabled" type="checkbox" ${config.enabled?'checked':''}>启用 SMTP 邮件</label>
    <label>SMTP 主机<input name="host" maxlength="253" value="${escapeHtml(config.host)}" placeholder="例如：smtp.qq.com（请手动填写）" autocomplete="off"></label>
    <label>端口<input name="port" type="number" min="1" max="65535" required value="${config.port}"></label>
    <label>加密方式<select name="security">${[['STARTTLS','STARTTLS（通常为 587）'],['SSL','SSL/TLS（通常为 465）'],['NONE','无加密（仅限无认证中继）']].map(([key,label])=>`<option value="${key}" ${config.security===key?'selected':''}>${label}</option>`).join('')}</select></label>
    <label>用户名<input name="username" maxlength="320" value="${escapeHtml(config.username)}" autocomplete="off" placeholder="邮箱账号"></label>
    <label>密码 / SMTP 授权码<input name="password" type="password" maxlength="256" autocomplete="new-password" placeholder="${config.credentialConfigured?'已配置，留空保留原凭据':'请输入邮箱 SMTP 授权码'}"></label>
    <label class="remember"><input name="clearPassword" type="checkbox">清除已保存的密码</label>
    <label>发件地址<input name="from" type="email" maxlength="320" value="${escapeHtml(config.from)}" placeholder="留空时使用用户名邮箱"></label>
    <label class="remember"><input name="forceLogin" type="checkbox" ${config.forceLogin?'checked':''}>强制 AUTH LOGIN</label>
    <p>密码加密保存且不回显。更换主机、端口、用户名或加密方式时需重新输入密码。TLS 证书始终验证。</p>
    <p>保存后可到“稳定性与告警 → 通知连接”发送测试邮件，并在告警规则中设置收件人。</p>
    <p data-smtp-result role="status" aria-live="polite"></p>
    <div class="dialog-actions"><button type="button" data-cancel class="secondary-button">取消</button><button type="submit" class="primary-button">保存并生效</button></div></form>`;
  const form=dialog.querySelector('form');let pending=false;
  const validateSmtpFields=()=>{
    const f=form.elements;
    f.host.required=f.enabled.checked;
    f.host.setCustomValidity(f.enabled.checked && !f.host.value.trim()?'请填写 SMTP 主机，灰色示例不是已保存的配置':'');
    const changed=f.host.value.trim()!==config.host || Number(f.port.value)!==config.port || f.username.value.trim()!==config.username || f.security.value!==config.security;
    f.password.setCustomValidity(config.credentialConfigured && changed && !f.clearPassword.checked && !f.password.value
      ?'连接信息已变更，请重新输入 SMTP 授权码；留空只能保留原连接的凭据':'');
  };
  form.addEventListener('input',validateSmtpFields);
  form.addEventListener('change',validateSmtpFields);
  validateSmtpFields();
  form.addEventListener('submit',async event=>{
    event.preventDefault();if(pending || !form.reportValidity())return;
    const f=form.elements;
    const request={enabled:f.enabled.checked,host:f.host.value.trim(),port:Number(f.port.value),security:f.security.value,
      username:f.username.value.trim(),password:f.password.value,clearPassword:f.clearPassword.checked,from:f.from.value.trim(),forceLogin:f.forceLogin.checked};
    pending=true;form.querySelectorAll('button,input,select').forEach(el=>el.disabled=true);
    const result=dialog.querySelector('[data-smtp-result]');result.textContent='正在保存…';
    try {await api('/settings/smtp','PUT',request);dialog.close();notice('SMTP 配置已保存并生效');}
    catch(error){result.textContent=error.message;}
    finally {request.password='';pending=false;form.querySelectorAll('button,input,select').forEach(el=>el.disabled=false);}
  });
  dialog.querySelector('[data-cancel]').onclick=()=>dialog.close();
  dialog.addEventListener('cancel',event=>{if(pending)event.preventDefault();});
  dialog.addEventListener('close',()=>{form.elements.password.value='';dialog.remove();});
  document.body.append(dialog);dialog.showModal();
}

async function editNewApiConnection() {
  const config = await api('/project-connections/new-api');
  const dialog = document.createElement('dialog');
  dialog.className = 'model-dialog connection-dialog';
  dialog.setAttribute('aria-labelledby', 'connection-title');
  dialog.innerHTML = `<form id="connection-form"><h3 id="connection-title">New API 接入配置</h3>
    <p>填写 New API 部署根地址及管理员个人访问令牌。令牌需具备渠道读取和操作权限，不是调用模型的 API Key。</p>
    <label>部署地址<input name="baseUrl" type="url" maxlength="300" required value="${escapeHtml(config.baseUrl)}" placeholder="http://127.0.0.1:3000" /></label>
    <label>管理员个人访问令牌<input name="token" type="password" maxlength="256" autocomplete="new-password" placeholder="${config.credentialConfigured ? '已配置；留空保留原令牌' : '请输入管理员个人访问令牌'}" /></label>
    <p>令牌加密保存在服务端，保存后不会回显。${config.source === 'SERVER' ? '当前使用服务器配置。' : '当前使用页面保存的配置。'}</p>
    <p>检测模型按渠道单独配置。同步后，在“账号与渠道”中找到目标渠道，点击“配置模型”选择该渠道要检测的模型；未配置模型的渠道不会参与检测。</p>
    <label>请求协议<select name="endpointType">${[['auto','自动选择'],['openai','Chat Completions'],['openai-response','Responses']].map(([v,label])=>`<option value="${v}" ${config.endpointType===v?'selected':''}>${label}</option>`).join('')}</select></label>
    <label class="remember"><input name="enabled" type="checkbox" ${config.enabled?'checked':''} />启用 New API 接入</label>
    <p id="connection-result" role="status" aria-live="polite">测试连接只检查管理接口和权限，不调用模型、不启停渠道。</p>
    <div class="dialog-actions"><button type="button" id="connection-cancel" class="secondary-button">取消</button><button type="button" id="connection-test" class="secondary-button">测试连接</button><button type="submit" class="primary-button">保存并生效</button></div></form>`;
  document.body.append(dialog);
  const form = dialog.querySelector('form');
  let pending = false;
  const read = () => ({baseUrl:form.elements.baseUrl.value.trim(), token:form.elements.token.value.trim(),
    endpointType:form.elements.endpointType.value,enabled:form.elements.enabled.checked});
  async function submit(save) {
    if (pending || !form.reportValidity()) return;
    pending = true;
    const request = read();
    form.querySelectorAll('button,input,select').forEach(el=>el.disabled=true);
    const result = dialog.querySelector('#connection-result');
    result.textContent = save ? '正在保存…' : '正在验证连接…';
    try {
      const data = await api('/project-connections/new-api' + (save ? '' : '/test'), save ? 'PUT' : 'POST', request);
      if (save) {
        form.elements.token.value = '';
        Object.assign(state, await api('/system'));
        dialog.close(); render(); notice('New API 接入配置已保存并生效，可同步渠道');
      } else result.textContent = data.message;
    } catch(error) { result.textContent=error.message; }
    finally { request.token=''; pending=false;form.querySelectorAll('button,input,select').forEach(el=>el.disabled=false); }
  }
  form.addEventListener('submit',event=>{event.preventDefault();submit(true);});
  dialog.querySelector('#connection-test').onclick=()=>submit(false);
  dialog.querySelector('#connection-cancel').onclick=()=>dialog.close();
  dialog.addEventListener('cancel',event=>{if(pending)event.preventDefault();});
  dialog.addEventListener('close',()=>{form.elements.token.value='';dialog.remove();});
  dialog.showModal();
}

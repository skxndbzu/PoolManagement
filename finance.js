const columns = ['order_no', 'paid_at', 'paid_fen', 'refund_fen', 'redemption_id', 'expected_dollars'];
const deliveryColumn = 'card_code';
const sourceNames = {
  REDEMPTIONS: '兑换码', TOPUPS: '在线充值', WALLETS: '用户余额',
  AUDIT: '操作审计', RECENT_USAGE: '近期消费', USAGE: '昨日消费', LIANDONG_ORDERS: '链动订单',
  RANKING_REWARDS: '巅峰排行榜奖励', LIANDONG_DETAILS: '链动发货与退款明细',
};
const ruleNames = {
  UPSTREAM_RATE: '上游计费调整', UPSTREAM_BALANCE: '上游余额差额',
  MANUAL_CREDIT: '管理员手动调整额度 · 请核对增额',
  CARD_QUOTA: '发货面额不符', REFUNDED_CARD: '退款订单的卡已兑换', CARD_MISSING: '兑换码待核实',
  CARD_BINDING_CONFLICT: '发货绑定冲突', ORDER_SOURCE_CONFLICT: '链动付款数据冲突',
  LIANDONG_DELIVERY_CONFLICT: '同一张卡出现在多个链动订单',
  BALANCE_INCREASE: '余额异常上升', ZERO_QUOTA: '多次零扣费', SOURCE_ERROR: '采集异常', ADMIN_OPERATION: '管理员操作',
};
const severityNames = { HIGH: '高风险', REVIEW: '待复核', DATA: '数据异常', INFO: '审计记录' };

let report, selectedDay, poll, cancelLiandong;
let liandongProgress='';
let financeSection='summary'
function showSection(section){
  financeSection=section
  document.querySelectorAll('.finance-view [data-ledger]').forEach(el=>el.hidden=el.dataset.ledger!==section)
  document.querySelectorAll('[data-ledger-tab]').forEach(el=>{
    el.setAttribute('aria-pressed',String(el.dataset.ledgerTab===section))
    el.onclick=()=>showSection(el.dataset.ledgerTab)
  })
}
let onlyOpen = true, page = 1;
let issueKind = 'risk';
let detailTab = 'redemptions', detailPage = 1, onlyUnmatched = false;
let csvDraft = '';
let requestId = 0;

const html = value => String(value ?? '').replace(/[&<>'"]/g, char =>
  ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', "'": '&#039;', '"': '&quot;' })[char]);
const number = value => value == null ? '—' : new Intl.NumberFormat('zh-CN').format(value);
const yuan = value => value == null ? '—' : new Intl.NumberFormat('zh-CN', {
  style: 'currency', currency: 'CNY',
}).format(value / 100);
const amountFormat = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 10 });
const dollars = value => value == null ? '—' : amountFormat.format(value) + ' 刀';
function quota(value, label = '') {
  if (value == null) return '—';
  if (!(report.quotaPerUnit > 0)) return '待同步换算比例';
  return dollars(value / report.quotaPerUnit) + (label ? ' · ' + label : '');
}
const dateTime = value => value ? new Date(value * 1000).toLocaleString('zh-CN', {
  timeZone: 'Asia/Shanghai', hour12: false,
}) : '—';

export async function loadFinance(api) {
  const request = ++requestId;
  const query = new URLSearchParams({ openOnly: String(onlyOpen), page: String(page), issues: issueKind,
    detailPage: String(detailPage), onlyUnmatched: String(onlyUnmatched) });
  if (selectedDay) query.set('day', selectedDay);
  const result = await api('/finance?' + query);
  if (request !== requestId) return;
  report = result;
  return report;
}

export function clearFinance() {
  financeSection='summary';
  cancelLiandong?.();
  liandongProgress='';
  requestId++;
  clearTimeout(poll);
  report = selectedDay = undefined;
  csvDraft = '';
  onlyOpen = true;
  page = 1;
  issueKind = 'risk';
  detailTab = 'redemptions';
  detailPage = 1;
  onlyUnmatched = false;
}

function issueRows(items) {
  return items.map(row => {
    const id = row.channel_id ?? row.user_id;
    const name = row.channel_id != null ? row.channel_name : row.username;
    const subject = id == null ? '—' : `${row.channel_id != null ? '渠道' : '用户'} ${name ? html(name) + ' ' : ''}#${html(id)}`;
    const state = row.resolved_at ? (row.rule === 'BALANCE_INCREASE' ? '已关闭' : '已恢复') : row.acknowledged_at ? '已确认' : '待处理';
    return `<tr><td><strong>${html(ruleNames[row.rule] || row.rule)}</strong><small>${html(severityNames[row.severity])} · ${state}</small></td>
      <td>${subject}</td><td>${html(row.evidence)}</td>
      <td>${dateTime(row.seen_at)}</td><td>${state === '待处理' ? `<button class="text-button" data-finance-ack="${html(row.issue_key)}">确认</button>` : '—'}</td></tr>`;
  }).join('') || '<tr><td colspan="5">没有符合筛选条件的记录。</td></tr>';
}

function detailPager(total, activePage, attribute, size) {
  return `<div class="finance-pager"><span>${number(total)} 条</span>
    <button type="button" class="secondary-button small" ${attribute}="${activePage - 1}" ${activePage === 1 ? 'disabled' : ''}>上一页</button>
    <button type="button" class="secondary-button small" ${attribute}="${activePage + 1}" ${activePage * size >= total ? 'disabled' : ''}>下一页</button>
  </div>`;
}

function redemptionTable(data, ready) {
  const rows = data.redemptionDetails.map(row => {
    const status = !row.order_no ? '待匹配' : row.refund_fen > 0 ? '订单有退款' : row.expected_quota > 0 && row.expected_quota !== row.quota ? '面额不符' : '已匹配';
    return `<tr><td>${dateTime(row.redeemed_at)}</td><td>#${html(row.user_id)}</td><td>#${html(row.redemption_id)}</td>
      <td><strong>${quota(row.quota)}</strong></td>
      <td>${quota(row.wallet_quota)}${row.wallet_observed_at ? `<small>${dateTime(row.wallet_observed_at)}</small>` : ''}</td>
      <td><strong>${status}</strong>${row.order_no ? `<small>${html(row.order_no)}</small>` : ''}</td></tr>`;
  }).join('');
  const empty = ready ? '所选日期没有符合筛选条件的兑换。' : '等待同步 New API 兑换记录。';
  return `<div class="table-wrap"><table class="finance-data-table"><thead><tr><th>兑换时间</th><th>用户 ID</th><th>兑换码 ID</th>
    <th>兑换额度</th><th>最近钱包余额</th><th>链动订单</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="6">${empty}</td></tr>`}</tbody></table></div>
    ${detailPager(onlyUnmatched ? data.redemptions.unmatched : data.redemptions.codes, detailPage, 'data-finance-detail-page', 25)}`;
}

function orderTable(data, redemptionReady) {
  const rows = data.saleDetails.map(row => `<tr><td>${html(row.order_no)}</td><td>${dateTime(row.paid_at)}</td>
    <td>${yuan(row.paid_fen)}</td><td>${yuan(row.refund_fen)}</td><td>${number(row.cards)}</td>
    <td>${redemptionReady ? number(row.redeemed) : '待同步'}</td><td>${row.cards ? (redemptionReady ? number(row.missing) : '待同步') : '待绑定'}</td></tr>`).join('');
  return `<div class="table-wrap"><table class="finance-data-table"><thead><tr><th>链动订单号</th><th>付款时间</th><th>实收</th><th>累计退款</th><th>绑定卡数</th><th>已兑换</th><th>未找到卡</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="7">${data.liandongCoveredDay ? '所选日期暂无已付款订单。' : '等待同步所选日期的链动订单。'}</td></tr>`}</tbody></table></div>
    ${detailPager(data.sales.orders, detailPage, 'data-finance-detail-page', 25)}`;
}

function channelModelTable(data) {
  const upstreams = new Map(data.upstreams.map(row => [row.id, row]));
  const rows = data.channelModels.map(row => {
    const perMillion = row.tokens > 0 ? (Number(row.user_quota) + Number(row.probe_quota)) * 1e6 / row.tokens : null;
    const upstream = upstreams.get(row.channel_id);
    const ratio = upstream?.model_multipliers?.[row.model];
    const pricing = upstream?.pricing?.[row.model];
    let billing = '待上游提供';
    if (Number.isFinite(ratio)) billing = `实扣 / 标准费用 ${number(ratio)} 倍`;
    else if (pricing?.billing_expr) billing = `<details><summary>分段计费表达式</summary>${html(pricing.billing_expr)}</details>`;
    else if (pricing?.quota_type === 1) billing = `每次 ${dollars(pricing.model_price)}`;
    else if (Number.isFinite(pricing?.model_ratio)) billing = `模型倍率 ${number(pricing.model_ratio)}，输出倍率 ${number(pricing.completion_ratio)}`;
    if (data.freeChannels.includes(row.channel_id)) billing = '上游免费 · 0 刀';
    return `<tr><td>#${number(row.channel_id)}</td><td>${html(row.model || '未记录')}</td>
      <td>${number(row.requests)}</td><td>${quota(row.user_quota)}</td><td>${quota(row.probe_quota)}</td>
      <td>${quota(perMillion)}</td><td>${billing}</td></tr>`;
  }).join('');
  return `<div class="table-wrap"><table class="finance-data-table"><thead><tr><th>渠道 ID</th><th>模型</th>
    <th>请求数</th><th>用户消费</th><th>检测日志额度</th><th>每百万 Token 平均站内计费</th><th>上游模型倍率或计费规则</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="7">${html(data.usage.problem || '该账日暂无渠道流水')}</td></tr>`}</tbody></table></div>
    ${detailPager(data.channelModelCount, detailPage, 'data-finance-detail-page', 25)}`;
}

function marginPanel(data) {
  const m = data.margin;
  const channelNames = financeChannelNames(data);
  const channelOptions = [...channelNames.entries()].sort((a,b) =>
    a[1].localeCompare(b[1], 'zh-CN') || a[0].localeCompare(b[0], 'zh-CN', {numeric:true}));
  const channelLabel = id => `${channelNames.get(String(id)) || `渠道 #${id}`} · #${id}`;
  const revenue = data.usage.consumption_count != null && data.quotaPerUnit > 0
    ? Number(m.user_quota) / data.quotaPerUnit : null;
  const feeRate = data.liandongFeePercent / 100;
  const fee = revenue == null ? null : revenue * feeRate;
  const complete = fee != null && revenue != null && m.total_groups > 0 && m.priced_groups === m.total_groups && !data.usage.problem;
  const pricedRevenue = data.quotaPerUnit > 0 && m.priced_groups > 0
    ? Number(m.priced_user_quota) / data.quotaPerUnit : null;
  const money = value => new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY',
    maximumFractionDigits: 4 }).format(value);
  return `<section data-ledger="cost" class="panel finance-panel"><h3>当日预估毛利</h3>
    <p>${complete ? money(revenue - m.estimated_cost - fee) : '待核算'} · 已定价 ${number(m.priced_groups)} / ${number(m.total_groups)} 个渠道模型</p>
    <p>对外消费收入 ${revenue == null ? '待核算' : money(revenue)} · 站内 1 刀折合 1 元</p>
    ${revenue != null ? `<p>minghe 自用 ${(m.self_quota / data.quotaPerUnit).toLocaleString('zh-CN', { maximumFractionDigits: 4 })} 刀，已从收入剔除。</p>` : ''}
    ${m.priced_groups < m.total_groups && pricedRevenue != null && !data.usage.problem ? `<p>已定价部分预估毛利 ${money(pricedRevenue - m.estimated_cost - pricedRevenue * feeRate)}（已扣预估手续费 ${money(pricedRevenue * feeRate)}），对应对外消费收入 ${money(pricedRevenue)}。</p>` : ''}
    ${m.priced_groups ? `<p>已定价部分的上游成本 ${money(m.estimated_cost)}，其中 minghe 自用 ${money(m.estimated_self_cost)}，渠道检测 ${money(m.estimated_probe_cost)}。</p>` : ''}
    <p>预估链动手续费 ${fee == null ? '待核算' : money(fee)} · 对外消费收入 × ${html(data.liandongFeePercent)}%</p>
    <details><summary>渠道计费方式</summary><form id="finance-policy">
      <label>渠道<select name="channelId" required><option value="">请选择渠道</option>${channelOptions.map(([id,name]) => `<option value="${html(id)}">${html(name)} · #${html(id)}</option>`).join('')}</select></label>
      <label>计费方式 <select name="mode"><option value="priced">按采购价计费</option><option value="free">上游免费（全部模型 0 刀）</option></select></label>
      <label>实付 1 元到账的上游额度（刀）<input name="unitsPerYuan" type="number" min="0.00000001" max="999999999999.99999999" step="0.00000001" value="1" required></label>
      <label>生效账日 <input name="effectiveDate" type="date" value="${html(data.day)}" required></label>
      <label class="remember"><input name="excludedFromProfit" type="checkbox">排除毛利统计（收入与成本一并排除）</label>
      <button type="submit" class="primary-button small">保存计费方式</button>
    </form>
    ${data.channelPolicies.map(p => `<p>${html(channelLabel(p.channel_id))} · ${p.excluded_from_profit ? '已排除毛利统计' : p.free ? '上游免费' : '实付 1 元到账 ' + html(p.units_per_yuan) + ' 刀'} · ${html(p.effective_date)} 起</p>`).join('')}
    </details>
    <details><summary>配置估算单价</summary><form id="finance-rate">
      <label>渠道 ID <input name="channelId" type="number" min="1" required></label>
      <label>模型 <input name="model" maxlength="512" required></label>
      <label>生效账日 <input name="effectiveDate" type="date" value="${html(data.day)}" required></label>
      <label>每百万输入及输出 Token 的平均采购价（元）<input name="costPerMillionTokens" type="number" min="0" step="0.00000001" required></label>
      <button type="submit" class="primary-button small">保存单价</button>
    </form></details></section>`;
}

function financeChannelNames(data) {
  const names = new Map();
  for (const row of data.financeChannels || []) names.set(String(row.channel_id), row.channel_name);
  for (const row of data.upstreams || []) {
    if (row.id != null && row.name && !names.has(String(row.id))) names.set(String(row.id), row.name);
  }
  for (const row of data.channelDailyUsage || []) {
    if (!names.has(String(row.channel_id))) names.set(String(row.channel_id), `渠道 #${row.channel_id}`);
  }
  for (const policy of data.channelPolicies || []) {
    if (!names.has(String(policy.channel_id))) names.set(String(policy.channel_id), `渠道 #${policy.channel_id}`);
  }
  for (const alert of data.balanceAlerts || []) {
    if (!names.has(String(alert.channel_id))) names.set(String(alert.channel_id), `渠道 #${alert.channel_id}`);
  }
  return names;
}

function balanceAlertPanel(data) {
  const channelNames = financeChannelNames(data);
  const channelOptions = [...channelNames.entries()].sort((a,b) =>
    a[1].localeCompare(b[1], 'zh-CN') || a[0].localeCompare(b[0], 'zh-CN', {numeric:true}));
  const rules = data.balanceAlerts || [];
  const settings = data.balanceAlertSettings || {startTime:'00:00',endTime:'23:59',repeatMinutes:1440};
  const transport = data.balanceAlertTransport || {};
  const configured = !!transport.emailReady && !!transport.workerEnabled;
  const ruleRows = rules.map(rule => {
    const state = !rule.enabled ? '已暂停' : rule.below_threshold ? '低于阈值' : '监控中';
    const stateClass = !rule.enabled ? 'muted' : rule.below_threshold ? 'warning' : 'ready';
    return `<article class="finance-balance-rule">
      <div class="finance-balance-rule-main"><strong>${html(channelNames.get(String(rule.channel_id)) || `渠道 #${rule.channel_id}`)}</strong>
        <span class="finance-status ${stateClass}">${state}</span>
        <small>低于 ${dollars(rule.threshold)} 时通知 ${html(rule.recipient || '未填写邮箱')}</small></div>
      <div class="finance-balance-rule-meta"><span>最近余额 ${dollars(rule.last_balance)}</span>
        <small>${rule.last_observed_at ? '采集于 ' + dateTime(rule.last_observed_at) : '等待首次余额采集'}${rule.last_notified_at ? ' · 上次邮件 ' + dateTime(rule.last_notified_at) : ''}</small></div>
      <button type="button" class="secondary-button small" data-edit-balance-alert="${html(rule.channel_id)}">编辑</button>
    </article>`;
  }).join('');
  return `<section data-ledger="upstream" class="panel finance-panel finance-balance-alert-panel">
    <div class="panel-heading finance-heading"><div><h3>渠道余额告警</h3>
      <p>余额首次低于阈值时发送邮件，恢复后再次跌破会重新提醒。</p></div>
      <span class="finance-status ${configured ? 'ready' : 'muted'}">${configured ? '邮件服务已就绪' : '邮件服务未就绪'}</span>
    </div>
    ${!configured ? '<p class="finance-inline-note">请先在系统设置中配置并启用 SMTP 邮件服务，余额告警才会投递。</p>' : ''}
    <form id="finance-balance-alert" class="finance-balance-alert-form">
      <label>监控渠道<select name="channelId" required><option value="">选择渠道</option>${channelOptions.map(([id,name]) => `<option value="${html(id)}">${html(name)} · #${html(id)}</option>`).join('')}</select></label>
      <label>余额低于（刀）<input name="threshold" type="number" min="0" max="9999999999999999" step="0.00000001" placeholder="例如 20" required></label>
      <label>通知邮箱<input name="recipient" type="email" maxlength="320" placeholder="name@example.com" autocomplete="email" required></label>
      <label class="remember finance-balance-enabled"><input name="enabled" type="checkbox" checked>启用告警</label>
      <button type="submit" class="primary-button small">保存告警</button>
    </form>
    <form id="finance-balance-alert-settings" class="finance-balance-global-form">
      <div><strong>全局发送时段</strong><small>按北京时间生效。时段外的告警会等到时段内发送。</small></div>
      <label>开始时间<input name="startTime" type="time" value="${html(settings.startTime)}" required></label>
      <label>结束时间<input name="endTime" type="time" value="${html(settings.endTime)}" required></label>
      <label>重复提醒间隔<select name="repeatMinutes">${[[60,'每 1 小时'],[180,'每 3 小时'],[360,'每 6 小时'],[720,'每 12 小时'],[1440,'每天'],[2880,'每 2 天'],[10080,'每周']].map(([value,label]) => `<option value="${value}" ${Number(settings.repeatMinutes)===value?'selected':''}>${label}</option>`).join('')}</select></label>
      <button type="submit" class="secondary-button small">保存全局设置</button>
    </form>
    <p class="finance-inline-note">开始时间和结束时间相同时表示全天发送。渠道余额恢复到阈值以上后，重新跌破会立即开启下一轮提醒。</p>
    <p class="finance-inline-note">仅当上游返回账户钱包余额时触发。密钥余量不会作为账户余额判断。</p>
    <div class="finance-balance-rules">${ruleRows || '<p class="muted">还没有设置渠道余额告警。</p>'}</div>
  </section>`;
}

function upstreamPanel(data) {
  const groups = new Map();
  const usage = new Map(data.channelDailyUsage.map(row => [row.channel_id,row]));
  for (const row of data.upstreams) {
    if (row.ignored) continue;
    const key = row.site_id || row.id;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(row);
  }
  const rows = [...groups.values()].map(members => {
    const leader = members.find(row => row.site_leader) || members[0];
    const free = members.every(row => data.freeChannels.includes(row.id));
    const user = members.reduce((sum,row) => sum + Number(usage.get(row.id)?.user_quota || 0), 0);
    const probe = members.reduce((sum,row) => sum + Number(usage.get(row.id)?.probe_quota || 0), 0);
    const details = members.map(row => {
      const note = data.freeChannels.includes(row.id) ? '免费试用 · 成本 0 刀' :
        [row.effective_multiplier != null ? number(row.effective_multiplier) + ' 倍' : '',
         row.limit_remaining != null ? '密钥余量 ' + dollars(row.limit_remaining) : '',
         row.problem || ''].filter(Boolean).join(' · ');
      return `<div>#${number(row.id)} ${html(row.name || row.provider)} <small>${html(note)}</small>
        ${row.available_models ? `<details><summary>${number(row.available_models.length)} 个可用模型</summary>${row.available_models.map(html).join('、')}</details>` : ''}</div>`;
    }).join('');
    return `<tr><td>${html(leader.site || leader.provider)}<small>${number(members.length)} 个渠道</small></td>
      <td>${details}</td><td>${free ? '免费' : dollars(leader.site_leader ? leader.site_balance : leader.balance)}</td>
      <td>${free ? dollars(0) : dollars(leader.site_leader ? leader.site_cost : leader.key_cost)}
      ${!free && leader.site_cost != null && !leader.cost_complete ? '<small>部分密钥已采集</small>' : ''}</td>
      <td>${data.usage.consumption_count == null ? '—' : quota(user)}</td><td>${data.usage.consumption_count == null ? '—' : quota(probe)}</td>
      <td>${dateTime(leader.checked_at)}</td></tr>`;
  }).join('');
  return `<section data-ledger="upstream" class="panel finance-panel"><h3>按上游对账</h3><p>同一上游的钱包余额取最近一次有效读数，累计消费按密钥去重。</p>
    <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>上游</th><th>渠道与分组</th><th>钱包余额</th>
    <th>密钥累计消费</th><th>当日用户消费</th><th>当日检测额度</th><th>采集时间</th></tr></thead>
    <tbody>${rows || '<tr><td colspan="7">该账日暂无上游快照。</td></tr>'}</tbody></table></div></section>`;
}

function userUsageTable(data) {
  const rows = data.userUsage.map(row => `<tr><td>#${number(row.user_id)}</td><td>${number(row.requests)}</td>
    <td>${quota(row.quota)}</td><td>${number(row.tokens)}</td></tr>`).join('');
  const empty = data.usage.problem || '该账日暂无用户消费明细';
  return `<div class="table-wrap"><table class="finance-data-table"><thead><tr><th>用户 ID</th>
    <th>请求次数</th><th>消费额度</th><th>Tokens</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="4">${html(empty)}</td></tr>`}</tbody></table></div>
    ${detailPager(data.usageUsers, detailPage, 'data-finance-detail-page', 25)}`;
}

function liandongTable(data) {
  const rows = data.liandongOrders.map(row => `<tr><td>${html(row.order_no)}</td><td>${dateTime(row.created_at)}</td>
    <td>${dateTime(row.paid_at)}</td><td>${yuan(row.amount_fen)}</td>
    <td>${row.upstream_status === 1 ? '已付款' : '待核对（状态 ' + number(row.upstream_status) + '）'}</td></tr>`).join('');
  const state = data.liandongState;
  const empty = !data.liandongConfigured ? '链动连接尚未配置。' : state.problem || '所选日期暂无同步订单。';
  return `<p class="muted finance-note">${state.successful_at ? '最近成功同步 ' + dateTime(state.successful_at) : '等待首次同步'}。有付款时间的订单按付款日展示。</p>
    <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>商家订单号</th><th>创建时间</th><th>付款时间</th><th>订单金额</th><th>状态</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="5">${html(empty)}</td></tr>`}</tbody></table></div>
    ${detailPager(data.liandongTotals.orders, detailPage, 'data-finance-detail-page', 25)}`;
}

function rankingRewardTable(data, status, problem) {
  const rows = data.rankingRewardDetails.map(row => `<tr><td>${html(data.day)}</td><td>${number(row.position)}</td>
    <td>#${html(row.user_id)}</td><td>${dateTime(row.awarded_at)}</td><td>${quota(row.awarded_quota)}</td></tr>`).join('');
  return `${rows && problem ? `<p class="finance-note muted">${html(problem)}，当前显示上次同步的记录。</p>` : ''}
    <div class="table-wrap"><table class="finance-data-table"><thead><tr>
    <th>榜单日期</th><th>名次</th><th>用户 ID</th><th>到账时间</th><th>实发额度</th></tr></thead>
    <tbody>${rows || `<tr><td colspan="5">${html(status)}</td></tr>`}</tbody></table></div>`;
}

function reviewPanel(data, usageProblem, rankingProblem, detailProblem) {
  const { review, reviewFindings, redemptions, sales, cards, usage } = data;
  const completeOrderRows = sales.bound_orders === sales.orders && data.unmappedDeliveries === 0;
  const ready = !!review.redemptions_ready;
  const orderStatus = !data.liandongConfigured ? '等待商家授权'
    : !data.liandongConnected ? '等待订单同步'
    : !data.liandongCoveredDay && !sales.orders ? '等待所选日期数据'
    : !sales.orders ? '当日暂无已付款订单' : !ready ? '等待兑换数据'
    : completeOrderRows && cards.missing === 0 ? '已检查订单' : '已检查可匹配的订单';
  const hasData = review.checked_at || sales.orders || redemptions.codes;
  const incomplete = !ready || review.wallet_count == null || !review.topups_ready
    || (data.rankingRewardsConfigured && rankingProblem)
    || usage.consumption_count == null || !data.liandongConnected || !data.liandongCoveredDay
    || !completeOrderRows || sales.known_refunds < sales.orders || !!detailProblem;
  return `<section data-ledger="review" class="panel finance-panel">
    <div class="panel-heading finance-heading"><div><h3>每日自动审核</h3><p>${review.checked_at ? '最近审核 ' + dateTime(review.checked_at) : '所选日期暂无自动审核记录'}</p></div>
      <strong class="finance-review-status">${hasData ? (incomplete ? '部分数据待补' : '审核已运行') : '等待审核'}</strong>
    </div>
    <dl class="finance-totals finance-review-totals">
      <div><dt>链动商家连接</dt><dd>${data.liandongConnected ? '已连接' : data.liandongConfigured ? '待同步' : '未授权'}</dd><small>${html(data.liandongState.problem || (data.liandongState.successful_at ? '最近同步 ' + dateTime(data.liandongState.successful_at) : '登录链动后同步所选账日'))}</small></div>
      <div><dt>订单检查</dt><dd>${orderStatus}</dd><small>${html(sales.orders ? '已入账 ' + number(sales.orders) + ' 笔 · ' + number(sales.orders - sales.bound_orders) + ' 笔待关联发货卡' : '收到订单和发货信息后检查匹配与退款')}${detailProblem ? `<br>${html(detailProblem)}` : ''}</small></div>
      <div><dt>用户余额检查</dt><dd>${review.wallet_count != null ? number(review.wallet_count) + ' 个账户' : '等待余额快照'}</dd><small>${html(rankingProblem && data.rankingRewardsConfigured ? rankingProblem : ready && review.topups_ready
        ? '已读取充值和兑换' + (data.rankingRewardsConfigured ? '，余额核查计入实发奖励' : '') : '需要充值、兑换和余额数据')}</small></div>
      <div><dt>消费检查</dt><dd>${usage.consumption_count != null ? number(usage.consumption_count) + ' 条日志' : usageProblem ? '暂不可用' : '待统计'}</dd><small>${html(usageProblem || '按日志检查重复零扣费')}</small></div>
    </dl>
    <p class="finance-note muted">所选日期新发现 ${number(reviewFindings.order_findings)} 条订单线索，涉及 ${number(reviewFindings.flagged_users)} 位用户的风险线索。<button type="button" class="text-button" id="finance-show-findings">查看账务异常</button></p>
  </section>`;
}

export function financeView() {
  if (!report) return '<div class="view-body"><p role="status">正在读取对账记录…</p></div>';
  const { sources, sales, cards, redemptions, usage, issues, rankingRewards } = report;
  const redemption = sources.find(source => source.dataset === 'REDEMPTIONS');
  const recentUsage = sources.find(source => source.dataset === 'RECENT_USAGE');
  const redemptionReady = !!redemption?.successful_at;
  const redemptionStale = redemptionReady && (redemption.problem || Date.now() / 1000 - redemption.successful_at > 900);
  const usageProblem = usage.problem || recentUsage?.problem;
  const rankingSource = sources.find(source => source.dataset === 'RANKING_REWARDS');
  const rankingProblem = !report.rankingRewardsConfigured ? '排行榜奖励来源未配置'
    : rankingSource?.problem || (!rankingSource?.successful_at ? '等待首次同步排行榜奖励' : '');
  const rankingStatus = rankingProblem || '所选榜单日期暂无奖励记录';
  const detailProblem = sources.find(source => source.dataset === 'LIANDONG_DETAILS')?.problem;
  const liandongStatus = report.liandongState.problem || (!report.liandongConfigured
    ? '等待链动登录授权' : report.liandongConnected ? '' : '等待订单同步');
  const hasSales = sales.orders > 0 || report.liandongCoveredDay;
  const missingRefunds = sales.orders - sales.known_refunds;
  const refundNote = missingRefunds ? `${number(missingRefunds)} 笔退款信息待核实` : '已核对全部订单退款';
  const yesterday = new Date(Date.parse(report.today + 'T00:00:00Z') - 86400000).toISOString().slice(0, 10);
  const sourceRows = Object.entries(sourceNames).map(([id, name]) => {
    const source = sources.find(item => item.dataset === id);
    const stale = source?.successful_at && id !== 'USAGE' && Date.now() / 1000 - source.successful_at > 900;
    const status = id === 'RANKING_REWARDS' && rankingProblem ? rankingProblem : source?.problem
      || (stale ? '同步滞后' : source?.successful_at ? '已读取' : '等待同步');
    return `<tr><td>${name}</td><td>${dateTime(source?.successful_at)}</td><td>${html(status)}</td></tr>`;
  }).join('');
  return `<div class="view-body finance-view">
    <div class="page-intro"><div><h2>每日对账</h2><p class="muted">链动售卡 · New API 兑换 · 北京时间</p></div>
      <div class="toolbar-actions">
        ${!report.liandongConnected ? '<button type="button" class="secondary-button" data-finance-connect-open>连接链动</button>' : ''}
        <button type="button" id="finance-refresh" class="secondary-button">刷新页面</button>
        <button type="button" id="finance-sync" class="primary-button small" ${report.running || !report.configured ? 'disabled' : ''}>${report.running ? '正在同步…' : '立即同步'}</button>
      </div>
    </div>
    <div class="ledger-tabs">${Object.entries({summary:'收支概览',cost:'利润与成本',upstream:'上游与预警',detail:'订单与兑换',review:'异常与审计',source:'数据与授权'}).map(([key,label])=>`<button type="button" data-ledger-tab="${key}">${label}</button>`).join('')}</div>
    <section data-ledger="summary" class="panel finance-panel">
      <div class="panel-heading finance-heading"><div><h3>${html(report.day)} 对账概览</h3>
        <p>${redemptionReady ? `New API 兑换最近同步于 ${dateTime(redemption.successful_at)}${redemptionStale ? ' · 数据待更新' : ''}` : '等待 New API 兑换数据'}</p>
      </div><div class="finance-controls">
        <button type="button" class="secondary-button small" data-finance-day="${html(report.today)}" aria-pressed="${report.day === report.today}">今天</button>
        <button type="button" class="secondary-button small" data-finance-day="${html(yesterday)}" aria-pressed="${report.day === yesterday}">昨天</button>
        <input type="date" id="finance-day" aria-label="对账日期" max="${html(report.today)}" value="${html(report.day)}">
      </div></div>
      <div class="ledger-title"><h4>链动订单 · 人民币</h4>
        <button class="text-button" data-finance-detail="liandong">${report.liandongConnected ? '已连接' : report.liandongConfigured ? '待同步' : '未授权'} · 同步记录</button>
      </div>
      <dl class="finance-totals cash-totals">
        <div><dt>订单净收款</dt><dd>${hasSales ? yuan(sales.net_fen) : '—'}</dd>
          <small>${hasSales ? refundNote + ' · 手续费 ' + yuan(sales.fee_fen) : '等待所选日期数据'}</small></div>
        <div><dt>订单收款</dt><dd>${hasSales ? yuan(sales.paid_fen) : '—'}</dd>
          <button class="text-button" data-finance-detail="orders">${number(sales.orders)} 笔已入账订单</button></div>
        <div><dt>已核实退款</dt><dd>${hasSales && !sales.orders ? yuan(0) : yuan(sales.refund_fen)}</dd>
          <small>${sales.orders ? `已核对 ${sales.known_refunds} / ${sales.orders} 笔` : '暂无退款记录'}</small></div>
        <div><dt>待处理风险 · 全部日期</dt><dd>${number(report.pendingRisks)}</dd>
          <button class="text-button" id="finance-pending">查看待处理</button></div>
      </dl>
      <details><summary>链动手续费 · ${html(report.liandongFeePercent)}%</summary>
        <p>当日已入账订单手续费 ${hasSales ? yuan(sales.fee_fen) : '待同步'}。按每笔订单支付金额计费，四舍五入到分。退款按原订单手续费核算。</p>
        <form id="liandong-fee"><label>手续费率（%）<input name="percent" type="number" min="0" max="100" step="0.0001" value="${html(report.liandongFeePercent)}" required></label>
          <label>生效账日 <input name="effectiveDate" type="date" value="${html(report.day)}" required></label>
          <button class="primary-button small" type="submit">保存手续费率</button></form></details>
      ${liandongStatus ? `<p class="inline-warning">${html(liandongStatus)}</p>` : ''}
      <div class="ledger-title"><h4>New API · 站内额度</h4></div>
      <dl class="finance-totals">
        <div><dt>New API 兑换面额</dt><dd>${redemptionReady ? quota(redemptions.quota) : '—'}</dd>
          <small>${redemptionReady ? `${number(redemptions.codes)} 张卡 · ${number(redemptions.users)} 个用户` : '等待兑换记录'}</small></div>
        <div><dt>已匹配订单的兑换卡</dt><dd>${redemptionReady ? number(redemptions.codes - redemptions.unmatched) + ' / ' + number(redemptions.codes) : '—'}</dd>
          ${redemptionReady ? `<button class="text-button" data-finance-detail="redemptions" data-unmatched>${number(redemptions.unmatched)} 张待匹配</button>` : '<small>等待兑换记录</small>'}</div>
        <div><dt>巅峰排行榜实发奖励</dt><dd>${rankingRewards.records ? quota(rankingRewards.quota) : '—'}</dd>
          <small>${rankingRewards.records ? number(rankingRewards.users) + ' 位获奖用户' : html(rankingStatus)}</small>
          ${rankingRewards.records ? '<button type="button" class="text-button" data-finance-detail="ranking">查看奖励明细</button>' : ''}</div>
        <div><dt>消费日志额度</dt><dd>${usage.wallet_quota != null ? quota(usage.wallet_quota, '钱包额度') : usageProblem ? '暂不可用' : '待同步'}</dd>
          <small>${usage.wallet_quota != null ? `${quota(usage.subscription_quota, '套餐')} · ${quota(usage.unclassified_quota, '未分类')}` : html(usageProblem || '等待读取用量')}</small></div>
      </dl>
      ${report.quotaPerUnit > 0 ? `<p class="muted finance-note">站内额度以刀显示，1 刀折算 1 元收入。链动实收按订单人民币金额统计。</p>` : ''}
      ${usage.wallet_quota != null ? `<p class="muted finance-note">消费汇总更新于 ${dateTime(usage.checked_at)} · ${number(usage.consumption_count)} 条日志</p>` : ''}
    </section>
    ${marginPanel(report)}
    ${balanceAlertPanel(report)}
    ${upstreamPanel(report)}
    ${reviewPanel(report, usageProblem, rankingProblem, detailProblem)}
    <section class="panel finance-panel" id="finance-details" data-ledger="detail">
      <div class="panel-heading finance-heading"><div><h3>对账明细</h3><p>兑换按兑换时间，订单按付款时间。钱包余额显示最近一次快照。</p></div>
        <div class="finance-controls" role="group" aria-label="明细类型">
          <button type="button" class="secondary-button small" data-finance-detail="models" aria-pressed="${detailTab === 'models'}">渠道与模型</button>
          <button type="button" class="secondary-button small" data-finance-detail="users" aria-pressed="${detailTab === 'users'}">用户消费</button>
          <button type="button" class="secondary-button small" data-finance-detail="redemptions" aria-pressed="${detailTab === 'redemptions'}">兑换明细</button>
          <button type="button" class="secondary-button small" data-finance-detail="orders" aria-pressed="${detailTab === 'orders'}">链动订单</button>
          <button type="button" class="secondary-button small" data-finance-detail="liandong" aria-pressed="${detailTab === 'liandong'}">链动同步</button>
          <button type="button" class="secondary-button small" data-finance-detail="ranking" aria-pressed="${detailTab === 'ranking'}">榜单奖励</button>
        </div>
      </div>
      ${detailTab === 'redemptions' ? `<label class="finance-filter"><input type="checkbox" id="finance-unmatched" ${onlyUnmatched ? 'checked' : ''}> 仅待匹配</label>${redemptionTable(report, redemptionReady)}`
        : detailTab === 'models' ? channelModelTable(report)
        : detailTab === 'users' ? userUsageTable(report)
        : detailTab === 'ranking' ? rankingRewardTable(report, rankingStatus, rankingProblem)
          : detailTab === 'liandong' ? liandongTable(report) : orderTable(report, redemptionReady)}
    </section>
    <section class="panel finance-panel" id="finance-findings" data-ledger="review">
      <div class="panel-heading finance-heading"><div><h3>异常与审计</h3><p>跨日期显示，按最近发现时间排序。</p></div>
        <div class="finance-controls">
          <button type="button" class="secondary-button small" data-finance-issue="risk" aria-pressed="${issueKind === 'risk'}">账务异常</button>
          <button type="button" class="secondary-button small" data-finance-issue="audit" aria-pressed="${issueKind === 'audit'}">管理员审计</button>
          <button type="button" class="secondary-button small" data-finance-issue="all" aria-pressed="${issueKind === 'all'}">全部记录</button>
          <label><input type="checkbox" id="finance-open" ${onlyOpen ? 'checked' : ''}> 仅待处理</label>
        </div>
      </div>
      <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>类型</th><th>关联对象</th><th>证据</th><th>最近发现</th><th>处理</th></tr></thead>
        <tbody>${issueRows(issues)}</tbody></table></div>
      ${detailPager(report.issueTotal, page, 'data-finance-page', 30)}
    </section>
    <details class="panel finance-panel" data-preserve="finance-source" data-ledger="source"><summary>数据来源</summary><p class="muted">
      ${report.configured ? (report.automatic ? 'New API 自动同步已开启。' : 'New API 可手动同步。') : '等待在系统设置中配置 New API 连接。'}
      链动已付款订单同步后直接计入对账。<a href="https://wzyp.cn/merchant/order/list" rel="noopener noreferrer" target="_blank">打开链动商家订单</a></p>
      <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>来源</th><th>最近成功</th><th>状态</th></tr></thead>
        <tbody>${sourceRows}</tbody></table></div></details>
    <details class="panel finance-panel" id="finance-connect-section" data-ledger="source" data-preserve="finance-liandong"><summary>链动商家授权</summary>
      <p>首次使用，先在浏览器启用 Tampermonkey 或 Violentmonkey，再<a href="/liandong-connect.user.js" target="_blank" rel="noopener">安装或更新链动对账助手 1.1</a>。</p>
      <p>选定账日为北京时间 ${html(report.day)}。自动对账滚动复核最近若干天，需保持塔台和链动窗口打开。</p>
      <label>同步范围 <select id="liandong-days"><option value="1">1 天</option><option value="3">3 天</option><option value="7" selected>7 天</option><option value="14">14 天</option><option value="30">30 天</option></select></label>
      <label><input type="checkbox" id="liandong-auto" ${report.day===report.today?'checked':''}> 每 15 分钟自动复核（截至今天）</label>
      <button type="button" class="primary-button small" id="finance-liandong-connect">登录链动并授权同步</button>
      <button type="button" class="secondary-button small" id="liandong-stop" ${cancelLiandong?'':'hidden'}>停止同步</button>
      <p id="liandong-progress" role="status">${html(liandongProgress || (report.browserStatement ? '最近同步 '+dateTime(report.browserStatement.checked_at)+' · '+number(report.browserStatement.order_count)+' 笔订单' : '等待授权'))}</p>
    </details>
    <details class="panel finance-panel" id="finance-import-section" data-ledger="source" data-preserve="finance-import"><summary>历史订单补录（CSV）</summary>
      <form id="finance-import"><p class="muted">每行填一张卡。金额填人民币分，付款时间带时区。填写 New API 兑换码 ID 或发货卡密，二选一。卡密会在浏览器转成指纹后用于匹配。只导入订单时，发货字段留空。</p>
        <button type="button" id="finance-template" class="text-button">下载 CSV 模板</button>
        <label class="setting-label" for="finance-file">读取本地 CSV<input id="finance-file" type="file" accept=".csv,text/csv"></label>
        <label class="setting-label" for="finance-csv">CSV 内容<textarea id="finance-csv" rows="6" spellcheck="false" maxlength="2000000" required>${html(csvDraft)}</textarea></label>
        <button type="submit" class="primary-button small">导入并匹配</button>
      </form></details>
  </div>`;
}

async function parseCsv(value) {
  const lines = value.replace(/^\uFEFF/, '').trim().split(/\r?\n/).filter(line => line.trim());
  const fields = line => line.split(',').map(part => part.trim().replace(/^"([^"]*)"$/, '$1'));
  const heading = fields(lines.shift() || '');
  const legacy = heading[5] === 'expected_quota';
  if (legacy) heading[5] = columns[5];
  const includesCode = heading.join(',') === [...columns, deliveryColumn].join(',');
  if (!includesCode && heading.join(',') !== columns.join(',')) throw new Error('CSV 表头不匹配，请下载模板。');
  if (!lines.length || lines.length > 5000) throw new Error('每次导入 1–5000 行。');
  return Promise.all(lines.map(async (line, index) => {
    const parts = fields(line);
    if (parts.length !== heading.length) throw new Error(`第 ${index + 2} 行列数与表头不一致。`);
    const [orderNo, paidAt, paid, refunded, id, quota, code] = parts;
    if (![paid, refunded].every(part => /^\d+$/.test(part) && Number.isSafeInteger(Number(part)))
      || (id && (!/^\d+$/.test(id) || !Number.isSafeInteger(Number(id))))
      || (quota && !(legacy ? /^\d+$/ : /^\d+(\.\d{1,10})?$/).test(quota)))
      throw new Error(`第 ${index + 2} 行金额、ID 或额度格式有误。`);
    let expectedQuota = null;
    if (quota) {
      if (!legacy && !(report.quotaPerUnit > 0)) throw new Error('请先同步站内额度换算比例。');
      const [whole, fraction = ''] = quota.split('.');
      const [rateWhole, rateFraction = ''] = String(legacy ? 1 : report.quotaPerUnit).split('.');
      const scaled = BigInt(whole + fraction) * BigInt(rateWhole + rateFraction);
      const divisor = 10n ** BigInt(fraction.length + rateFraction.length);
      if (scaled % divisor || scaled / divisor > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error(`第 ${index + 2} 行兑换额度超出可记录精度或范围。`);
      expectedQuota = Number(scaled / divisor);
    }
    const row = { orderNo, paidAt, paidFen: Number(paid), refundFen: Number(refunded),
      redemptionId: id ? Number(id) : null, expectedQuota };
    if (code) {
      if (id || !/^[a-f0-9]{32}$/.test(code)) throw new Error(`第 ${index + 2} 行请单独填写 32 位 New API 发货卡密。`);
      if (!globalThis.crypto?.subtle) throw new Error('请通过 HTTPS 打开塔台，以便在浏览器生成卡密指纹。');
      const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(code));
      row.codeFingerprint = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
    }
    return row;
  }));
}

export function bindFinanceEvents({ api, perform, render, notice }) {
  if (!document.querySelector('.finance-view')) return;
  showSection(financeSection);
  const refresh = async () => {
    await loadFinance(api);
    if (document.querySelector('.finance-view')) render();
  };
  document.querySelector('#finance-refresh').onclick = () => perform(refresh);
  document.querySelector('#liandong-fee').onsubmit = event => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    perform(async () => {
      await api('/finance/liandong/fee','PUT',{percent:form.get('percent'),effectiveDate:form.get('effectiveDate')});
      await refresh();
      notice('链动手续费率已保存。');
    });
  };
  const policyForm = document.querySelector('#finance-policy');
  policyForm.elements.channelId.onchange = () => {
    const policy = report.channelPolicies.find(p => p.channel_id === Number(policyForm.elements.channelId.value));
    policyForm.elements.mode.value = policy?.free ? 'free' : 'priced';
    policyForm.elements.unitsPerYuan.value = policy?.units_per_yuan ?? 1;
    policyForm.elements.unitsPerYuan.disabled = !!policy?.free;
    policyForm.elements.excludedFromProfit.checked = !!policy?.excluded_from_profit;
  };
  policyForm.elements.mode.onchange = () => {
    policyForm.elements.unitsPerYuan.disabled = policyForm.elements.mode.value === 'free';
  };
  policyForm.onsubmit = event => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    perform(async () => {
      await api('/finance/channel-policy','PUT',{channelId:Number(form.get('channelId')),
        effectiveDate:form.get('effectiveDate'),free:form.get('mode') === 'free',unitsPerYuan:form.get('unitsPerYuan'),
        excludedFromProfit:form.get('excludedFromProfit') === 'on'});
      await refresh();
      notice('渠道计费方式已生效。');
    });
  };
  const balanceAlertForm = document.querySelector('#finance-balance-alert');
  balanceAlertForm.elements.channelId.onchange = () => {
    const rule = report.balanceAlerts?.find(item => item.channel_id === Number(balanceAlertForm.elements.channelId.value));
    balanceAlertForm.elements.threshold.value = rule?.threshold ?? '';
    balanceAlertForm.elements.recipient.value = rule?.recipient ?? '';
    balanceAlertForm.elements.enabled.checked = rule ? !!rule.enabled : true;
  };
  balanceAlertForm.onsubmit = event => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    perform(async () => {
      await api('/finance/balance-alert','PUT',{
        channelId:Number(form.get('channelId')), threshold:form.get('threshold'),
        recipient:form.get('recipient'), enabled:form.get('enabled') === 'on'
      });
      await refresh();
      notice('渠道余额告警已保存。');
    });
  };
  const balanceAlertSettingsForm = document.querySelector('#finance-balance-alert-settings');
  balanceAlertSettingsForm.onsubmit = event => {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    perform(async () => {
      await api('/finance/balance-alert-settings','PUT',{
        startTime:form.get('startTime'),endTime:form.get('endTime'),repeatMinutes:Number(form.get('repeatMinutes'))
      });
      await refresh();
      notice('全局余额告警时间和频率已保存。');
    });
  };
  document.querySelectorAll('[data-edit-balance-alert]').forEach(button => {
    button.onclick = () => {
      balanceAlertForm.elements.channelId.value = button.dataset.editBalanceAlert;
      balanceAlertForm.elements.channelId.dispatchEvent(new Event('change'));
      balanceAlertForm.scrollIntoView({behavior:'smooth',block:'center'});
    };
  });
  document.querySelector('#finance-rate').onsubmit = event => {
    event.preventDefault();
    const input = Object.fromEntries(new FormData(event.currentTarget));
    input.channelId = Number(input.channelId);
    perform(async () => {
      await api('/finance/rates', 'PUT', input);
      await refresh();
      notice('估算单价已保存。');
    });
  };
  document.querySelector('#finance-sync').onclick = () => perform(async () => {
    const result = await api('/finance/sync', 'POST');
    await refresh();
    notice(result.started ? '已启动财务同步。' : '已有财务同步正在运行。');
  });
  const changeDay = value => perform(async () => {
    if (!value) return;
    selectedDay = value;
    detailPage = 1;
    await refresh();
  });
  document.querySelector('#finance-day').onchange = event => changeDay(event.target.value);
  document.querySelectorAll('[data-finance-day]').forEach(button => {
    button.onclick = () => changeDay(button.dataset.financeDay);
  });
  document.querySelectorAll('[data-finance-detail]').forEach(button => {
    button.onclick = () => perform(async () => {
      const showDetails = !button.closest('#finance-details');
      detailTab = button.dataset.financeDetail;
      if (detailTab === 'redemptions') onlyUnmatched = button.hasAttribute('data-unmatched');
      detailPage = 1;
      await refresh();
      if(showDetails) showSection('detail');
      if (showDetails) document.querySelector('#finance-details')?.scrollIntoView({ block: 'start' });
    });
  });
  const unmatchedFilter = document.querySelector('#finance-unmatched');
  if (unmatchedFilter) unmatchedFilter.onchange = event => perform(async () => {
    onlyUnmatched = event.target.checked;
    detailPage = 1;
    await refresh();
  });
  document.querySelectorAll('[data-finance-detail-page]').forEach(button => {
    button.onclick = () => perform(async () => {
      detailPage = Number(button.dataset.financeDetailPage);
      await refresh();
    });
  });
  document.querySelectorAll('[data-finance-issue]').forEach(button => {
    button.onclick = () => perform(async () => {
      issueKind = button.dataset.financeIssue;
      page = 1;
      await refresh();
    });
  });
  const showRisks = pending => perform(async () => {
    issueKind = 'risk';
    onlyOpen = pending;
    page = 1;
    await refresh();
    showSection('review');
    document.querySelector('#finance-findings')?.scrollIntoView({ block: 'start' });
  });
  document.querySelector('#finance-show-findings').onclick = () => showRisks(false);
  document.querySelector('#finance-pending').onclick = () => showRisks(true);
  document.querySelectorAll('[data-finance-connect-open]').forEach(button => {
    button.onclick = () => {
      const section = document.querySelector('#finance-connect-section');
      showSection('source');
      section.open = true;
      section.scrollIntoView({ block: 'start' });
      section.querySelector('summary').focus({ preventScroll: true });
    };
  });
  document.querySelector('#finance-open').onchange = event => perform(async () => {
    onlyOpen = event.target.checked;
    page = 1;
    await refresh();
  });
  document.querySelectorAll('[data-finance-page]').forEach(button => {
    button.onclick = () => perform(async () => {
      page = Number(button.dataset.financePage);
      await refresh();
    });
  });
  document.querySelectorAll('[data-finance-ack]').forEach(button => {
    button.onclick = () => perform(async () => {
      await api('/finance/issues/acknowledge', 'POST', { key: button.dataset.financeAck });
      await loadFinance(api);
      if (!report?.issues.length && page > 1) { page--; await loadFinance(api); }
      if (document.querySelector('.finance-view')) render();
    });
  });
  const csv = document.querySelector('#finance-csv');
  csv.oninput = () => { csvDraft = csv.value; };
  document.querySelector('#finance-template').onclick = () => {
    const link = document.createElement('a');
    const url = URL.createObjectURL(new Blob([[...columns, deliveryColumn].join(',') + '\r\n'], { type: 'text/csv;charset=utf-8' }));
    link.href = url;
    link.download = 'poolguard-liandong-orders.csv';
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  document.querySelector('#finance-file').onchange = event => perform(async () => {
    const file = event.target.files[0];
    if (!file) return;
    if (file.size > 2_000_000) throw new Error('CSV 文件需小于 2 MB。');
    csvDraft = await file.text();
    const input = document.querySelector('#finance-csv');
    if (input) input.value = csvDraft;
  });
  document.querySelector('#finance-import').onsubmit = event => {
    event.preventDefault();
    perform(async () => {
      const rows = await parseCsv(csvDraft);
      const result = await api('/finance/sales/import', 'POST', rows);
      csvDraft = '';
      await refresh();
      notice(`已导入 ${result.orders} 笔订单和 ${result.cards} 条发货记录。`);
    });
  };
  document.querySelector('#liandong-stop').onclick=()=>cancelLiandong?.();
  document.querySelector('#finance-liandong-connect').onclick = () => {
    cancelLiandong?.();
    const merchant='https://wzyp.cn';
    const days=Number(document.querySelector('#liandong-days').value);
    const rolling=document.querySelector('#liandong-auto').checked;
    const end=report.day;
    const nonce=crypto.randomUUID();
    const popup=window.open(merchant+'/merchant/order/list','poolguard_liandong');
    if (!popup) {notice('请允许塔台打开链动窗口。',true);return;}
    const progress=text=>{
      liandongProgress=text;
      const el=document.querySelector('#liandong-progress');
      if (el) el.textContent=text;
    };
    const checkpoint='liandong-progress-v2:'+days+':'+(rolling?'rolling':end);
    const send=(type,data={})=>popup.postMessage({type,nonce,...data},merchant);
    let cursor=0, cycleEnd, day, nextRun=0, writing=false, stopped=false, approved=false;
    function beginCycle() {
      cycleEnd=rolling?new Date(Date.now()+8*3600000).toISOString().slice(0,10):end;
      const saved=localStorage.getItem(checkpoint)?.split('|');
      cursor=saved?.[0]===cycleEnd && Number.isInteger(Number(saved[1])) && Number(saved[1])>=0 && Number(saved[1])<days ? Number(saved[1]) : 0;
    }
    beginCycle();
    function tick() {
      if (stopped) return;
      if (popup.closed) {cancelLiandong();progress('链动窗口已关闭，已入账日期保留。');return;}
      if (writing || Date.now()<nextRun) return;
      if (!approved) {send('pg-range-init',{end,days,rolling});return;}
      if (cursor>=days) beginCycle();
      day=new Date(Date.parse(cycleEnd)-cursor*86400000).toISOString().slice(0,10);
      progress('正在同步 '+day+'（'+(cursor+1)+' / '+days+'）');
      send('pg-read',{day});
      nextRun=Date.now()+30000;
    }
    async function receive(event) {
      const msg=event.data;
      if (stopped || event.origin!==merchant || event.source!==popup) return;
      if (msg?.type==='pg-helper-loaded') {send('pg-range-init',{end,days,rolling});return;}
      if (msg?.nonce!==nonce) return;
      if (msg.type==='pg-ready') {progress('请在链动窗口确认授权。');return;}
      if (msg.type==='pg-approved') {if (!approved) {approved=true;nextRun=0;tick();}return;}
      if (msg.type==='pg-read-error' && msg.day===day) {
        progress(day+' 暂停：'+msg.message+'。恢复登录或网络后自动重试。');
        nextRun=Date.now()+60000;return;
      }
      if (msg.type!=='pg-statement' || writing || msg.statement?.day!==day || !approved) return;
      writing=true;
      try {
        await api('/finance/liandong/browser-statement','POST',msg.statement);
        if (stopped) return;
        cursor++;
        localStorage.setItem(checkpoint,cycleEnd+'|'+cursor);
        const done=cursor===days;
        const text=done?'已同步 '+days+' 个账日'+(rolling?'，15 分钟后自动复核。':'。'):day+' 已入账。';
        send('pg-saved',{day,text});day=null;progress(text);
        nextRun=done && rolling ? Date.now()+900000 : 0;
        if (done) {
          localStorage.removeItem(checkpoint);
          if (!rolling) {cancelLiandong();progress(text);}
          await refresh();
        }
      } catch(e) {
        if (!stopped) {progress('同步暂缓：'+e.message+'。已完成的账日保留，稍后重试。');nextRun=Date.now()+60000;}
      } finally {writing=false;}
    }
    const timer=setInterval(tick,1500);
    cancelLiandong=()=>{
      stopped=true;clearInterval(timer);window.removeEventListener('message',receive);
      if (!popup.closed) send('pg-stop');
      cancelLiandong=null;progress('同步已停止，已入账日期保留。');
      const stop=document.querySelector('#liandong-stop');if(stop)stop.hidden=true;
    };
    document.querySelector('#liandong-stop').hidden=false;
    progress('等待链动窗口连接。请确认已更新对账助手至 1.1。');
    window.addEventListener('message',receive);
    tick();
  };
  clearTimeout(poll);
  if (report.running || report.day === report.today) {
    const check = () => {
      const view = document.querySelector('.finance-view');
      if (!view) return;
      if (document.hidden || view.querySelector('details[open]') || document.activeElement?.matches('input, textarea, select')) {
        poll = setTimeout(check, 15000);
        return;
      }
      refresh().catch(error => {
        notice(error.message, true);
        poll = setTimeout(check, 60000);
      });
    };
    poll = setTimeout(check, report.running ? 3500 : 60000);
  }
}

const columns = ['order_no', 'paid_at', 'paid_fen', 'refund_fen', 'redemption_id', 'expected_quota'];
const deliveryColumn = 'card_code';
const sourceNames = {
  REDEMPTIONS: '兑换码', TOPUPS: '在线充值', WALLETS: '用户余额',
  AUDIT: '操作审计', RECENT_USAGE: '近期消费', USAGE: '昨日消费', LIANDONG_ORDERS: '链动订单',
  RANKING_REWARDS: '巅峰排行榜奖励', LIANDONG_DETAILS: '链动发货与退款明细',
};
const ruleNames = {
  CARD_QUOTA: '发货面额不符', REFUNDED_CARD: '退款订单的卡已兑换', CARD_MISSING: '兑换码待核实',
  CARD_BINDING_CONFLICT: '发货绑定冲突', ORDER_SOURCE_CONFLICT: '链动付款数据冲突',
  LIANDONG_DELIVERY_CONFLICT: '同一张卡出现在多个链动订单',
  BALANCE_INCREASE: '余额异常上升', ZERO_QUOTA: '多次零扣费', SOURCE_ERROR: '采集异常', ADMIN_OPERATION: '管理员操作',
};
const severityNames = { HIGH: '高风险', REVIEW: '待复核', DATA: '数据异常', INFO: '审计记录' };

let report, selectedDay, poll;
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
const usd = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'USD', minimumFractionDigits: 2, maximumFractionDigits: 4 });
function quota(value, unit = '站内额度') {
  if (value == null) return '—';
  return report.quotaPerUnit > 0
    ? usd.format(value / report.quotaPerUnit) + ' ' + unit
    : number(value) + ' quota';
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
    const state = row.resolved_at ? (row.rule === 'BALANCE_INCREASE' ? '已关闭' : '已恢复') : row.acknowledged_at ? '已确认' : '待处理';
    return `<tr><td><strong>${html(ruleNames[row.rule] || row.rule)}</strong><small>${html(severityNames[row.severity])} · ${state}</small></td>
      <td>${row.user_id ? '#' + number(row.user_id) : '—'}</td><td>${html(row.evidence)}</td>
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
      <td><strong>${quota(row.quota)}</strong>${report.quotaPerUnit ? `<small>${number(row.quota)} quota</small>` : ''}</td>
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
    <td>#${html(row.user_id)}</td><td>${dateTime(row.awarded_at)}</td><td>${number(row.awarded_quota)} quota</td></tr>`).join('');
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
  return `<section class="panel finance-panel">
    <div class="panel-heading finance-heading"><div><h3>每日自动审核</h3><p>${review.checked_at ? '最近审核 ' + dateTime(review.checked_at) : '所选日期暂无自动审核记录'}</p></div>
      <strong class="finance-review-status">${hasData ? (incomplete ? '部分数据待补' : '审核已运行') : '等待审核'}</strong>
    </div>
    <dl class="finance-totals finance-review-totals">
      <div><dt>链动商家连接</dt><dd>${data.liandongConnected ? '已连接' : data.liandongConfigured ? '待同步' : '未授权'}</dd><small>${html(data.liandongState.problem || (data.liandongState.successful_at ? '最近同步 ' + dateTime(data.liandongState.successful_at) : '授权后每 15 分钟同步'))}</small></div>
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
    ? '需要商家授权' : report.liandongConnected ? '' : '等待订单同步');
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
    <section class="panel finance-panel">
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
          <small>${hasSales ? refundNote : '等待所选日期数据'}</small></div>
        <div><dt>订单收款</dt><dd>${hasSales ? yuan(sales.paid_fen) : '—'}</dd>
          <button class="text-button" data-finance-detail="orders">${number(sales.orders)} 笔已入账订单</button></div>
        <div><dt>已核实退款</dt><dd>${hasSales && !sales.orders ? yuan(0) : yuan(sales.refund_fen)}</dd>
          <small>${sales.orders ? `已核对 ${sales.known_refunds} / ${sales.orders} 笔` : '暂无退款记录'}</small></div>
        <div><dt>待处理风险 · 全部日期</dt><dd>${number(report.pendingRisks)}</dd>
          <button class="text-button" id="finance-pending">查看待处理</button></div>
      </dl>
      ${liandongStatus ? `<p class="inline-warning">${html(liandongStatus)}</p>` : ''}
      <div class="ledger-title"><h4>New API · 站内额度</h4></div>
      <dl class="finance-totals">
        <div><dt>New API 兑换面额</dt><dd>${redemptionReady ? quota(redemptions.quota) : '—'}</dd>
          <small>${redemptionReady ? `${number(redemptions.codes)} 张卡 · ${number(redemptions.users)} 个用户${report.quotaPerUnit > 0 ? ' · ' + number(redemptions.quota) + ' quota' : ''}` : '等待兑换记录'}</small></div>
        <div><dt>已匹配订单的兑换卡</dt><dd>${redemptionReady ? number(redemptions.codes - redemptions.unmatched) + ' / ' + number(redemptions.codes) : '—'}</dd>
          ${redemptionReady ? `<button class="text-button" data-finance-detail="redemptions" data-unmatched>${number(redemptions.unmatched)} 张待匹配</button>` : '<small>等待兑换记录</small>'}</div>
        <div><dt>巅峰排行榜实发奖励</dt><dd>${rankingRewards.records ? quota(rankingRewards.quota) : '—'}</dd>
          <small>${rankingRewards.records ? number(rankingRewards.users) + ' 位获奖用户' + (report.quotaPerUnit > 0 ? ' · ' + number(rankingRewards.quota) + ' quota' : '') : html(rankingStatus)}</small>
          ${rankingRewards.records ? '<button type="button" class="text-button" data-finance-detail="ranking">查看奖励明细</button>' : ''}</div>
        <div><dt>消费日志额度</dt><dd>${usage.wallet_quota != null ? quota(usage.wallet_quota, '钱包额度') : usageProblem ? '暂不可用' : '待同步'}</dd>
          <small>${usage.wallet_quota != null ? `${quota(usage.subscription_quota, '套餐')} · ${quota(usage.unclassified_quota, '未分类')}` : html(usageProblem || '等待读取用量')}</small></div>
      </dl>
      ${report.quotaPerUnit > 0 ? `<p class="muted finance-note">站内额度按当前 New API 比例显示，${number(report.quotaPerUnit)} quota = $1 站内额度。链动实收按订单人民币金额统计。</p>` : ''}
      ${usage.wallet_quota != null ? `<p class="muted finance-note">消费汇总更新于 ${dateTime(usage.checked_at)} · ${number(usage.consumption_count)} 条日志</p>` : ''}
    </section>
    ${reviewPanel(report, usageProblem, rankingProblem, detailProblem)}
    <section class="panel finance-panel" id="finance-details">
      <div class="panel-heading finance-heading"><div><h3>对账明细</h3><p>兑换按兑换时间，订单按付款时间。钱包余额显示最近一次快照。</p></div>
        <div class="finance-controls" role="group" aria-label="明细类型">
          <button type="button" class="secondary-button small" data-finance-detail="redemptions" aria-pressed="${detailTab === 'redemptions'}">兑换明细</button>
          <button type="button" class="secondary-button small" data-finance-detail="orders" aria-pressed="${detailTab === 'orders'}">链动订单</button>
          <button type="button" class="secondary-button small" data-finance-detail="liandong" aria-pressed="${detailTab === 'liandong'}">链动同步</button>
          <button type="button" class="secondary-button small" data-finance-detail="ranking" aria-pressed="${detailTab === 'ranking'}">榜单奖励</button>
        </div>
      </div>
      ${detailTab === 'redemptions' ? `<label class="finance-filter"><input type="checkbox" id="finance-unmatched" ${onlyUnmatched ? 'checked' : ''}> 仅待匹配</label>${redemptionTable(report, redemptionReady)}`
        : detailTab === 'ranking' ? rankingRewardTable(report, rankingStatus, rankingProblem)
          : detailTab === 'liandong' ? liandongTable(report) : orderTable(report, redemptionReady)}
    </section>
    <section class="panel finance-panel" id="finance-findings">
      <div class="panel-heading finance-heading"><div><h3>异常与审计</h3><p>跨日期显示，按最近发现时间排序。</p></div>
        <div class="finance-controls">
          <button type="button" class="secondary-button small" data-finance-issue="risk" aria-pressed="${issueKind === 'risk'}">账务异常</button>
          <button type="button" class="secondary-button small" data-finance-issue="audit" aria-pressed="${issueKind === 'audit'}">管理员审计</button>
          <button type="button" class="secondary-button small" data-finance-issue="all" aria-pressed="${issueKind === 'all'}">全部记录</button>
          <label><input type="checkbox" id="finance-open" ${onlyOpen ? 'checked' : ''}> 仅待处理</label>
        </div>
      </div>
      <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>类型</th><th>用户 ID</th><th>证据</th><th>最近发现</th><th>处理</th></tr></thead>
        <tbody>${issueRows(issues)}</tbody></table></div>
      ${detailPager(report.issueTotal, page, 'data-finance-page', 30)}
    </section>
    <details class="panel finance-panel" data-preserve="finance-source"><summary>数据来源</summary><p class="muted">
      ${report.configured ? (report.automatic ? 'New API 自动同步已开启。' : 'New API 可手动同步。') : '等待在系统设置中配置 New API 连接。'}
      链动已付款订单同步后直接计入对账。<a href="https://wzyp.cn/merchant/order/list" rel="noopener noreferrer" target="_blank">打开链动商家订单</a></p>
      <div class="table-wrap"><table class="finance-data-table"><thead><tr><th>来源</th><th>最近成功</th><th>状态</th></tr></thead>
        <tbody>${sourceRows}</tbody></table></div></details>
    <details class="panel finance-panel" id="finance-connect-section" data-preserve="finance-liandong"><summary>链动商家授权</summary>
      <form id="finance-liandong-connect">
        <p class="muted">在链动商家后台完成登录后填写新会话的 Merchant-Token。验证成功后，每 15 分钟自动同步并对账。会话过期时更新授权。</p>
        <label class="setting-label">链动商家令牌<input type="password" name="merchantToken" minlength="16" maxlength="256" required autocomplete="new-password" spellcheck="false"></label>
        <button type="submit" class="primary-button small">验证并连接</button>
      </form>
    </details>
    <details class="panel finance-panel" id="finance-import-section" data-preserve="finance-import"><summary>历史订单补录（CSV）</summary>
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
  const includesCode = heading.join(',') === [...columns, deliveryColumn].join(',');
  if (!includesCode && heading.join(',') !== columns.join(',')) throw new Error('CSV 表头不匹配，请下载模板。');
  if (!lines.length || lines.length > 5000) throw new Error('每次导入 1–5000 行。');
  return Promise.all(lines.map(async (line, index) => {
    const parts = fields(line);
    if (parts.length !== heading.length) throw new Error(`第 ${index + 2} 行列数与表头不一致。`);
    const [orderNo, paidAt, paid, refunded, id, quota, code] = parts;
    if (![paid, refunded].every(part => /^\d+$/.test(part) && Number.isSafeInteger(Number(part)))
      || ![id, quota].every(part => part === '' || /^\d+$/.test(part) && Number.isSafeInteger(Number(part))))
      throw new Error(`第 ${index + 2} 行金额、ID 或额度格式有误。`);
    const row = { orderNo, paidAt, paidFen: Number(paid), refundFen: Number(refunded),
      redemptionId: id ? Number(id) : null, expectedQuota: quota ? Number(quota) : null };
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
  const refresh = async () => {
    await loadFinance(api);
    if (document.querySelector('.finance-view')) render();
  };
  document.querySelector('#finance-refresh').onclick = () => perform(refresh);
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
    document.querySelector('#finance-findings')?.scrollIntoView({ block: 'start' });
  });
  document.querySelector('#finance-show-findings').onclick = () => showRisks(false);
  document.querySelector('#finance-pending').onclick = () => showRisks(true);
  document.querySelectorAll('[data-finance-connect-open]').forEach(button => {
    button.onclick = () => {
      const section = document.querySelector('#finance-connect-section');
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
  document.querySelector('#finance-liandong-connect').onsubmit = event => {
    event.preventDefault();
    const form = event.currentTarget;
    const field = form.elements.namedItem('merchantToken');
    const merchantToken = field.value.trim();
    field.value = '';
    perform(async () => {
      if (location.protocol !== 'https:') throw new Error('请通过 HTTPS 打开塔台后绑定链动。');
      await api('/finance/liandong/connection', 'PUT', { merchantToken });
      await refresh();
      notice('链动订单读取已验证，正在同步。');
    });
  };
  clearTimeout(poll);
  if (report.running) poll = setTimeout(() => {
    if (document.querySelector('.finance-view') && !document.activeElement?.matches('input, textarea, select'))
      refresh().catch(error => notice(error.message, true));
  }, 3500);
}

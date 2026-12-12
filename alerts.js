let data = null, tab = 'stats', scope = 'global', project = '', search = '', onlyAlerts = false, statsPage = 1;
let events = {items:[],page:1,total:0}, deliveries = {items:[],page:1,total:0};
const ruleDrafts = new Map();
let loadError = '';
export function hasAlertDraft() { return ruleDrafts.size > 0; }
const e = value => String(value ?? '').replace(/[&<>'"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;',"'":'&#039;','"':'&quot;'}[c]));
const date = value => value ? new Date(value).toLocaleString('zh-CN',{hour12:false}) : '—';
const labels = {OFF:'告警关闭',PAUSED:'监测暂停',INSUFFICIENT:'样本不足',ERROR:'最近检测异常',ALERT:'稳定性告警',NORMAL:'未触发告警',
  CONFIG_CHANGED:'条件变更，待确认恢复',DOWN:'可用性异常',UP:'可用性恢复',OPEN:'题库频繁未通过',REMINDER:'持续提醒',RECOVERY:'稳定性恢复',PENDING:'等待发送 / 重试',SENDING:'发送中',SENT:'服务端已接收',FAILED:'发送失败',SKIPPED:'已取消'};
export async function loadAlerts(api) {
  try {
    const result = await Promise.all([api('/alerts?'+new URLSearchParams({page:statsPage,project,search,onlyAlerts})),api('/alerts/events?page='+events.page),api('/alerts/deliveries?page='+deliveries.page)]);
    [data,events,deliveries] = result; loadError = '';
  } catch(error) { loadError = error.message; }
}
function status(value,active=false) {
  const tone=active || value==='FAILED'?'amber':value==='NORMAL'||value==='RECOVERY'||value==='SENT'?'green':'gray';
  return '<span class="status '+tone+'">'+e(labels[value]||value)+'</span>';
}
export function alertsView(accounts,projects) {
  if (loadError && !data) return '<div class="view-body"><section class="panel empty-state"><p class="history-error">'+e(loadError)+'</p><button id="alerts-refresh" class="secondary-button">重新加载</button></section></div>';
  if (!data) return '<div class="view-body"><section class="panel standard-status">正在加载稳定性与告警…</section></div>';
  const nav=['stats','rules','history'].map((key,i)=>'<button data-alert-tab="'+key+'" class="'+(tab===key?'selected':'')+'">'+['稳定性统计','告警规则与通知','事件与发送记录'][i]+'</button>').join('');
  return '<div class="view-body alerts-view"><div class="panel-heading"><div><h2>稳定性与告警</h2><p>按账号／渠道和模型追踪题库检测未通过率；恢复启用后仍保留统计。</p></div><button id="alerts-refresh" class="secondary-button">刷新数据</button></div>'+
    '<div class="toolbar"><div class="filter-tabs">'+nav+'</div><small>仅统计功能启用后的新检测记录</small></div>'+
    (data.warnings||[]).map(w=>'<p class="inline-warning">'+e(w)+'</p>').join('')+(data.operational||[]).map(r=>'<p class="inline-warning"><strong>'+e(r.project+' · '+r.name)+'</strong>：'+e(r.reason)+'</p>').join('')+
    (loadError?'<p class="history-error" role="alert">'+e(loadError)+'，当前保留上次数据</p>':'')+(tab==='stats'?statsView(projects):tab==='rules'?rulesView(accounts,projects):historyView())+'</div>';
}
function statsView(projects) {
  const rows=data.rows;
  const totalPages=Math.max(1,Math.ceil(data.total/20));
  const active=data.active;
  const cards='<div class="alert-metrics"><div class="panel"><span>受监测模型组合</span><strong>'+data.monitored+'</strong></div>'+
    '<button type="button" id="active-alerts" class="panel" aria-pressed="'+onlyAlerts+'"><span>未恢复的稳定性告警</span><strong>'+active+'</strong><small>'+(onlyAlerts?'查看全部':'仅看告警')+'</small></button><div class="panel"><span>SMTP 发送配置</span><strong class="alert-small">'+(data.transport.emailReady?'已配置':'待配置')+'</strong></div></div>';
  const filters='<form id="alert-filter" class="history-filters"><label>项目<select id="alert-project"><option value="">全部项目</option>'+
    projects.map(p=>'<option value="'+e(p.code)+'" '+(project===p.code?'selected':'')+'>'+e(p.code)+'</option>').join('')+
    '</select></label><label>账号／渠道／模型<input id="alert-search" value="'+e(search)+'" placeholder="按名称、ID 或模型搜索"></label>'+
    '<label class="alert-check"><input type="checkbox" id="alert-only" '+(onlyAlerts?'checked':'')+'>仅看未恢复告警</label><div class="history-filter-actions"><button class="secondary-button">查询</button></div></form>';
  const body=rows.map(r=>{
    const muted=r.mutedUntil&&new Date(r.mutedUntil)>new Date();
    const timeline=[...r.timeline].reverse().map(p=>'<i class="quality-point '+p.outcome.toLowerCase()+'" title="'+e(date(p.at)+' '+p.outcome)+'"></i>').join('');
    return '<tr><td><strong>'+e(r.name)+'</strong><small>'+e(r.project)+' · '+e(r.externalId)+'</small><small>'+e(r.model)+'</small></td>'+
      '<td><strong>'+r.failures+' / '+r.valid+'</strong><small>失败 / 有效；窗口 '+r.rule.windowSize+' 次</small><small>异常 '+r.errors+' 次（单列）</small></td>'+
      '<td>'+(r.failureRate==null?'—':r.failureRate.toFixed(1)+'%')+'<small>触发 ≥ '+r.rule.failureThreshold+' 次失败</small></td>'+
      '<td>'+status(r.status,r.active)+(r.active&&r.status!=='ALERT'?'<small>已有告警尚未确认恢复</small>':'')+
      '<small>渠道'+(r.channelEnabled?'启用':'停用')+(muted?' · 已静音':'')+'</small></td>'+
      '<td><div class="quality-timeline" aria-label="检测结果时间线">'+timeline+'</div><small>'+e(date(r.lastSampleAt))+'</small></td>'+
      '<td><div class="account-actions"><button class="row-action" data-alert-evidence="'+r.id+'">失败证据</button>'+
      '<button class="row-action" data-alert-rule="'+r.accountId+'">专属规则</button>'+
      '<button class="row-action" data-alert-mute="'+r.id+'">'+(muted?'取消静音':'静音')+'</button></div></td></tr>';
  }).join('');
  return cards+filters+'<section class="panel"><div class="panel-heading"><div><h3>模型稳定性</h3><p>每个模型完成适用的全部正式题目计一次，试运行题不计。接口异常不计入有效样本；样本不足或过期不会触发恢复通知。</p></div></div>'+
    '<div class="table-wrap"><table class="alert-table"><thead><tr><th>账号／渠道与模型</th><th>最近窗口</th><th>未通过率</th><th>状态</th><th>近期检测（左旧右新）</th><th>操作</th></tr></thead><tbody>'+
    (body||'<tr><td colspan="6" class="empty-state">暂无符合条件的数据，请先同步账号与渠道并运行检测。</td></tr>')+
    '</tbody></table></div><div class="history-pagination alert-pagination"><span>通过为绿，答错为橙，异常为灰 · '+data.total+' 个组合</span><div>'+
    '<button class="secondary-button" data-alert-stats-page="-1" '+(statsPage===1?'disabled':'')+'>上一页</button><span>'+statsPage+' / '+totalPages+'</span>'+
    '<button class="secondary-button" data-alert-stats-page="1" '+(statsPage===totalPages?'disabled':'')+'>下一页</button></div></div></section>';
}
function ruleAt(selected,accounts) {
  const exact=data.rules.find(r=>r.scope===selected);
  if(exact) return {rule:exact,exact:true};
  const account=accounts.find(a=>'account:'+a.id===selected);
  const parent=account?data.rules.find(r=>r.scope==='project:'+account.project):null;
  return {rule:parent||data.rules.find(r=>r.scope==='global'),exact:false};
}
function rulesView(accounts,projects) {
  const current=ruleAt(scope,accounts), r=ruleDrafts.get(scope)||current.rule;
  const options=[['global','全局默认规则'],...projects.map(p=>['project:'+p.code,'项目 · '+p.code]),
    ...accounts.map(a=>['account:'+a.id,a.project+' · '+a.email+' · '+a.externalId])];
  const number=(name,label,min,max,value)=>'<label>'+label+'<input name="'+name+'" type="number" min="'+min+'" max="'+max+'" value="'+value+'" required></label>';
  const check=(name,label,value)=>'<label class="alert-check"><input type="checkbox" name="'+name+'" '+(value?'checked':'')+'>'+label+'</label>';
  return '<div class="save-bar"><span id="alert-draft-status">'+(ruleDrafts.has(scope)?'有未保存修改 · 切换范围保留草稿':'当前范围已保存')+'</span><button type="submit" form="alert-rule-form" class="primary-button small">保存告警规则</button></div><section class="panel alert-rule-panel"><div class="panel-heading"><div><h3>规则继承</h3><p>账号／渠道专属规则优先于项目规则，项目规则优先于全局规则。保存后在下一次符合来源要求的检测完成时评估。</p></div></div>'+
    '<label>配置范围<select id="alert-rule-scope">'+options.map(([key,label])=>'<option value="'+e(key)+'" '+(scope===key?'selected':'')+'>'+e(label)+'</option>').join('')+'</select></label>'+
    '<p class="alert-hint">'+(current.exact?'当前使用本范围规则':'当前继承 '+e(r.scope)+'；保存后建立专属规则')+'。修改告警规则不会修改自动禁用／启用条件。</p>'+
    '<form id="alert-rule-form" data-revision="'+(ruleDrafts.has(scope)?r.revision:current.exact?r.revision:0)+'"><div class="alert-rule-grid">'+
    number('windowSize','有效检测窗口 X',1,1000,r.windowSize)+number('failureThreshold','失败次数阈值 Y',1,1000,r.failureThreshold)+
    number('maxAgeHours','统计时间跨度上限（小时）',1,720,r.maxAgeHours)+number('reminderMinutes','重复提醒间隔（分钟）',1,10080,r.reminderMinutes)+
    number('recoveryFailures','恢复时窗口最多失败次数',0,999,r.recoveryFailures)+number('recoveryPasses','恢复前连续通过次数',1,1000,r.recoveryPasses)+
    '</div><div class="alert-toggle-grid">'+check('enabled','启用稳定性告警',r.enabled)+check('includeManual','将参与管控的手动检测计入统计（仅诊断不计）',r.includeManual)+
    check('emailEnabled','发送邮件通知',r.emailEnabled)+check('webhookEnabled','发送 Webhook 通知',r.webhookEnabled)+'</div>'+
    '<label>邮件收件人（最多 20 个，以分号或换行分隔）<textarea name="recipients" rows="3" maxlength="2000" placeholder="ops@example.com">'+e(r.recipients)+'</textarea></label>'+
    '<p class="alert-hint">需满 X 次才触发。自动隔离期间的定时复检继续计入；判分条件改变后重新积累样本，未恢复告警仍保留。持续提醒要求出现新的失败。SMTP 可在系统设置中在线配置。</p>'+
    '<div class="dialog-actions">'+(scope!=='global'&&current.exact?'<button type="button" id="alert-rule-inherit" class="secondary-button">删除专属规则，恢复继承</button>':'')+
    '</div></form></section>'+
    '<section class="panel alert-rule-panel"><div class="panel-heading"><div><h3>通知连接</h3><p>邮件：'+(data.transport.emailReady?'SMTP 已配置':'SMTP 待配置')+
    ' · Webhook：'+(data.transport.webhookReady?'已配置':'未配置')+' · 队列发送：'+(data.transport.workerEnabled?'已启用':'已暂停')+'</p></div></div>'+
    '<form id="alert-test-form" class="alert-test-form"><label>测试收件邮箱<input name="recipient" type="email" placeholder="ops@example.com" required></label>'+
    '<button type="submit" class="secondary-button">发送测试邮件</button><button type="button" id="alert-test-webhook" class="text-button">测试 Webhook</button></form>'+
    '<details><summary>SMTP 配置说明</summary><p>在“系统设置 → 邮件与通知（SMTP）”中填写并保存，即时生效。也可通过服务器 application.yml 配置默认值：</p>'+
    '<pre>enabled: true\nhost: smtp.example.com\nport: 587\nusername: your@example.com\npassword: 邮箱 SMTP 授权码\nfrom: your@example.com\nsecurity: STARTTLS\nforce-login: false</pre>'+
    '<p>SSL 通常使用 465 端口；STARTTLS 通常使用 587。from 留空时使用 username。部分服务需要开启 force-login。使用邮箱服务提供的 SMTP 授权码。</p></details></section>';
}
function historyView() {
  const pager=(key,value)=>'<div class="history-pagination alert-pagination"><span>共 '+value.total+' 条 · 第 '+value.page+' 页</span><div>'+
    '<button class="secondary-button" data-alert-page="'+key+':-1" '+(value.page===1?'disabled':'')+'>上一页</button>'+
    '<button class="secondary-button" data-alert-page="'+key+':1" '+(value.page*20>=value.total?'disabled':'')+'>下一页</button></div></div>';
  return '<section class="panel"><div class="panel-heading"><div><h3>告警事件</h3><p>静音保留站内事件；数据过期、规则变更不会被记为稳定性恢复。</p></div></div><div class="table-wrap"><table class="alert-table"><thead><tr><th>时间</th><th>账号／渠道与模型</th><th>事件</th><th>通知状态</th><th>证据</th></tr></thead><tbody>'+
    (events.items.map(item=>'<tr><td>'+e(date(item.createdAt))+'</td><td>'+e(item.objectLabel)+'<small>'+e(item.model)+'</small></td><td>'+status(item.kind)+'</td><td>'+(item.muted?'静音，未发送外部通知':'按通知规则处理')+'</td><td><button class="row-action" data-alert-event="'+item.id+'">查看详情</button></td></tr>').join('')||
    '<tr><td colspan="5" class="empty-state">暂无告警事件</td></tr>')+'</tbody></table></div>'+pager('events',events)+'</section>'+
    '<section class="panel"><div class="panel-heading"><div><h3>通知发送记录</h3><p>失败按 1、2、4、8 分钟重试，最多 5 次。服务端接收不等于邮件已进入收件箱；中断后的重试可能产生重复通知。</p></div></div>'+
    '<div class="table-wrap"><table class="alert-table"><thead><tr><th>创建时间 / 主题</th><th>方式 / 收件人</th><th>状态</th><th>尝试次数</th><th>操作</th></tr></thead><tbody>'+
    (deliveries.items.map(item=>'<tr><td>'+e(date(item.createdAt))+'<small>'+e(item.subject)+'</small></td><td>'+e(item.channel)+'<small>'+e(item.recipient||'后端配置的 Webhook')+'</small></td>'+
      '<td>'+status(item.status)+'<small>'+e(item.lastError||'')+'</small><small>'+(item.sentAt?'发送于 '+e(date(item.sentAt)):'下次处理 '+e(date(item.nextAttemptAt)))+'</small></td>'+
      '<td>'+item.attempts+' / 5</td><td><button class="row-action" data-alert-delivery="'+item.id+'">查看内容</button>'+
      (item.status==='FAILED'?'<button class="row-action" data-alert-retry="'+item.id+'">重新发送</button>':'')+'</td></tr>').join('')||
    '<tr><td colspan="5" class="empty-state">暂无通知任务</td></tr>')+'</tbody></table></div>'+pager('deliveries',deliveries)+'</section>';
}
function showText(title,text) {
  const dialog=document.createElement('dialog'); dialog.className='model-dialog alert-evidence';
  dialog.innerHTML='<h3>'+e(title)+'</h3><pre>'+e(text)+'</pre><div class="dialog-actions"><button class="secondary-button" data-download>下载证据</button><button class="primary-button small" data-close>关闭</button></div>';
  dialog.querySelector('[data-close]').onclick=()=>dialog.close();
  dialog.addEventListener('close',()=>dialog.remove());
  dialog.querySelector('[data-download]').onclick=()=>{
    const url=URL.createObjectURL(new Blob([text],{type:'text/plain;charset=utf-8'}));
    const a=document.createElement('a');a.href=url;a.download='poolguard-evidence.txt';a.click();setTimeout(()=>URL.revokeObjectURL(url),1000);
  };
  document.body.append(dialog);dialog.showModal();
}
export function bindAlertEvents({api,perform,notice,render,accounts}) {
  const on=(selector,event,handler)=>document.querySelectorAll(selector).forEach(el=>el.addEventListener(event,handler));
  const reload=async()=>{await loadAlerts(api);render();};
  on('[data-alert-tab]','click',event=>{tab=event.currentTarget.dataset.alertTab;render();});
  on('#alerts-refresh','click',()=>perform(reload));
  on('#active-alerts','click',()=>{
    document.querySelector('#alert-only').checked = !onlyAlerts;
    document.querySelector('#alert-filter').requestSubmit();
  });
  on('#alert-filter','submit',event=>{event.preventDefault();project=document.querySelector('#alert-project').value;search=document.querySelector('#alert-search').value.trim();onlyAlerts=document.querySelector('#alert-only').checked;statsPage=1;perform(async()=>{await loadAlerts(api);render();});});
  on('[data-alert-stats-page]','click',event=>{statsPage+=Number(event.currentTarget.dataset.alertStatsPage);perform(async()=>{await loadAlerts(api);render();});});
  on('#alert-rule-scope','change',event=>{scope=event.target.value;render();});
  on('#alert-rule-form','input',event=>{
    const form=event.currentTarget, fields=new FormData(form);
    const input={recipients:fields.get('recipients'),revision:Number(form.dataset.revision),scope};
    ['windowSize','failureThreshold','maxAgeHours','reminderMinutes','recoveryFailures','recoveryPasses'].forEach(k=>input[k]=fields.get(k));
    ['enabled','includeManual','emailEnabled','webhookEnabled'].forEach(k=>input[k]=fields.has(k));
    ruleDrafts.set(scope,input);
    document.querySelector('#alert-draft-status').textContent='有未保存修改 · 切换范围保留草稿';
  });
  on('[data-alert-rule]','click',event=>{scope='account:'+event.currentTarget.dataset.alertRule;tab='rules';render();});
  on('#alert-rule-form','submit',event=>{
    event.preventDefault();const form=event.currentTarget;const fields=new FormData(form);
    const input={recipients:fields.get('recipients'),revision:Number(form.dataset.revision)};
    ['windowSize','failureThreshold','maxAgeHours','reminderMinutes','recoveryFailures','recoveryPasses'].forEach(k=>input[k]=Number(fields.get(k)));
    ['enabled','includeManual','emailEnabled','webhookEnabled'].forEach(k=>input[k]=fields.has(k));
    const savedScope=scope;
    if(input.failureThreshold>input.windowSize || input.recoveryFailures>=input.failureThreshold) { notice('失败阈值不能超过窗口，恢复失败次数必须小于失败阈值',true); return; }
    perform(async()=>{await api('/alerts/rules?scope='+encodeURIComponent(savedScope),'PUT',input);ruleDrafts.delete(savedScope);await reload();notice('告警规则已保存，将在下一次符合来源要求的检测后评估');});
  });
  on('#alert-rule-inherit','click',()=>{const savedScope=scope;perform(async()=>{await api('/alerts/rules?scope='+encodeURIComponent(savedScope),'DELETE');ruleDrafts.delete(savedScope);await reload();notice('已恢复继承规则');});});
  on('[data-alert-mute]','click',event=>{
    const row=data.rows.find(r=>r.id===event.currentTarget.dataset.alertMute);
    if(row.mutedUntil&&new Date(row.mutedUntil)>new Date()) {
      perform(async()=>{await api('/alerts/mute?accountId='+row.accountId+'&model='+encodeURIComponent(row.model),'POST',{hours:0});await reload();});return;
    }
    const dialog=document.createElement('dialog');dialog.className='model-dialog';
    dialog.innerHTML='<form><h3>临时静音</h3><p>'+e(row.name)+' · '+e(row.model)+'</p><label>静音小时数<input type="number" name="hours" min="1" max="720" value="4" required></label><p>统计、站内事件和自动启停继续运行。取消同对象尚未发送的合并通知；已开始发送的任务可能仍会送达。</p><div class="dialog-actions"><button type="button" class="secondary-button">取消</button><button type="submit" class="primary-button small">确认静音</button></div></form>';
    dialog.querySelector('button[type="button"]').onclick=()=>dialog.close();
    dialog.addEventListener('close',()=>dialog.remove());
    dialog.querySelector('form').onsubmit=ev=>{ev.preventDefault();const hours=Number(new FormData(ev.currentTarget).get('hours'));perform(async()=>{await api('/alerts/mute?accountId='+row.accountId+'&model='+encodeURIComponent(row.model),'POST',{hours});dialog.close();await reload();});};
    document.body.append(dialog);dialog.showModal();
  });
  on('[data-alert-evidence]','click',event=>{
    const row=data.rows.find(r=>r.id===event.currentTarget.dataset.alertEvidence);
    perform(async()=>{
      const samples=await api('/alerts/evidence?accountId='+row.accountId+'&model='+encodeURIComponent(row.model));
      const text='项目：'+row.project+'\n账号／渠道：'+row.name+'（'+row.externalId+'）\n模型：'+row.model+
        '\n最近窗口：'+row.failures+'/'+row.valid+' 次未通过；异常 '+row.errors+' 次\n以下为最近最多 1000 轮历史，包含手动检测及不同题库版本。\n\n'+
        samples.map(s=>date(s.createdAt)+' · '+s.outcome+' · '+s.triggerType+'\n批次：'+s.runId+'\n题库版本：'+s.fingerprint+
          '\n完成题目：'+s.completedQuestions+'/'+s.plannedQuestions+'；答错：'+s.failedQuestions+'\n'+(s.evidence||'全部通过或未产生答题证据')).join('\n--------------------\n');
      showText('检测证据',text);
    });
  });
  on('[data-alert-event]','click',event=>{const item=events.items.find(e=>e.id===event.currentTarget.dataset.alertEvent);showText(labels[item.kind],item.summary);});
  on('[data-alert-delivery]','click',event=>{const item=deliveries.items.find(e=>e.id===event.currentTarget.dataset.alertDelivery);showText(item.subject,item.body);});
  on('[data-alert-page]','click',event=>{
    const [key,delta]=event.currentTarget.dataset.alertPage.split(':');const target=key==='events'?events:deliveries;target.page+=Number(delta);perform(reload);
  });
  on('[data-alert-retry]','click',event=>{const id=event.currentTarget.dataset.alertRetry;perform(async()=>{await api('/alerts/deliveries/'+id+'/retry','POST');await reload();notice('已重新加入发送队列');});});
  on('#alert-test-form','submit',event=>{
    event.preventDefault();const recipient=new FormData(event.currentTarget).get('recipient');
    perform(async()=>{const result=await api('/alerts/test','POST',{channel:'EMAIL',recipient});await reload();notice(result.message);});
  });
  on('#alert-test-webhook','click',()=>perform(async()=>{const result=await api('/alerts/test','POST',{channel:'WEBHOOK',recipient:''});await reload();notice(result.message);}));
}

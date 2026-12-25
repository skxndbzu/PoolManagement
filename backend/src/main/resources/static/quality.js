let snapshot, timer, scope='channel', days=1
const selected=new Map()
const esc=x=>String(x??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))
const names={match:'匹配',diverged:'偏离',failed:'请求失败',unknown:'证据不足'}
const time=at=>new Date(at*1000).toLocaleString('zh-CN',{hour12:false})
export function clearQuality(){clearTimeout(timer);snapshot=null;selected.clear()}
export async function loadQuality(api){snapshot=await api('/quality')}
function targetRow(t,i){
 const id=t.scope+t.target
 const model=selected.get(id)||snapshot.history.find(x=>x.target===t.target&&x.scope===scope&&t.models.includes(x.model))?.model||t.models[0]
 const history=snapshot.history.filter(x=>x.target===t.target&&x.scope===scope&&x.model===model&&x.at*1000>Date.now()-days*86400000)
 const first=history[0]
 const count=k=>history.filter(x=>x.state===k).length
 const total=k=>history.reduce((n,x)=>n+x[k],0)
 const match=count('match'),different=count('diverged')
 const review=different||total('flags')||count('failed')+total('errors')||total('passed')<total('ability')
 return `<details class="qt-card" data-preserve="quality-${i}"><summary>
 <div><strong>${esc(t.name)}</strong><small>${scope==='channel'?'#'+esc(t.target)+' · '+esc(t.groups):'真实分组令牌 · Responses'}</small></div>
 <div>${esc(model||'无 GPT 文本型号')}<small>${first?time(first.at):'无检测记录'}</small></div>
 <div>${match} / ${match+different}<small>匹配 / 可判定</small></div>
 <div>${total('passed')} / ${total('ability')}<small>能力通过</small></div>
 <div>${total('flags')} / ${total('formats')}<small>格式偏移</small></div>
 <b style="color:${review?'#c05f0a':'inherit'}">${review?'需复核':first?names[first.state]:t.enabled?'待检测':'未启用'}　⌄</b></summary>
 <div class="qt-actions"><select aria-label="检测模型" data-qmodel="${i}">${t.models.map(m=>`<option ${m===model?'selected':''}>${esc(m)}</option>`).join('')}</select>
 <button data-quick="${i}" ${!t.enabled||snapshot.active?'disabled':''}>指纹快测 · 3 次</button>
 <button data-full="${i}" ${!t.enabled||snapshot.active?'disabled':''}>标准检测 · 13 次</button>
 <span>证据不足 ${count('unknown')} · 失败轮次 ${count('failed')} · 请求失败 ${total("errors")} · 跳过 ${history.reduce((n,x)=>n+(x.skipped||0),0)} · 共 ${history.length} 轮</span></div>
 ${history.slice(0,80).map(x=>`<div class="qt-actions"><span>${time(x.at)}</span><b>${names[x.state]}</b>
 <span>${x.mixed?'混合路由 · ':''}${esc(x.candidates.map(c=>c.model+' '+(c.probability==null?'':(100*c.probability).toFixed(1)+'%')).join(' / ')||'无有效候选')}</span>
 <span>${x.channels.length?'命中渠道 #'+esc(x.channels.join('、')):''}</span>
 <button data-proof="${esc(x.id)}">逐题证据</button></div>`).join('')}</details>`
}
export function qualityView(){
 if(!snapshot)return '<div class="view-body">正在读取渠道和分组…</div>'
 const items=snapshot.targets.map((t,i)=>({...t,i})).filter(t=>t.scope===scope)
 const history=snapshot.history.filter(x=>x.scope===scope&&x.at*1000>Date.now()-days*86400000)
 return `<div id="quality" class="view-body">
 <div class="qt-actions"><button data-qscope="channel" class="${scope==='channel'?'qt-on':''}">渠道质量</button><button data-qscope="group" class="${scope==='group'?'qt-on':''}">分组抽检</button>
 <select id="qdays">${[1,7,30].map(d=>`<option value="${d}" ${days===d?'selected':''}>最近 ${d} 天</option>`).join('')}</select>
 <button id="qrefresh">刷新</button><a href="https://bluebirdapi.com/purity" target="_blank" rel="noreferrer">公开看板 ↗</a></div>
 <div class="qt-intro"><strong>${items.length} 个${scope==='group'?'分组':'渠道'}　 ${history.length} 轮抽检　 ${history.filter(x=>x.state==='diverged').length} 轮偏离　 ${history.filter(x=>x.state==='failed').length} 轮失败</strong>
 <p>${scope==='channel'?'指定渠道独立检测，结果仅内部可见。展开可选择型号及复测。':'通过分组令牌执行正常推理。仅向看板发布统计，不公开渠道、候选和回答。'} 本模块不会自动停用渠道。</p>
 <div class="qt-actions"><button id="qbatch" class="qt-on" ${snapshot.active?'disabled':''}>全部快测</button>
 <select id="qhours">${[0,2,6,12,24].map(h=>`<option value="${h}" ${snapshot.hours===h?'selected':''}>${h?'每 '+h+' 小时':'关闭定时检测'}</option>`).join('')}</select>
 <button id="qsave">保存周期</button><span id="qstate">${esc(snapshot.status)}</span></div></div>
 ${snapshot.offline?'<p>渠道目录暂不可用，请检查 New API 连接及管理权限。</p>':''}
 ${items.map(t=>targetRow(t,t.i)).join('')||'<p>暂无目标。分组需要在服务器上配置专用限额令牌。</p>'}
 <small>概率仅比较参考库内候选。格式偏移不能证明注入。定时快测对两类已启用目标各选首个模型，原始证据保留 7 天。</small>
 <dialog id="qdialog"><button id="qclose">关闭</button><pre></pre></dialog></div>`
}
export function bindQuality({api,render,perform,notice}){
 clearTimeout(timer)
 const root=document.querySelector('#quality')
 if(!root)return
 const refresh=async()=>{await loadQuality(api);if(root.isConnected)render()}
 root.querySelectorAll('[data-qscope]').forEach(b=>b.onclick=()=>{scope=b.dataset.qscope;render()})
 root.querySelectorAll('[data-qmodel]').forEach(b=>b.onchange=()=>{const t=snapshot.targets[b.dataset.qmodel];selected.set(t.scope+t.target,b.value);render()})
 root.querySelector('#qdays').onchange=e=>{days=+e.target.value;render()}
 root.querySelector('#qrefresh').onclick=()=>perform(refresh)
 root.querySelector('#qsave').onclick=()=>perform(async()=>{
  const hours=+root.querySelector('#qhours').value
  if(hours&&!confirm('定时检测将对渠道和分组执行付费快测，每个目标每轮最多 3 次请求。确认开启？'))return
  await api('/quality/policy','POST',{hours});await refresh();notice('周期已保存')
 })
 root.querySelectorAll('[data-quick],[data-full],#qbatch').forEach(b=>b.onclick=()=>perform(async()=>{
  const idx=b.dataset.quick??b.dataset.full,full=b.dataset.full!==undefined
  const target=idx===undefined?'*':snapshot.targets[idx].target
  const model=idx===undefined?'*':root.querySelector('[data-qmodel="'+idx+'"]').value
  const count=idx===undefined?snapshot.targets.filter(x=>x.scope===scope&&x.enabled).length:1
  if(!confirm('本轮将检测 '+count+' 个目标，最多 '+count*(full?13:3)+' 次付费请求。'+(idx===undefined?'每个目标使用首个模型。':'')+'确认继续？'))return
  await api('/quality/run','POST',{scope,target,model,full});await refresh()
 }))
 const dialog=root.querySelector('dialog')
 root.querySelector('#qclose').onclick=()=>dialog.close()
 root.querySelectorAll('[data-proof]').forEach(b=>b.onclick=()=>perform(async()=>{
  const rows=await api('/quality/evidence/'+b.dataset.proof)
  dialog.querySelector('pre').textContent=rows.map((r,i)=>[i+1+' · '+r.kind+' · '+(r.ms??0)+'ms '+(r.http?' HTTP '+r.http:'')+(r.channel?' · 渠道 #'+r.channel:''),r.requestId,r.prompt,r.expected?'期望 '+r.expected:'',r.text||(r.skipped?'已跳过':'无完整回答')].filter(Boolean).join('\n')).join('\n\n')||'证据已过期'
  dialog.showModal()
 }))
 async function poll(){
  if(!root.isConnected)return
  try{const p=await api('/quality/progress');if(!root.isConnected)return
   root.querySelector('#qstate').textContent=p.status
   if(!p.active)await refresh();else timer=setTimeout(poll,4000)
  }catch{notice('进度获取失败，请刷新',true)}
 }
 if(snapshot.active)timer=setTimeout(poll,4000)
}

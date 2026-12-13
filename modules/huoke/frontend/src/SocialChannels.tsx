import React, { useEffect, useState } from 'react';
type R = Record<string, any>;
type API = (path: string, body?: unknown, method?: string) => Promise<any>;
type ReviewSample = (id: number, index: number, decision: string) => void;
const labels: R = {not_connected:'尚未连接',success:'最近读取成功',partial:'部分订阅读取成功',imported:'已导入，非自动接通',running:'采集中',failed:'读取失败',unavailable:'执行器不可用',login_required:'等待登录',verification_required:'需要平台验证',interrupted:'上轮中断',config_changed:'配置已变化'};
const feedLabels: Record<string, string> = {agent:'Agent', deepseek:'DeepSeek', aigc:'AIGC', openrouter:'中转站'};
const feedErrors: Record<string, string> = {connection_error:'连接失败', timeout:'读取超时'};
const errors: R = {upstream_auth_token_required:'QQ 执行器要求项目方签发的授权令牌',windows_browser_helper_blocked:'Windows 安全软件阻止了小红书的浏览器辅助程序',ConnectError:'无法连接来源',ConnectTimeout:'连接来源超时',HTTP_403:'平台要求完成正常访问验证',HTTP_429:'平台暂时限流，请等待',account_mismatch:'执行器登录账号与采集配置不一致',conversation_mismatch:'读取到的会话与所选范围不一致'};
const time = (s: string) => s ? new Date(s).toLocaleString('zh-CN') : '尚无';
const filterLabels: Record<string, string> = {older_than_90_days:'超过 90 天',excluded_keyword:'命中排除词',no_keyword:'未命中关键词',no_demand_evidence:'未发现明确需求',supplier_promotion:'广告或站点收录投稿',vps_relay:'VPS 或网络转发需求'};
const modeLabels: Record<string, string> = {manual:'授权导入',executor:'本地补采',server_feed:'服务器订阅',server_search:'服务器搜索'};

function PublicationWindow({window, listed}: {
  window: {known: number, earliest_at: string | null, latest_at: string | null}, listed: number
}) {
  const {known, earliest_at, latest_at} = window;
  if (!earliest_at || !latest_at) return listed > 0 ? <p>本批原帖发布时间未知</p> : null;
  return <p>本批原帖发布时间 {time(earliest_at)}
    {latest_at !== earliest_at && <> 至 {time(latest_at)}</>}
    {known < listed && <> · {known}/{listed} 条有时间</>}
  </p>;
}

function ChannelRun({run, title, onReview, busy}: {run: R, title?: string, onReview?: ReviewSample, busy: boolean}) {
  const stats = run.stats;
  const screening = run.screening_batch;
  return <div>
    {title && <p><strong>{title}</strong> · {labels[run.status] || run.status}{run.stale && ' · 超过 2 小时未成功'}</p>}
    <p>{run.status !== 'imported' && <>{stats.feed_failures ? '最后完整读取' : '最后读取成功'} {time(run.last_success)}<br/></>}最近尝试 {time(run.last_attempt)}</p>
    {run.error && <p className="error">{errors[run.error] || run.error}</p>}
    {Object.entries(stats.feed_failures || {}).map(([node, reason]) =>
      <p key={node} className="error">{feedLabels[node] || node} 订阅{feedErrors[String(reason)] || '读取失败'}</p>)}
    {stats.listed !== undefined && <p>{stats.feed_failures ? '部分采集批次' : run.status === 'imported' ? '导入批次' : '上次成功批次'} · 读取 {stats.listed} · 筛除 {stats.filtered ?? 0} · 去重 {stats.cache_hits ?? 0} · 新候选 {stats.new_leads ?? 0}</p>}
    {stats.publication_window && <PublicationWindow window={stats.publication_window} listed={stats.listed}/>}
    {screening?.samples.length > 0 && <details>
      <summary>抽查筛除样本</summary>
      <p>{time(screening.finished_at)}{modeLabels[screening.mode] && ` · ${modeLabels[screening.mode]}`}</p>
      <p>{Object.entries(screening.reasons).map(([reason,count]) => `${filterLabels[reason] || reason} ${count}`).join(' · ')}</p>
      {screening.samples.map((sample:R,i:number) => <div key={i}>
        <p>{sample.title} · {filterLabels[sample.reason] || sample.reason}
          {sample.url && <> · <a href={sample.url} target="_blank" rel="noreferrer">原文 ↗</a></>}
        </p>
        {!!sample.url && <label>样本判断
          <select aria-label={`判断 ${sample.title}`} value={sample.decision} disabled={busy || !onReview}
                  onChange={e => onReview?.(screening.id, i, e.target.value)}>
            <option value="unreviewed">未复核</option>
            <option value="has_demand">疑似漏判</option>
            <option value="reasonable">筛除合理</option>
          </select>
        </label>}
      </div>)}
    </details>}
  </div>;
}

export function SocialChannels({api, owner, group}: {api: API, owner: boolean, group: 'public' | 'social'}) {
  const [channels, setChannels] = useState<R[]>([]), [edit, setEdit] = useState<R|null>(null),
    [selected, setSelected] = useState<R|null>(null), [busy, setBusy] = useState(false),
    [error, setError] = useState(''), [notice, setNotice] = useState('');
  const [input, setInput] = useState({url:'',author:'',title:'',text:''});
  const [history, setHistory] = useState<R|null>(null);
  const load = () => api('/social/channels').then(setChannels);
  const loadHistory = () => api('/social/screening-history').then(setHistory);
  useEffect(()=>{load().catch(e=>setError(e.message)); const id=setInterval(()=>load().catch(e=>setError(e.message)),15000);return ()=>clearInterval(id)},[]);
  useEffect(()=>{loadHistory().catch(e=>setError(e.message))},[]);
  useEffect(()=>{document.getElementById('social-editor')?.scrollIntoView({block:'start',behavior:'smooth'})},[edit?.platform,selected?.platform]);
  async function act(fn:()=>Promise<string>) {
    setBusy(true);setError('');setNotice('');
    try {const message=await fn();await load();setNotice(message)} catch(e){setError((e as Error).message)} finally{setBusy(false)}
  }
  const reviewSample: ReviewSample | undefined = owner ? (id, index, decision) => {
    void act(async () => {
      await api(`/social/screening/${id}/${index}`, {decision}, 'PUT');
      await loadHistory();
      return '样本判断已保存';
    });
  } : undefined;
  const visible = channels.filter(c => {
    const isPublic = ['github_discussions', 'gitee', 'linuxdo', 'nodeseek', 'v2ex'].includes(c.platform);
    return isPublic === (group === 'public');
  });
  return <section aria-label="社交渠道接入">
    <h2>{group === 'public' ? '公开订阅与搜索' : '社交平台与授权导入'}</h2>
    <p className="muted">{group === 'public' ? '读取公开内容，经筛选和去重后才进入线索库。' : '账号型来源需单独接入；授权导入不会自动回复或发私信。'}</p>
    {error && <p role="alert" className="error">{error}</p>}
    {notice && <p role="status" className="success">{notice}</p>}
    {history && group === 'public' && <details className="panel">
      <summary>近 30 天样本复核</summary>
      {history.items.length === 0 ? <p>暂无已复核样本。</p> : <>
        <p>按每条原文最近一次判断计数。</p>
        <ul>{history.counts.map((row:R) => <li key={row.channel + '/' + row.decision}>
          {channels.find(channel => channel.platform === row.channel)?.name || row.channel} · {row.decision === 'has_demand' ? '疑似漏判' : '筛除合理'} {row.count}
        </li>)}</ul>
        <ul>{history.items.map((row:R) => <li key={row.channel + '/' + row.url}>
          {time(row.reviewed_at)} · {filterLabels[row.reason] || row.reason} · {row.decision === 'has_demand' ? '疑似漏判' : '筛除合理'} · <a href={row.url} target="_blank" rel="noreferrer">原文 ↗</a>
        </li>)}</ul>
      </>}
    </details>}
    <div className="columns">{visible.map(c=><article className="panel" key={c.platform}>
      <div className="section-title"><h3>{c.name}{['qq','wechat'].includes(c.platform) && " · 旧版执行器"}</h3><span className="badge">{!c.enabled ? '已停用' : c.routes?.length ? '已启用' : labels[c.status] || c.status}</span></div>
      {['qq','wechat'].includes(c.platform) && <p>自动采集与推送请使用顶部「群聊获客」。以下状态仅适用于旧版执行器。</p>}
      <p>{c.description}</p>
      {c.routes?.length ? <>
        {c.routes.map((route:R) => <ChannelRun key={route.mode} run={route} title={route.mode === 'server_feed' ? '服务器定时读取' : '本地补采（电脑需在线）'} onReview={reviewSample} busy={busy}/>)}
        {c.status === 'imported' && <ChannelRun run={c} title="授权原文导入" onReview={reviewSample} busy={busy}/>}
      </> : <>
        <p>{c.mode === 'search' ? '服务器定时搜索' : c.mode === 'feed' ? '服务器读取公开订阅' : c.mode === 'executor' ? '需要执行器在线' : '仅授权内容导入'}</p>
        <ChannelRun run={c} onReview={reviewSample} busy={busy}/>
      </>}
      <div className="actions">
        <button className="secondary" disabled={busy} onClick={()=>{setEdit({...c,queryText:c.queries.join('\n'),excludeText:c.exclude.join('\n'),conversationText:c.conversations.join('\n')});setSelected(null)}}>配置 {c.name}</button>
        {['feed','search'].includes(c.mode) && <button disabled={busy || !c.enabled || new Date(c.next_allowed_at).getTime()>Date.now()} onClick={()=>act(async()=>{await api('/social/channels/'+c.platform+'/sync',{});return '任务已排队，请查看实际读取结果'})}>立即读取 {c.name}</button>}
        {!['qq','wechat'].includes(c.platform) && <button className="text" disabled={busy || !c.enabled} onClick={()=>{setSelected(c);setEdit(null);setInput({url:'',author:'',title:'',text:''})}}>导入 {c.name} 原文</button>}
      </div>
      <details><summary>接入方式与当前限制</summary><p>{c.adapter} · <a href={c.repo} target="_blank" rel="noreferrer">{c.mode==='search'?'官方 API 文档':'上游项目'} ↗</a></p>
        {c.platform === 'github_discussions' && <p>本地电脑在线时读取公开订阅，无需 GitHub 登录。</p>}
        {['qq','wechat','xiaohongshu'].includes(c.platform) && <p>先在执行器所在机器登录并配置允许的采集范围。微信读取可见消息，QQ 每会话每分钟最多读取最近 30 条。</p>}
        <p>平台登录、读取成功、发现有效需求是不同状态。导入不代表自动渠道已接通；没有发送/送达验证。</p>
      </details>
    </article>)}</div>
    {edit && <section id="social-editor" className="panel" aria-label={'配置 '+edit.name}>
      <h3>配置 {edit.name}</h3><form onSubmit={e=>{e.preventDefault();act(async()=>{
        const lines=(x:string)=>x.split('\n').map(x=>x.trim()).filter(Boolean);
        await api('/social/channels/'+edit.platform,{version:edit.version,enabled:edit.enabled,queries:lines(edit.queryText),exclude:lines(edit.excludeText),account:edit.account,conversations:lines(edit.conversationText)},'PUT');setEdit(null);return '配置已保存；执行器下轮会重新读取范围'
      })}}>
        <label className="check"><input type="checkbox" checked={edit.enabled} onChange={e=>setEdit({...edit,enabled:e.target.checked})}/>启用此渠道采集或导入</label>
        <label>需求关键词（每行一组，最多 3 组；任一命中后再筛选）<textarea required value={edit.queryText} onChange={e=>setEdit({...edit,queryText:e.target.value})}/></label>
        <label>排除词（每行一个）<textarea value={edit.excludeText} onChange={e=>setEdit({...edit,excludeText:e.target.value})}/></label>
        {['qq','wechat'].includes(edit.platform) && <>
          <label>本机采集账号{edit.platform==='qq'?'（QQ号）':'标识（人工核对登录账号）'}<input value={edit.account} onChange={e=>setEdit({...edit,account:e.target.value})}/></label>
          <label>{edit.platform==='qq'?'允许读取的会话，每行 group:群号 或 friend:QQ号':'允许读取的微信会话名称，每行一个；同名会话请先区分备注'}<textarea value={edit.conversationText} onChange={e=>setEdit({...edit,conversationText:e.target.value})}/></label>
          <p>最多 10 个会话。只采集选定范围，不自动加好友或入群；微信 OCR 的身份需要进一步核实。</p>
        </>}
        <div className="actions"><button disabled={busy}>保存渠道配置</button><button type="button" className="secondary" onClick={()=>setEdit(null)}>取消</button></div>
      </form>
    </section>}
    {selected && <section id="social-editor" className="panel"><h3>导入 {selected.name} 已授权原文</h3>
      <p>用于你已获得使用授权的内容。按相同规则筛选，未命中的内容不会变成候选；不会发消息。</p>
      <form onSubmit={e=>{e.preventDefault();act(async()=>{
        const result=await api('/social/channels/'+selected.platform+'/capture',{version:selected.version,mode:'manual',items:[{...input,event_id:'manual',author:input.author || '未知'}]});
        setSelected(null);return '导入处理：新增 '+result.new_leads+'，筛除 '+result.filtered+'，去重 '+result.cache_hits;
      })}}>
        <label>平台原文链接（不含查询参数）<input type="url" required value={input.url} onChange={e=>setInput({...input,url:e.target.value})}/></label>
        <label>原文作者（未知可留空）<input maxLength={200} value={input.author} onChange={e=>setInput({...input,author:e.target.value})}/></label>
        <label>标题<input maxLength={500} value={input.title} onChange={e=>setInput({...input,title:e.target.value})}/></label>
        <label>原文正文<textarea required maxLength={12000} value={input.text} onChange={e=>setInput({...input,text:e.target.value})}/></label>
        <div className="actions"><button disabled={busy}>导入并筛选</button><button type="button" className="secondary" onClick={()=>setSelected(null)}>取消</button></div>
      </form></section>}
  </section>
}

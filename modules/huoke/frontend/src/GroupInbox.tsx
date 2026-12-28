import { useEffect, useState } from "react";
import "./groups.css";

type Source = {
  bound?: boolean; challenge?: string; report?: string;
  checked: string;
  status: string;
  version: number;
  groups: Record<string, { name: string; unread?: number }>;
  selected: string[];
  device_id?: string; online?: boolean;
  stats?: Record<string, {today:number; pending:number; oldest:string|null; leads:number}>;
  gaps?: Record<string, {count:number; last:string}>;
};
type Lead = {
  lead_id: number;
  platform: string;
  room: string;
  sender: string;
  label: string;
  reason: string;
  evidence: string;
  published: string;
  state: string;
};
type Dashboard = {
  sources: Record<string, Source>;
  counts: Record<string, number>;
  leads: Lead[]; page:number; total:number; customers:number;
};
const readers = ["qq","wechat","telegram_reader"];
const titles: Record<string, string> = { qq: "QQ", wechat: "微信", telegram_reader: "Telegram 群聊", ai: "AI 分析", telegram: "Telegram Bot 通知" };
const methods: Record<string, string> = {qq:"官方客户端 · UIA 只读（需前台）", wechat:"可见窗口 · 本地 OCR（需前台）", telegram_reader:"个人账号 · 官方 API"};
const delivery: Record<string, string> = { ready: "待推送", sending: "推送中", sent: "已推送", unknown: "结果未知", rejected: "推送被拒" };
const when = (date: string) => date ? new Date(date).toLocaleString("zh-CN", { hour12: false }) : "时间未知";

export function GroupInbox({api, openLead, configure}: {
  api: (path: string, body?: unknown) => Promise<any>;
  openLead: (id: number) => void;
  configure: () => void;
}) {
  const [page, setPage] = useState(1);
  const listPath = "/groups?page="+page;
  const [data, setData] = useState<Dashboard>();
  const [error, setError] = useState("");
  const [editing, setEditing] = useState<{key: string; version: number; ids: string[]}>();
  const [query, setQuery] = useState("");
  const [chatId,setChatId] = useState("");
  const [code,setCode] = useState("");
  const [pairLink, setPairLink] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    let active = true;
    let timer: number;
    const refresh = () => api(listPath).then(value => {
      if (active) { setData(value); setError(old => old.startsWith('工作台请求失败') ? '' : old); }
    }).catch(e => { if (active) setError(e.message); }).finally(() => { if (active) timer = window.setTimeout(refresh, 10000); });
    refresh();
    return () => { active = false; clearInterval(timer); };
  }, [page]);
  async function save() {
    if (!editing) return;
    setBusy(true);
    try {
      await api("/groups", {platform: editing.key, groups: editing.ids, version: editing.version});
      setEditing(undefined);
      setData(await api(listPath));
      setError("");
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  }
  if (!data) return <p role="status">{error || "正在读取采集状态…"}</p>;
  const {counts, sources, leads} = data;
  const total = Object.values(counts).reduce((a,b) => a+b, 0);
  const count = (...states: string[]) => states.reduce((sum, key) => sum + (counts[key] || 0), 0);
  return <div className="group-inbox">
    {error && <p className="error" role="alert">{error}</p>}
    <section className="group-stats panel">
      {Object.entries({"累计采集":total, "待分析":count("pending","analyzing"), "需求线索":count("ready","sending","sent","rejected","unknown"), "已推送":count("sent"), "待核查":count("review","unknown","rejected")}).map(([label,n]) =>
        <div key={label}><span>{label}</span><strong>{n}</strong></div>)}
    </section>
    <div className="group-sources">
      {Object.entries(titles).map(([key,title]) => {
        const source = sources[key];
        const reader = readers.includes(key);
        const stale = source && Date.now() - Date.parse(source.checked) > 180000;
        const count = Object.keys(source?.groups || {}).length;
        return <section className="panel" key={key}>
          <h3>{title}</h3>
          {reader ? <>
            <small>{methods[key]}</small>
            <p><span className={source?.online ? "reader-dot online" : "reader-dot"}/>
              {source?.online ? "采集器在线" : source?.device_id ? "采集器离线" : "等待接入"}
              {source?.online && " · "+source.status}</p>
            <small>{source?.device_id ? <>设备 {source.device_id}<br/>上次心跳 {when(source.checked)}</> : "请先在本机配置测试群并上报列表。"}</small>
            <button className="secondary" disabled={!count || busy} onClick={() => {
              setQuery(""); setEditing({key, version:source.version, ids:source.selected});
            }}>选择群聊 · 已选 {source?.selected?.length || 0} / {count}</button>
          </> : <>
            <p>{stale ? "服务心跳超时" : source?.status || "等待服务启动"}</p>
            <small>{source && when(source.checked)}</small>
          </>}
          {key === "telegram" && source && !source.bound && <>
            <p>先打开 <a href="https://t.me/bluebirdTower_bot" target="_blank" rel="noreferrer">@bluebirdTower_bot</a>，再用绑定链接启动，或通过个人数字 ID 收取绑定码。</p>
            {pairLink && <p><a href={pairLink} target="_blank" rel="noreferrer">打开 Telegram 并点击开始</a><small>链接 10 分钟有效</small></p>}
            <button className="secondary" onClick={async () => {
              try {
                const result = await api("/groups/telegram", {});
                setPairLink(result.link);
                setError("");
              } catch (e) { setError((e as Error).message); }
            }}>{pairLink ? "重新生成链接" : "绑定 Telegram"}</button>
            <details><summary>使用个人数字 ID 绑定</summary>
              <label>Telegram 个人数字 ID<input value={chatId} inputMode="numeric" onChange={e=>setChatId(e.target.value)}/></label>
              <button disabled={busy || !/^[1-9][0-9]{0,15}$/.test(chatId)} onClick={async()=>{
                setBusy(true); try { await api("/groups/telegram/challenge",{chat_id:chatId}); setData(await api(listPath)); setError(""); }
                catch(e){setError((e as Error).message);} finally{setBusy(false);}
              }}>发送绑定码</button>
              <small>{source.challenge === "queued" ? "等待机器人发送" : source.challenge}</small>
              <label>私聊收到的 8 位绑定码<input value={code} inputMode="numeric" onChange={e=>setCode(e.target.value)}/></label>
              <button disabled={busy || !/^[0-9]{8}$/.test(code)} onClick={async()=>{
                setBusy(true); try {await api("/groups/telegram/confirm",{code});setData(await api(listPath));setCode("");setError("");}
                catch(e){setError((e as Error).message);} finally{setBusy(false);}
              }}>确认绑定</button></details>
          </>}
          {key === "telegram" && source?.bound && <small>私聊已绑定 · 每半小时最多一条获客汇总。{source.report}</small>}
          {key === "ai" && <button className="secondary" onClick={configure}>配置模型</button>}
        </section>;
      })}
    </div>
    {editing && <section className="panel">
      <h3>{titles[editing.key]} · 选择采集群</h3>
      <p>仅接收本机允许且在此选中的群消息。取消选择后，已入库的历史记录仍会保留。</p>
      <input placeholder="搜索群名或群号" value={query} onChange={e => setQuery(e.target.value)}/>
      <div className="group-choice">
        {Object.entries(sources[editing.key].groups).filter(([id,g]) => (g.name + id).includes(query)).map(([id,g]) =>
          <div key={id}><label><input type="checkbox" checked={editing.ids.includes(id)} onChange={e => setEditing({...editing,
            ids:e.target.checked ? [...editing.ids,id] : editing.ids.filter(x => x !== id)})}/>
            {g.name} · {id}{g.unread != null && " · 未读 " + g.unread}</label>
          </div>)}
      </div>
      <div className="actions">
        <button disabled={busy} onClick={save}>保存 {editing.ids.length} 个群</button>
        <button className="secondary" onClick={() => setEditing({...editing,ids:[]})}>清空选择</button>
        <button className="text" onClick={() => setEditing(undefined)}>取消</button>
      </div>
    </section>}
    <details className="panel"><summary>各群采集与审核进度</summary>
      {readers.flatMap(key => (sources[key]?.selected || []).map(id => {
        const source = sources[key], stat = source.stats?.[id], gap = source.gaps?.[id];
        return <p key={key+id}><strong>{titles[key]} · {source.groups[id]?.name || id}</strong> · 今日采集 {stat?.today || 0}
          {" · 待审 "+(stat?.pending || 0)+" · 累计线索 "+(stat?.leads || 0)}
          {gap?.count ? " · 读取缺口 "+gap.count+"（最近 "+when(gap.last)+"）" : ""}
          {stat?.oldest && " · 最久等待 "+Math.max(0,Math.floor((Date.now()-Date.parse(stat.oldest))/1000))+" 秒"}</p>;
      }))}
    </details>
    <p className="muted">QQ 和微信只在目标群窗口位于前台时采集；采集器不会自动切换、置顶或抢焦点，窗口最小化、被遮挡或切换会话时会等待或漏读。需要同时使用其他程序时，请放到独立 Windows 环境运行。微信文字和发言人需人工核对。群消息可交给模型分析，汇总只通过 Telegram Bot 发送。请在官方客户端手动跟进。</p>
    {counts.review > 0 && <p className="error">{counts.review} 条消息的模型调用或证据校验异常，请核对模型设置和调用记录。</p>}
    <section className="panel">
      <h2>全部候选客户 · {data.customers} 人</h2>
      <p>共 {data.total} 条需求线索，按最新识别时间排列。</p>
      {data.total > 100 && <div className="actions">
        <button disabled={page <= 1} onClick={() => setPage(page-1)}>上一页</button>
        <span>第 {data.page} / {Math.ceil(data.total/100)} 页</span>
        <button disabled={page*100 >= data.total} onClick={() => setPage(page+1)}>下一页</button></div>}
      {!leads.length && <p className="muted">还没有匹配的需求。在本机接入采集器、选群并配置模型后，识别结果会显示在这里。</p>}
      {leads.map(l => <article className="group-lead" key={l.lead_id}>
        <div><strong>{l.label}</strong> · {l.sender}<small>{titles[l.platform]} / {l.room} · {when(l.published)}</small></div>
        <div><strong>{l.reason}</strong><p>“{l.evidence}”</p></div>
        <div>{delivery[l.state]}<button className="text" onClick={() => openLead(l.lead_id)}>线索 #{l.lead_id}</button></div>
      </article>)}
    </section>
  </div>;
}

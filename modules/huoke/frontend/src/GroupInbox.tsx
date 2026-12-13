import { useEffect, useState } from "react";
import "./groups.css";

type Source = {
  bound?: boolean; challenge?: string; report?: string;
  checked: string;
  status: string;
  version: number;
  groups: Record<string, { name: string; unread?: number }>;
  selected: string[];
  page_sizes: Record<string, number>;
  stats?: Record<string, {today:number; pending:number; oldest:string|null; leads:number}>;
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
  qr: string;
  wx_qr: string;
  wx_failed: boolean;
};
const titles: Record<string, string> = { qq: "QQ", wechat: "微信", ai: "AI 分析", telegram: "Telegram" };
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
  const [editing, setEditing] = useState<{key: string; version: number; ids: string[]; sizes:Record<string,string>}>();
  const [query, setQuery] = useState("");
  const [chatId,setChatId] = useState("");
  const [code,setCode] = useState("");
  const [pairLink, setPairLink] = useState("");
  const [qqWaiting, setQQWaiting] = useState(false);
  const [waiting, setWaiting] = useState(false);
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
      const sizes = Object.fromEntries(editing.ids.map(id => [id, Number(editing.sizes[id] ?? 100)]));
      if (Object.values(sizes).some(n => !Number.isInteger(n) || n < 2 || n > 100))
        throw new Error("每页读取条数须为 2 到 100 之间的整数");
      await api("/groups", {platform: editing.key, groups: editing.ids, version: editing.version, page_sizes:sizes});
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
        const stale = source && Date.now() - Date.parse(source.checked) > 180000;
        return <section className="panel" key={key}>
          <h3>{title}</h3>
          <p>{stale ? "采集服务心跳超时" : source?.status || "等待服务启动"}</p>
          <small>{source && when(source.checked)}</small>
          {key === "qq" && data.qr && !stale && <div className="group-login">
            <img alt="手机 QQ 扫码登录" width="180" height="180" src={"data:image/png;base64," + data.qr}/>
            <small>请用手机 QQ 扫码并确认登录</small>
          </div>}
          {key === "qq" && source?.status === "等待 QQ 登录或连接" && <button className="secondary"
            disabled={qqWaiting} onClick={async () => {
              setQQWaiting(true);
              setError("");
              try {
                await api("/groups/qq-login", {});
                const previous = data.qr;
                for (let attempt = 0; attempt < 8; attempt++) {
                  await new Promise(resolve => setTimeout(resolve, 1500));
                  const current = await api(listPath);
                  setData(current);
                  if ((current.qr && current.qr !== previous) ||
                      current.sources.qq?.status !== "等待 QQ 登录或连接") return;
                }
                setError("QQ 尚未返回新码，请稍后再试。");
              } catch(e) { setError((e as Error).message); }
              finally { setQQWaiting(false); }
            }}>{qqWaiting ? "正在获取 QQ 登录码…" : data.qr ? "刷新 QQ 登录码" : "获取 QQ 登录码"}</button>}
          {key === "wechat" && !stale && source?.status === "等待微信扫码" && (
            data.wx_qr ? <div className="group-login">
              <img alt="手机微信扫码登录" src={"data:image/png;base64," + data.wx_qr}/>
              <small>微信扫码后请在手机确认</small>
            </div> : <button className="secondary" disabled={waiting} onClick={async () => {
              setWaiting(true);
              setError("");
              try {
                await api("/groups/wechat-login", {});
                setTimeout(() => setWaiting(false), 60000);
              } catch(e) { setWaiting(false); setError((e as Error).message); }
            }}>{waiting ? "正在申请登录码…" : data.wx_failed ? "重新申请登录码" : "微信扫码登录"}</button>)}
          {source && ["qq","wechat"].includes(key) && (Object.keys(source.groups).length > 0 || source.selected.length > 0) &&
            <button className="secondary" onClick={() => {setQuery(""); setEditing({key, version:source.version, ids:source.selected,
              sizes:Object.fromEntries(Object.entries(source.page_sizes || {}).map(([id,n]) => [id,String(n)]))});}}>
              选择群聊 · 已选 {source.selected.length}</button>}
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
      <p>每群可单独设置每页读取条数。超过一页会轮流续读，直到追上新消息。</p>
      <input placeholder="搜索群名或群号" value={query} onChange={e => setQuery(e.target.value)}/>
      <div className="group-choice">
        {Object.entries(sources[editing.key].groups).filter(([id,g]) => (g.name + id).includes(query)).map(([id,g]) =>
          <div key={id}><label><input type="checkbox" checked={editing.ids.includes(id)} onChange={e => setEditing({...editing,
            ids:e.target.checked ? [...editing.ids,id] : editing.ids.filter(x => x !== id)})}/>
            {g.name} · {id}{g.unread != null && " · 未读 " + g.unread}</label>
            {editing.ids.includes(id) && <label>每页条数<input type="number" min="2" max="100"
              aria-label={g.name+" 每页条数"} value={editing.sizes[id] ?? "100"} onChange={e =>
                setEditing({...editing,sizes:{...editing.sizes,[id]:e.target.value}})}/></label>}</div>)}
      </div>
      <div className="actions">
        <button disabled={busy} onClick={save}>保存 {editing.ids.length} 个群</button>
        <button className="secondary" onClick={() => setEditing({...editing,ids:[]})}>清空选择</button>
        <button className="text" onClick={() => setEditing(undefined)}>取消</button>
      </div>
    </section>}
    <details className="panel"><summary>各群采集与审核进度</summary>
      {["qq","wechat"].flatMap(key => (sources[key]?.selected || []).map(id => {
        const source = sources[key], stat = source.stats?.[id];
        return <p key={key+id}><strong>{source.groups[id]?.name || id}</strong> · 今日采集 {stat?.today || 0}
          {" · 待审 "+(stat?.pending || 0)+" · 累计线索 "+(stat?.leads || 0)}
          {stat?.oldest && " · 最久等待 "+Math.max(0,Math.floor((Date.now()-Date.parse(stat.oldest))/1000))+" 秒"}</p>;
      }))}
    </details>
    <p className="muted">QQ 首次补采近 24 小时，之后按塔台处理记录增量读取。微信按未读数读取。仅将所选群的文字发给分析模型，每半小时扫描并汇总私聊通知。</p>
    {counts.review > 0 && <p className="error">{counts.review} 条消息的模型调用或证据校验异常，请核对模型设置和调用记录。</p>}
    <section className="panel">
      <h2>全部候选客户 · {data.customers} 人</h2>
      <p>共 {data.total} 条需求线索，按最新识别时间排列。</p>
      {data.total > 100 && <div className="actions">
        <button disabled={page <= 1} onClick={() => setPage(page-1)}>上一页</button>
        <span>第 {data.page} / {Math.ceil(data.total/100)} 页</span>
        <button disabled={page*100 >= data.total} onClick={() => setPage(page+1)}>下一页</button></div>}
      {!leads.length && <p className="muted">还没有匹配的需求。连接账号、选群并配置模型后，识别结果会显示在这里。</p>}
      {leads.map(l => <article className="group-lead" key={l.lead_id}>
        <div><strong>{l.label}</strong> · {l.sender}<small>{titles[l.platform]} / {l.room} · {when(l.published)}</small></div>
        <div><strong>{l.reason}</strong><p>“{l.evidence}”</p></div>
        <div>{delivery[l.state]}<button className="text" onClick={() => openLead(l.lead_id)}>线索 #{l.lead_id}</button></div>
      </article>)}
    </section>
  </div>;
}

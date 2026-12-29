import { useEffect, useState } from "react";
import "./groups.css";

type Source = {
  bound?: boolean; challenge?: string; report?: string;
  checked: string;
  status: string;
  version: number;
  groups: Record<string, { name: string; unread?: number }>;
  selected: string[];
  device_id?: string; online?: boolean; account?: string;
  health?: Record<string, {last_read?: string|null; last_new?: string|null; baseline?: boolean; pending?: number; last_attempt?: string|null; status?: string; fault?: string}>;
  binding_mode?: string; bound_rooms?: string[];
  stats?: Record<string, {today:number; pending:number; oldest:string|null; leads:number}>;
  gaps?: Record<string, {count:number; last:string}>;
};
type Notice = {
  id: number; status: string; attempts: number;
  accepted_at: string; confirmed_at: string; retry_at: number;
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
  sender_verified?: boolean;
  notification?: Notice | null;
};
type Dashboard = {
  sources: Record<string, Source>;
  counts: Record<string, number>;
  leads: Lead[]; page:number; total:number; customers:number; unverified_leads?: number;
  notifications?: Record<string, number>;
  switches?: {ai: boolean; notify: boolean; read?: boolean};
  collector?: {mode:string; rotated:boolean; version:number; rotated_at:string; device_id:string; configured:boolean};
};
const readers = ["qq","wechat","telegram_reader"];
const titles: Record<string, string> = { qq: "QQ", wechat: "微信", telegram_reader: "Telegram 群聊", ai: "AI 分析", telegram: "Telegram Bot 通知" };
const methods: Record<string, string> = {qq:"官方客户端 · UIA 只读（人工绑定窗口优先；未绑定为前台单群）", wechat:"可见窗口 · 本地 OCR（人工绑定窗口优先；未绑定为前台单群）", telegram_reader:"个人账号 · 官方 API"};
const bindingLabel: Record<string, string> = {bound:"人工绑定窗口", foreground:"前台单群读取", error:"绑定读取异常", unknown:"窗口绑定未上报"};
const roomStatusLabel: Record<string, string> = {ready:"可读", waiting:"等待中", error:"读取异常", unknown:"未上报"};
const roomFaultLabel: Record<string, string> = {
  binding_missing:"窗口未绑定", window_unavailable:"窗口不可用或被遮挡", reader_exception:"读取程序异常",
  reader_error:"窗口结构异常", not_ready:"窗口未就绪", not_foreground:"非前台窗口",
  no_visible_rows:"未见消息行", invalid_reader_status:"读取状态异常",
  malformed_room:"房间 ID 格式错误", group_inaccessible:"群不可访问或会话无效",
  wrong_group_type:"不是群聊", wrong_peer:"群 ID 不匹配",
};
const delivery: Record<string, string> = { ready: "待推送", sending: "推送中", sent: "已推送", unknown: "结果未知", rejected: "推送被拒" };
const noticeStatus: Record<string, string> = { blocked: "未入待发", pending: "待发送", sending: "发送中", sent: "平台已接受", unknown: "结果未知", rejected: "平台拒绝" };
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
  const [issued, setIssued] = useState<{token: string; device_id: string; notice?: string}>();
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    // Do not let a page snapshot or back/forward cache re-show a one-time token.
    const clear = () => setIssued(undefined);
    window.addEventListener("pagehide", clear);
    return () => window.removeEventListener("pagehide", clear);
  }, []);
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
  async function setSwitch(name: "ai" | "notify" | "read", enabled: boolean) {
    setBusy(true);
    try {
      await api("/groups/switches", {[name]: enabled});
      setData(await api(listPath));
      setError("");
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  }
  async function confirmNotice(id: number) {
    setBusy(true);
    try {
      await api(`/groups/notifications/${id}/confirm`, {});
      setData(await api(listPath));
      setError("");
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  }
  async function resetDevice(key: string, version: number) {
    if (!window.confirm("解除该来源的设备/账号绑定会清空当前选群、群目录和健康状态，并同时轮换全局采集设备令牌：旧令牌立即对所有来源失效，新令牌只显示一次。即使其他来源仍在采集，也必须更新采集器配置后才能继续上报。是否继续？")) return;
    setBusy(true);
    try {
      const result = await api("/groups/device/reset", {platform: key, version});
      setIssued(undefined);
      if (result.credential?.token) {
        setIssued({token: result.credential.token, device_id: result.credential.device_id || "",
                   notice: result.credential.notice || ""});
      }
      setEditing(undefined);
      setData(await api(listPath));
      setError("");
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  }
  async function rotateCredential() {
    if (!window.confirm("轮换会立即令当前全局采集设备令牌在所有来源失效，新令牌只显示一次，关闭或刷新后无法再次查看。轮换不会解除现有设备绑定或清空已选群；解除任一来源绑定也会自动轮换该全局令牌。是否继续？")) return;
    setBusy(true);
    try {
      const result = await api("/groups/device/rotate", {version: data?.collector?.version ?? 0});
      setIssued({token: result.token, device_id: result.device_id || "",
                 notice: result.notice || ""});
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
    <section className="panel">
      <h3>群聊获客运行开关</h3>
      <div className="actions">
        <button className={data.switches?.read !== false ? "" : "secondary"} disabled={busy}
          onClick={() => setSwitch("read", !data.switches?.read)}>采集读取：{data.switches?.read !== false ? "已启用" : "已暂停"}</button>
        <button className={data.switches?.ai ? "" : "secondary"} disabled={busy}
          onClick={() => setSwitch("ai", !data.switches?.ai)}>AI 分析：{data.switches?.ai ? "已启用" : "已暂停"}</button>
        <button className={data.switches?.notify ? "" : "secondary"} disabled={busy}
          onClick={() => setSwitch("notify", !data.switches?.notify)}>自动通知：{data.switches?.notify ? "已启用" : "已暂停"}</button>
      </div>
      <small>关闭采集读取后，在线采集器在下一个心跳停止读取；离线或网络中断时最多读到本地授权租约到期。本机可运行 collector.ps1 stop 立即停止；恢复读取后保留原选群。暂停不是撤销：已选群和本地待传保留，恢复后仍可能上传有效批次；真正撤权需轮换采集设备令牌（旧令牌立即失效）或解除设备绑定（会自动轮换全局令牌），并按需取消选群。关闭 AI 后新消息保留待分析；关闭通知后新线索不再进入待发，已入队列的提醒保留，重新开启后继续。通知只发给服务端验证过的本人 Telegram 私聊。</small>
    </section>
    <section className="panel">
      <h3>采集设备凭据</h3>
      <p>{data.collector?.rotated
        ? `已轮换 · 第 ${data.collector.version} 版 · ${when(data.collector.rotated_at)}`
        : "当前使用环境变量中的初始采集令牌（尚未轮换）"}</p>
      <small>采集设备令牌是全局凭据：轮换会立即令旧令牌对所有来源失效，心跳、消息、缺口和重新绑定都必须使用新令牌；工作台不会再次显示新令牌。轮换不会解除当前设备绑定或清空已选群；解除任一来源绑定也会自动轮换该全局令牌，其他仍在采集的来源必须更新采集器配置后才能继续上报。如更换设备，请直接解除对应来源的设备/账号绑定：解除会自动轮换全局令牌并只显示一次新令牌，再用新令牌配置新设备；仅需轮换而不更换绑定时，再使用上方按钮，先轮换后解除会让前一个新令牌再次失效。设备标识仍由服务端 COLLECTOR_DEVICE_ID 与采集器配置保持一致：{data.collector?.device_id || "未配置"}；任一来源对设备标识或账号的排他校验不变。</small>
      <div className="actions">
        <button className="secondary" disabled={busy} onClick={rotateCredential}>轮换采集设备令牌</button>
      </div>
      {issued && <div className="credential-once" role="alert">
        <p><strong>新采集令牌仅显示这一次。</strong>请立即更新采集器配置并妥善保存；关闭本提示或刷新页面后将无法再次查看，只能重新轮换。不要粘贴到聊天、工单、日志或浏览器存储。</p>
        <p>{issued.notice || "采集设备令牌为全局凭据：旧令牌立即对所有来源失效，新令牌仅本次返回；请立即更新采集器配置。"}</p>
        {issued.device_id && <label>设备标识（服务端 COLLECTOR_DEVICE_ID）<input readOnly autoComplete="off" spellCheck={false} value={issued.device_id} onFocus={e => e.currentTarget.select()} /></label>}
        <label>新采集令牌（仅显示一次）<input readOnly autoComplete="off" spellCheck={false} value={issued.token} onFocus={e => e.currentTarget.select()} /></label>
        <div className="actions"><button disabled={busy} onClick={() => setIssued(undefined)}>我已保存，关闭</button></div>
      </div>}
    </section>
    <p className="muted">通知队列：待发 {data.notifications?.pending || 0} · 平台接受 {data.notifications?.sent || 0} · 待本人确认 {data.notifications?.unconfirmed || 0} · 结果未知 {data.notifications?.unknown || 0} · 未入待发 {data.notifications?.blocked || 0}</p>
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
            <small>{source?.device_id ? <>设备 {source.device_id} · 账号 {source.account || "未上报"}<br/>上次心跳 {when(source.checked)}</> : "请先在本机配置测试群并上报列表。"}</small>
            {key !== "telegram_reader" && <small>{bindingLabel[source?.binding_mode || "unknown"]} · 已绑定 {source?.bound_rooms?.length || 0} 个窗口</small>}
            <div className="actions">
              <button className="secondary" disabled={!count || busy} onClick={() => {
                setQuery(""); setEditing({key, version:source.version, ids:source.selected});
              }}>选择群聊 · 已选 {source?.selected?.length || 0} / {count}</button>
              {source?.device_id && <button className="text" disabled={busy}
                onClick={() => resetDevice(key, source.version)}>解除设备/账号绑定</button>}
            </div>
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
          {key === "telegram" && source?.bound && <small>私聊已绑定 · 高置信线索即时提醒，活跃时每 30 分钟一条汇总 · 自动通知{data.switches?.notify ? "已启用" : "已暂停"}。{source.report}</small>}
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
        const source = sources[key], stat = source.stats?.[id], gap = source.gaps?.[id], health = source.health?.[id];
        const bound = source.bound_rooms?.includes(id) ? "已绑定" : source.binding_mode === "bound" ? "未绑定" : source.binding_mode === "foreground" ? "前台读取" : source.binding_mode === "error" ? "读取异常" : "未上报";
        return <div key={key+id}><p><strong>{titles[key]} · {source.groups[id]?.name || id}</strong> · 今日采集 {stat?.today || 0}
          {" · 待审 "+(stat?.pending || 0)+" · 累计线索 "+(stat?.leads || 0)}
          {gap?.count ? " · 读取缺口 "+gap.count+"（最近 "+when(gap.last)+"）" : ""}
          {stat?.oldest && " · 最久等待 "+Math.max(0,Math.floor((Date.now()-Date.parse(stat.oldest))/1000))+" 秒"}</p>
          <small>{bound} · 读取状态 {roomStatusLabel[health?.status || "unknown"] || health?.status || "未上报"}
            {health?.fault ? "（" + (roomFaultLabel[health.fault] || health.fault) + "）" : ""}
            {" · 最近尝试 "+(health?.last_attempt ? when(health.last_attempt) : "未上报")}
            {" · 最近读屏 "+(health?.last_read ? when(health.last_read) : "未上报")}
            {" · 最近新消息 "+(health?.last_new ? when(health.last_new) : "未上报")}
            {" · 本机积压 "+(health?.pending ?? "未上报")}
            {" · 基线 "+(health?.baseline ? "已建" : "未建")}</small></div>;
      }))}
    </details>
    <p className="muted">QQ 和微信支持人工确认的绑定窗口读取；未绑定时仍只读当前前台单群。绑定窗口必须可见且不被遮挡，最小化、布局变化或身份不一致会等待/报错；采集器不会自动激活、置顶、切换、点击或写入窗口。微信文字和发言人需人工核对。群消息可交给模型分析，高置信线索会即时提醒，30 分钟摘要只在有活动时发送。QQ/微信的昵称和 OCR 文本仅用于显示，不作为唯一客户身份，也不能保证同一人跨消息合并。请在官方客户端手动跟进。</p>
    <p className="muted">本人通知通道：Telegram Bot 私聊（已启用时由服务端本人绑定校验）；工作台“待本人确认”统计平台已接受但尚未确认的线索提醒。经核对当前官方开放能力，未找到向个人 QQ「我的电脑」或微信「文件传输助手」仅发给本人的程序化通知接口，这两条通道保持未启用；可选独立桌面提醒也未启用。采集器不写入 QQ/微信，不代发消息。</p>
    {counts.review > 0 && <p className="error">{counts.review} 条消息的模型调用或证据校验异常，请核对模型设置和调用记录。</p>}
    <section className="panel">
      <h2>全部候选发言 · {data.total} 条</h2>
      <p>共 {data.total} 条需求线索；稳定身份 {data.customers} 人，昵称/OCR 身份未核实 {data.unverified_leads || 0} 条。QQ 昵称和微信 OCR 文本不作为唯一客户身份。</p>
      {data.total > 100 && <div className="actions">
        <button disabled={page <= 1} onClick={() => setPage(page-1)}>上一页</button>
        <span>第 {data.page} / {Math.ceil(data.total/100)} 页</span>
        <button disabled={page*100 >= data.total} onClick={() => setPage(page+1)}>下一页</button></div>}
      {!leads.length && <p className="muted">还没有匹配的需求。在本机接入采集器、选群并配置模型后，识别结果会显示在这里。</p>}
      {leads.map(l => <article className="group-lead" key={l.lead_id}>
        <div><strong>{l.label}</strong>{l.sender_verified ? " · " + l.sender : " · 身份未核实"}<small>{titles[l.platform]} / {l.room} · {when(l.published)}</small></div>
        <div><strong>{l.reason}</strong><p>“{l.evidence}”</p></div>
        <div>{l.notification ? <>
          <span>{noticeStatus[l.notification.status] || l.notification.status}</span>
          {l.notification.accepted_at && <small>平台接受 {when(l.notification.accepted_at)}</small>}
          {l.notification.confirmed_at
            ? <small>本人已确认 {when(l.notification.confirmed_at)}</small>
            : l.notification.status === "sent" && <button className="text" disabled={busy}
                onClick={() => l.notification && confirmNotice(l.notification.id)}>确认本人已收到</button>}
        </> : delivery[l.state]}
          <button className="text" onClick={() => openLead(l.lead_id)}>线索 #{l.lead_id}</button></div>
      </article>)}
    </section>
  </div>;
}

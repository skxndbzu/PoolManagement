import { useEffect, useState } from "react";

type Prompt = { text: string; default: string; version: number };
type Revision = { version: number; text: string; action: string; created_at: string; current: boolean };
type API = (path: string, body?: unknown, method?: string) => Promise<any>;
const names = {groups:"群聊获客（QQ / 微信 / Telegram）", public:"公开来源分析"};
const actionNames: Record<string, string> = {default:"默认", snapshot:"历史快照", save:"保存", rollback:"回滚"};
const when = (date: string) => date ? new Date(date).toLocaleString("zh-CN", { hour12: false }) : "时间未知";

export function PromptSettings({api}: {api: API}) {
  const [rows, setRows] = useState<Record<string, Prompt>>({});
  const [drafts, setDrafts] = useState<Record<string,string>>({});
  const [history, setHistory] = useState<Revision[]>([]);
  const [scope, setScope] = useState<keyof typeof names>("groups");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    api("/lead-prompts").then(setRows).catch(e => setMessage(e.message));
  }, []);
  useEffect(() => {
    let active = true;
    api("/lead-prompts/" + scope + "/history").then(value => {
      if (active) setHistory(value.items);
    }).catch(e => { if (active) setMessage(e.message); });
    return () => { active = false; };
  }, [scope, rows[scope]?.version]);
  const row = rows[scope];
  const draft = drafts[scope] ?? row?.text ?? "";
  async function save() {
    setBusy(true);
    try {
      const saved = await api("/lead-prompts/" + scope, {text:draft, version:row.version}, "PUT");
      setRows({...rows, [scope]:saved});
      setMessage("已保存，下次分析生效。");
    } catch(e) { setMessage((e as Error).message); }
    finally { setBusy(false); }
  }
  async function rollback(target: number) {
    if (!row || target === row.version) return;
    if (!window.confirm(`回滚到版本 ${target}？这会创建一个新版本，历史版本会保留。`)) return;
    setBusy(true);
    try {
      const saved = await api("/lead-prompts/" + scope + "/rollback",
        {version: row.version, target_version: target}, "POST");
      setRows({...rows, [scope]: saved});
      setDrafts({...drafts, [scope]: saved.text});
      setMessage(`已回滚到版本 ${target}，并创建新版本 ${saved.version}。`);
    } catch(e) { setMessage((e as Error).message); }
    finally { setBusy(false); }
  }
  return <section className="panel">
    <h2>获客提示词</h2>
    <label>分析场景<select value={scope} disabled={busy} onChange={e => {
      setScope(e.target.value as keyof typeof names); setHistory([]); setMessage("");
    }}>{Object.entries(names).map(([key,name])=><option key={key} value={key}>{name}</option>)}</select></label>
    {row && <>
      <p>可修改目标客户、筛选条件和证据要求。请保留 JSON 输出格式，以便塔台解析分析结果。</p>
      <label>系统提示词<textarea rows={18} maxLength={24000} value={draft} disabled={busy}
        onChange={e=>{setDrafts({...drafts,[scope]:e.target.value}); setMessage("");}} /></label>
      <small>{draft !== row.text ? "有未保存的修改" : row.version ? "已保存 · 版本 " + row.version : "当前使用默认提示词"}</small>
      <div className="actions">
        <button disabled={busy || !draft.trim() || draft === row.text} onClick={save}>保存提示词</button>
        <button className="secondary" disabled={busy || draft === row.default}
          onClick={()=>{setDrafts({...drafts,[scope]:row.default});setMessage("已载入默认提示词，点击保存后生效。");}}>载入默认提示词</button>
      </div>
      {history.length > 0 && <details>
        <summary>提示词历史 · {history.length} 个版本</summary>
        <p>回滚会创建新版本并保留全部历史，不影响其他分析场景。</p>
        {history.slice(0, 20).map(rev => <article key={rev.version}>
          <div><strong>版本 {rev.version}</strong>{rev.current ? " · 当前" : ""}
            <small>{actionNames[rev.action] || rev.action} · {when(rev.created_at)}</small></div>
          <p>{rev.text.slice(0, 180)}{rev.text.length > 180 ? "…" : ""}</p>
          {!rev.current && <button className="text" disabled={busy}
            onClick={() => rollback(rev.version)}>回滚到此版本</button>}
        </article>)}
      </details>}
    </>}
    <p role="status">{message || (!row ? "正在读取提示词…" : "")}</p>
  </section>;
}

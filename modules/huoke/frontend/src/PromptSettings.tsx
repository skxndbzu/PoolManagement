import { useEffect, useState } from "react";

type Prompt = { text: string; default: string; version: number };
type API = (path: string, body?: unknown, method?: string) => Promise<any>;
const names = {groups:"群聊获客（QQ / 微信 / Telegram）", public:"公开来源分析"};

export function PromptSettings({api}: {api: API}) {
  const [rows, setRows] = useState<Record<string, Prompt>>({});
  const [drafts, setDrafts] = useState<Record<string,string>>({});
  const [scope, setScope] = useState<keyof typeof names>("groups");
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    api("/lead-prompts").then(setRows).catch(e => setMessage(e.message));
  }, []);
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
  return <section className="panel">
    <h2>获客提示词</h2>
    <label>分析场景<select value={scope} disabled={busy} onChange={e => {
      setScope(e.target.value as keyof typeof names); setMessage("");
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
    </>}
    <p role="status">{message || (!row ? "正在读取提示词…" : "")}</p>
  </section>;
}

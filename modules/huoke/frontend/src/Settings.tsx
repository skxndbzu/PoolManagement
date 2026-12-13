import React, { useEffect, useState } from "react";
type R = Record<string, any>;
type API = (path: string, body?: unknown, method?: string) => Promise<any>;
export function OwnerAccount({
  api,
  owner,
  onLogout,
}: {
  api: API;
  owner: boolean;
  onLogout: () => void;
}) {
  const [username, setUsername] = useState(""),
    [password, setPassword] = useState(""),
    [current, setCurrent] = useState(""),
    [configured, setConfigured] = useState(false),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  useEffect(() => {
    api("/auth/status")
      .then((d) => setConfigured(d.password_configured))
      .catch((e) => setError(e.message));
  }, []);
  if (!owner) return null;
  return (
    <section className="panel">
      <h2>账号与密码</h2>
      <p>
        首次用审核令牌登录后，在这里设置你自己的账号密码。以后不必去服务器查令牌。登录会话最长
        12 小时，密码修改后旧会话失效。
      </p>
      <form
        onSubmit={async (e) => {
          e.preventDefault();
          setBusy(true);
          setError("");
          try {
            await api("/auth/setup", {
              username,
              password,
              current_password: current,
            });
            setPassword("");
            setCurrent("");
            onLogout();
          } catch (e) {
            setError((e as Error).message);
          } finally {
            setBusy(false);
          }
        }}
      >
        <label>
          用户名
          <input
            autoComplete="username"
            minLength={3}
            maxLength={64}
            pattern="[a-zA-Z0-9_.\-]+"
            required
            value={username}
            onChange={(e) => setUsername(e.target.value)}
          />
        </label>
        {configured && (
          <label>
            当前密码
            <input
              type="password"
              autoComplete="current-password"
              required
              value={current}
              onChange={(e) => setCurrent(e.target.value)}
            />
          </label>
        )}
        <label>
          新密码（至少 12 个字符）
          <input
            type="password"
            autoComplete="new-password"
            required
            minLength={12}
            maxLength={128}
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </label>
        <button disabled={busy}>保存并重新登录</button>
      </form>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <p className="muted">
        当前 IP 入口使用 HTTP，连接未加密。也可继续通过 SSH 隧道访问本地入口。
      </p>
    </section>
  );
}

const initial = {
  name: "",
  base_url: "",
  model: "gpt-6.1-sol",
  api_key: "",
  allow_http: false,
  version: 0,
};
export function ModelSettings({ api, owner }: { api: API; owner: boolean }) {
  const [providers, setProviders] = useState<R[]>([]),
    [edit, setEdit] = useState<R | null>(null),
    [error, setError] = useState(""),
    [note, setNote] = useState(""),
    [busy, setBusy] = useState(false),
    [models, setModels] = useState<string[]>([]);
  const [catalog, setCatalog] = useState<R | null>(null);
  const [route, setRoute] = useState({channel_id:"",model:"",api_key:""});
  const load = async () => {
    const services = await api("/providers");
    setProviders(services);
    if (!owner) return;
    const result = await api("/providers/newapi");
    setCatalog(result);
    const p = services.find((item:R) => item.id === result.selection.provider);
    if (p) setRoute({channel_id:String(result.selection.channel_id),model:p.model,api_key:""});
  };
  const choices = catalog?.channels.find((c:R) => String(c.id) === route.channel_id)?.models || [];
  useEffect(() => {
    load().catch((e) => setError(e.message));
  }, []);
  async function action(fn: () => Promise<any>, msg: string) {
    setBusy(true);
    setError("");
    setNote("");
    try {
      await fn();
      await load();
      setNote(msg);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="panel">
      <div className="section-title">
        <h2>获客分析模型</h2>
        {owner && (
          <button
            onClick={() => {
              setEdit({ ...initial });
              setModels([]);
            }}
          >
            添加其他模型服务
          </button>
        )}
      </div>
      <p>
        先保存服务，验证模型列表，再启用。群聊每半小时扫描一次，按约 10 万输入 Token 分批审核。公开来源每小时最多分析 100
        条符合优先分析条件的候选，约每 36 秒调度一条。
      </p>
      {owner && catalog && <form onSubmit={e => {
        e.preventDefault();
        action(async () => {
          await api("/providers/newapi", {...route, channel_id:Number(route.channel_id), version:catalog.version});
        }, "已启用选定的 New API 渠道和模型");
      }}>
        <h3>New API 渠道与模型</h3>
        <div className="filters">
          <label>已启用渠道<select required value={route.channel_id} onChange={e=>
            setRoute({...route,channel_id:e.target.value,model:""})}>
            <option value="">选择渠道</option>{catalog.channels.map((c:R)=>
            <option key={c.id} value={c.id}>#{c.id} · {c.name}</option>)}</select></label>
          <label>分析模型<select required disabled={!route.channel_id} value={route.model} onChange={e=>
            setRoute({...route,model:e.target.value})}>
            <option value="">选择模型</option>{choices.map((m:string)=>
            <option key={m} value={m}>{m}</option>)}</select></label>
        </div>
        <label>New API 推理令牌<input type="password" autoComplete="new-password" value={route.api_key}
          placeholder={catalog.selection.provider ? "已保存，留空继续使用" : "管理员账号签发的 sk- 令牌"}
          required={!catalog.selection.provider} onChange={e=>setRoute({...route,api_key:e.target.value})}/></label>
        <button disabled={busy || !choices.includes(route.model)}>验证并启用</button>
      </form>}
      {providers.map((p) => (
        <div className="provider" key={p.id}>
          <div className="section-title">
            <h3>
              {p.name} · {p.model}
            </h3>
            <span className="badge">{p.active ? "当前使用" : "未启用"}</span>
          </div>
          <p>
            {p.base_url} · 密钥{p.key_configured ? "已安全保存" : "未配置"}
          </p>
          <p>
            接口验证：{p.probe_status} · 分析：
            {p.analysis_verified ? "真实样本已验证" : "尚未验证"}
          </p>
          {owner && p.id !== catalog?.selection.provider && (
            <div className="actions">
              <button
                className="secondary"
                disabled={busy}
                onClick={() => {
                  setEdit({ ...p, api_key: "" });
                  setModels([]);
                }}
              >
                编辑
              </button>
              <button
                className="secondary"
                disabled={busy}
                onClick={() =>
                  action(async () => {
                    const d = await api("/providers/" + p.id + "/probe", {});
                    setModels(d.models);
                    if (d.status !== "models_verified")
                      throw Error("验证结果：" + d.status);
                  }, "模型列表验证成功，尚不代表推理成功")
                }
              >
                验证模型列表
              </button>
              <button
                disabled={
                  busy || p.active || p.probe_status !== "models_verified"
                }
                onClick={() =>
                  action(
                    () => api("/providers/" + p.id + "/activate", {}),
                    "已切换后续分析使用的服务",
                  )
                }
              >
                启用此配置
              </button>
            </div>
          )}
        </div>
      ))}
      {!providers.length && <p className="muted">尚未保存动态模型服务。</p>}
      {edit && (
        <form
          onSubmit={(e) => {
            e.preventDefault();
            action(async () => {
              const {
                name,
                base_url,
                model,
                api_key,
                allow_http,
                version,
              } = edit;
              await api(
                edit.id ? "/providers/" + edit.id : "/providers",
                {
                  name,
                  base_url,
                  model,
                  api_key,
                  allow_http,
                  version,
                },
                edit.id ? "PUT" : "POST",
              );
              setEdit(null);
            }, "已保存。配置变更后需要重新验证并启用。");
          }}
        >
          <h3>{edit.id ? "编辑模型服务" : "新增模型服务"}</h3>
          <label>
            名称
            <input
              required
              value={edit.name}
              onChange={(e) => setEdit({ ...edit, name: e.target.value })}
            />
          </label>
          <label>
            API 地址（包含 /v1）
            <input
              required
              type="url"
              placeholder="https://service.example/v1"
              value={edit.base_url}
              onChange={(e) => setEdit({ ...edit, base_url: e.target.value })}
            />
          </label>
          <label className="check">
            <input
              type="checkbox"
              checked={edit.allow_http}
              onChange={(e) =>
                setEdit({ ...edit, allow_http: e.target.checked })
              }
            />
            允许使用 HTTP 上游（不加密）
          </label>
          <label>
            模型 ID
            <input
              required
              list="available-models"
              value={edit.model}
              onChange={(e) => setEdit({ ...edit, model: e.target.value })}
            />
            <datalist id="available-models">
              {models.map((m) => (
                <option key={m}>{m}</option>
              ))}
            </datalist>
          </label>
          <label>
            {edit.id ? "替换密钥（留空保留原值）" : "API 密钥"}
            <input
              type="password"
              autoComplete="new-password"
              required={!edit.id}
              value={edit.api_key}
              onChange={(e) => setEdit({ ...edit, api_key: e.target.value })}
            />
          </label>
          <div className="actions">
            <button disabled={busy}>保存配置</button>
            <button
              type="button"
              className="secondary"
              onClick={() => setEdit(null)}
            >
              取消
            </button>
          </div>
        </form>
      )}
      {models.length > 0 && !edit && (
        <details>
          <summary>服务返回的模型列表</summary>
          <p>{models.join("、")}</p>
        </details>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {note && <p className="success">{note}</p>}
    </section>
  );
}

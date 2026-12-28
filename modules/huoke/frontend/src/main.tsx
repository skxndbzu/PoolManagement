import React, { useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import "./style.css";
import "./workbench.css";
import {
  Today,
  CustomerWorkspace,
  Metrics,
  DiscoverySources,
} from "./Workspace";
import { OwnerAccount, ModelSettings } from "./Settings";
import { PromptSettings } from "./PromptSettings";
import { GroupInbox } from "./GroupInbox";
import { SocialChannels } from "./SocialChannels";

type Row = Record<string, any>;
const pages = {
  today: { title: "今日待办", description: "核实新需求，处理待回复和到期跟进。" },
  groups: { title: "群聊获客", description: "选择采集群，核对 AI 识别的需求和 Telegram 推送状态。" },
  leads: { title: "线索库", description: "查找线索、核对原文与联系方式，记录跟进。" },
  review: { title: "消息审核", description: "逐条核对联系人和草稿，跟踪提交结果。群聊由你手动跟进。" },
  channels: { title: "采集渠道", description: "查看平台接入方式、采集配置与实际运行结果。" },
  settings: { title: "工作台设置", description: "管理独立账号、分析模型和获客统计。" },
};
type Page = keyof typeof pages;
const channelSections = [["sources", "公开来源"], ["social", "社交与导入"], ["runs", "运行记录"], ["audit", "审计事件"]];
const settingSections = [["account", "账号与权限"], ["model", "分析模型"], ["prompts", "获客提示词"], ["product", "产品信息"], ["metrics", "效果统计"]];
const names: Row = {
  pending_review: "待审核",
  approved: "已确认",
  queued: "排队中",
  sending: "发送中",
  submitted: "已提交",
  sent: "发送成功",
  failed: "失败",
  unknown: "结果未知",
  cancelled: "已取消",
  simulated: "模拟完成",
};
const date = (v: string) =>
  v
    ? new Date(v).toLocaleString("zh-CN", {
        timeZone: "Asia/Shanghai",
        hour12: false,
      })
    : "尚无记录";
const badge = (text: string) => <span className="badge">{text}</span>;
const link = (url: string, label = "查看原文 ↗") =>
  /^https?:\/\//.test(url) ? (
    <a href={url} target="_blank" rel="noreferrer">
      {label}
    </a>
  ) : (
    <span>链接不可用</span>
  );

// A local demo uses the workbench's own authentication and never forwards Java credentials.
const towerEntry = import.meta.env.BASE_URL === '/huoke/' && location.pathname === '/huoke/embed'
  && new URLSearchParams(location.search).get("auth") !== "local";

function App() {
  const [tower, setTower] = useState<boolean | null>(towerEntry ? true : null);
  const [loginMode, setLoginMode] = useState("password");
  const [username, setUsername] = useState("");
  const [passwordConfigured, setPasswordConfigured] = useState(false);
  const [bucket, setBucket] = useState("");
  const [token, setToken] = useState(""),
    [entry, setEntry] = useState(""),
    [page, setPage] = useState<Page>("today");
  const [section, setSection] = useState("sources");
  const [overview, setOverview] = useState<Row | null>(null),
    [messages, setMessages] = useState<Row[]>([]),
    [activity, setActivity] = useState<Row>({ events: [], runs: [] });
  const [error, setError] = useState(""),
    [note, setNote] = useState(""),
    [busy, setBusy] = useState(false),
    [selected, setSelected] = useState<Row | null>(null);
  const [edit, setEdit] = useState<Row | null>(null),
    [contact, setContact] = useState({
      address: "",
      source_url: "",
      basis: "",
    });
  const [feedback, setFeedback] = useState(""),
    [takeover, setTakeover] = useState(false),
    [review, setReview] = useState<Row | null>(null);
  async function api(
    path: string,
    body?: unknown,
    method = "POST",
    authToken = token,
  ) {
    if (tower) authToken = sessionStorage.getItem("poolguard-token") || "";
    const request = () => fetch(`${import.meta.env.BASE_URL}api${path}`, {
      ...(tower ? { redirect: "error" as const, credentials: "omit" as const } : {}),
      method: body === undefined ? "GET" : method,
      headers: {
        ...(authToken ? { Authorization: `Bearer ${authToken}` } : {}),
        "Content-Type": "application/json",
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    let r = await request();
    if (body === undefined) {
      for (const delay of [1500, 4000, 10000, 20000]) {
        if (![500, 502, 503, 504].includes(r.status)) break;
        await new Promise(resolve => setTimeout(resolve, delay));
        r = await request();
      }
    }
    if (tower && r.status === 401) {
      setOverview(null);
      throw Error("请先登录青鸟塔台，再进入获客工作台。");
    }
    if (!r.headers.get("content-type")?.includes("application/json"))
      throw Error("工作台请求失败（HTTP " + r.status + "），请刷新重试。");
    const data = await r.json();
    if (!r.ok)
      throw Error(
        typeof data.detail === "string"
          ? data.detail
          : JSON.stringify(data.detail),
      );
    return data;
  }
  async function refresh(authToken = token) {
    const [o, m, a] = await Promise.all([
      api("/overview", undefined, "GET", authToken),
      api("/messages", undefined, "GET", authToken),
      api("/activity", undefined, "GET", authToken),
    ]);
    setOverview(o);
    setMessages(m);
    setActivity(a);
    setError(old => old.startsWith('工作台请求失败') ? '' : old);
  }
  async function act(fn: () => Promise<unknown>, success = "已保存") {
    setBusy(true);
    setError("");
    setNote("");
    try {
      await fn();
      await refresh();
      setNote(success);
    } catch (e) {
      setError(String((e as Error).message));
    } finally {
      setBusy(false);
    }
  }
  async function openLead(id: number) {
    const l = await api("/leads/" + id);
    setSelected(l);
    setFeedback(l.feedback);
    setTakeover(l.human_takeover);
    setEdit(null);
  }
  const navigate = (p: Page) => {
    setPage(p);
    setSection(p === "settings" ? (tower ? "model" : "account") : "sources");
    setError("");
    setNote("");
    setSelected(null);
    setEdit(null);
    setReview(null);
    window.scrollTo(0, 0);
  };
  useEffect(() => {
    if (!overview) return;
    let active = true;
    let timer = window.setTimeout(poll, 15000);
    async function poll() {
      try { await refresh(); }
      catch (e) { if (active) setError((e as Error).message); }
      if (active) timer = window.setTimeout(poll, 15000);
    }
    return () => { active = false; clearTimeout(timer); };
  }, [token, !!overview]);
  useEffect(() => {
    if (towerEntry) return;
    api("/auth/mode").then(d => {
      if (typeof d.tower !== "boolean") throw Error("鉴权配置无效");
      setTower(d.tower);
    }).catch(e => setError(e.message));
  }, []);
  useEffect(() => {
    if (tower === null) return;
    if (tower) {
      refresh().catch(e => setError(e.message));
      return;
    }
    api("/auth/status")
      .then((d) => {
        setPasswordConfigured(d.password_configured);
        setLoginMode(d.password_configured ? "password" : "token");
      })
      .catch(() => {});
    refresh().catch(() => {});
  }, [tower]);
  const owner = overview?.role === "reviewer";
  const embedded = location.pathname === `${import.meta.env.BASE_URL}embed`;
  const towerLink = import.meta.env.BASE_URL === "/huoke/" && !embedded ? (
    <a href="/">← 返回青鸟塔台</a>
  ) : null;
  if (!overview && tower === false)
    return (
      <main className={embedded ? "login embedded-login" : "login"}>
        {towerLink}
        {!embedded && <div className="brand-mark">青</div>}
        {!embedded && <p className="eyebrow">BLUEBIRD / ACQUISITION</p>}
        {embedded ? <h2>登录获客工作台</h2> : <h1>
          让每次联系
          <br />
          都有据可依。
        </h1>}
        <p>{embedded ? '获客工作台保留独立登录和审核权限。' : '从真实需求开始，逐条审核，再建立有价值的对话。'}</p>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            setBusy(true);
            (async () => {
              if (loginMode === "password") {
                await api("/auth/login", { username, password: entry });
                await refresh("");
              } else await refresh(entry);
            })()
              .then(() => {
                setToken(loginMode === "token" ? entry : "");
                setEntry("");
                navigate("today");
                setSelected(null);
                setError("");
              })
              .catch((e) => setError(e.message))
              .finally(() => setBusy(false));
          }}
        >
          <div className="actions">
            <button
              type="button"
              className="secondary"
              onClick={() => setLoginMode("password")}
            >
              账号密码
            </button>
            <button
              type="button"
              className="secondary"
              onClick={() => setLoginMode("token")}
            >
              首次使用 / 令牌登录
            </button>
          </div>
          {loginMode === "password" && (
            <label>
              用户名
              <input
                autoComplete="username"
                required
                value={username}
                onChange={(e) => setUsername(e.target.value)}
              />
            </label>
          )}
          {!passwordConfigured && (
            <p className="muted">
              首次使用请用审核令牌登录，再到“工作台设置 → 账号与权限”设置账号密码。
            </p>
          )}
          <label>
            {loginMode === "password" ? "密码" : "工作台访问令牌"}
            <input
              type="password"
              autoComplete={
                loginMode === "password" ? "current-password" : "off"
              }
              value={entry}
              onChange={(e) => setEntry(e.target.value)}
              required
              placeholder={
                loginMode === "password"
                  ? "输入你设置的密码"
                  : "输入运维或人工审核令牌"
              }
            />
          </label>
          <button disabled={busy}>进入工作台 →</button>
        </form>
        {error && (
          <div role="alert" className="error">
            {error}
          </div>
        )}
        <small>令牌仅保存在页面内存；账号登录使用 12 小时会话</small>
      </main>
    );
  const current = pages[page];
  const sections = page === "channels" ? channelSections : page === "settings" ? settingSections.filter(([k]) => (!tower || k !== "account") && (owner || k !== "prompts")) : null;
  const pendingReviews = messages.filter((m) => m.status === "pending_review").length;
  return (
    <div className="workbench">
      <header className="workbench-bar">
        {!embedded && <div className="workbench-brand">青鸟获客 {towerLink}</div>}
        <nav className="workbench-nav" aria-label="获客工作台">
          {(Object.keys(pages) as Page[]).filter(k => owner || k !== "groups").map((key) => (
            <button key={key} aria-current={page === key ? "page" : undefined} onClick={() => {
              setBucket("");
              navigate(key);
            }}>
              {pages[key].title}{key === "review" && pendingReviews > 0 && <span className="nav-count">{pendingReviews}</span>}
            </button>
          ))}
        </nav>
        {tower === false && <button className="text workbench-exit" onClick={() => {
          api("/auth/logout", {}).finally(() => {
            setToken("");
            setOverview(null);
          });
        }}>退出<span className="sr-only">工作台</span></button>}
      </header>
      <main className="workbench-content" aria-labelledby="workbench-heading">
        <div className="page-heading workbench-heading">
          <div>
            <h1 id="workbench-heading">{current.title}</h1>
            <p className="muted">{current.description}</p>
          </div>
          {overview && <span className="workbench-role">{owner ? "所有者审核" : "运维权限"}</span>}
        </div>
        {!overview && <div role="status">{error || "正在加载工作台数据…"}
          {error && (error.includes("请先登录") ? <a href="/?from=huoke#huoke" target="_top">返回塔台登录</a> :
            <button onClick={() => refresh().catch(e => setError(e.message))}>重试</button>)}</div>}
        {overview && <>
        {sections && <nav className="section-nav" aria-label="页面分区">
          {sections.map(([key, title]) => (
            <button key={key} aria-current={section === key ? "true" : undefined} onClick={() => {
              setSection(key);
              setError("");
              setNote("");
            }}>{title}</button>
          ))}
        </nav>}
        {page === "review" && <div className="review-controls">
          <div>
            <strong>{overview.real_send_enabled ? "真实邮件已启用" : "真实发送关闭"} · {overview.paused ? "队列已暂停" : "队列未暂停"}</strong>
            <p className="muted">逐条确认；模拟不外发，邮件提交不等于送达。</p>
          </div>
          <button className={overview.paused ? "secondary" : "danger"}
            disabled={busy || (!owner && overview.paused)}
            onClick={() => act(() => api("/control/pause", { paused: !overview.paused }))}>
            {overview.paused ? "恢复已审核队列" : "暂停全部发送"}
          </button>
        </div>}
          {error && (
            <div className="error" role="alert">
              {error}
            </div>
          )}
          {note && (
            <div className="success" role="status">
              {note}
            </div>
          )}
          {page === "groups" && owner && <GroupInbox api={api} openLead={id => {navigate("leads"); act(() => openLead(id), "");}}
            configure={() => {navigate("settings"); setSection("model");}} />}
          {page === "today" && (
            <Today
              api={api}
              realSending={overview.real_send_enabled}
              openQueue={(b) => {
                setBucket(b);
                navigate("leads");
              }}
            />
          )}
          {page === "leads" && !selected && (
            <CustomerWorkspace
              api={api}
              owner={owner}
              bucket={bucket}
              onEmail={(id) => act(() => openLead(id), "")}
              realSending={overview.real_send_enabled}
              onReviewDraft={async (leadId, payload) => {
                const draft = await api(`/leads/${leadId}/draft`, payload);
                const lead = await api(`/leads/${leadId}`);
                await refresh();
                navigate("review");
                setReview({ ...draft, lead, contact: lead.contacts.find((c: Row) => c.id === draft.contact_id) });
              }}
            />
          )}
          {page === "leads" && selected && (
            <>
              <button className="text" onClick={() => setSelected(null)}>
                ← 返回线索库
              </button>
              <div className="columns detail">
                <section className="panel">
                  <p className="eyebrow">
                    {selected.source} / {selected.author}
                  </p>
                  <h2>{selected.title}</h2>
                  <p>
                    {link(selected.url)} · 发布时间{" "}
                    {date(selected.published_at)}
                  </p>
                  <pre className="source">{selected.text}</pre>
                  <div className="section-title">
                    <h2>需求判断</h2>
                    {badge(
                      selected.analysis.method === "ai"
                        ? "AI 分析"
                        : "规则初筛，非 AI",
                    )}
                  </div>
                  <p>{selected.analysis.summary}</p>
                  <p className="muted">
                    未知：{selected.analysis.unknowns?.join("、")}
                  </p>
                  <p>建议：{selected.analysis.next_action}</p>
                  <button
                    className="secondary"
                    disabled={busy}
                    onClick={() =>
                      act(async () => {
                        await api(`/leads/${selected.id}/analyze`, {});
                        await openLead(selected.id);
                      })
                    }
                  >
                    使用已配置模型分析
                  </button>
                  <hr />
                  <label>
                    人工反馈 / 退回原因
                    <textarea
                      value={feedback}
                      onChange={(e) => setFeedback(e.target.value)}
                      placeholder="记录误判、缺失证据或后续跟进信息"
                    />
                  </label>
                  <label className="check">
                    <input
                      type="checkbox"
                      checked={takeover}
                      onChange={(e) => setTakeover(e.target.checked)}
                    />
                    人工接管，阻止系统发送
                  </label>
                  <button
                    disabled={busy}
                    onClick={() =>
                      act(async () => {
                        await api(`/leads/${selected.id}/feedback`, {
                          text: feedback,
                          human_takeover: takeover,
                          status: selected.status,
                        });
                        await openLead(selected.id);
                      })
                    }
                  >
                    保存反馈
                  </button>
                </section>
                <section className="panel">
                  <h2>商务联系方式</h2>
                  <p className="muted">
                    联系方式与客户价值分开核实。未经核实不能批准发送。
                  </p>
                  {selected.contacts.map((c: Row) => (
                    <div className="contact" key={c.id}>
                      <strong>{c.address}</strong>
                      <p>{link(c.source_url, "联系方式证据 ↗")}</p>
                      <p>{c.basis}</p>
                      {badge(c.verified ? "人工已核实" : "未核实")}
                      <div className="actions">
                        {!c.verified && (
                          <button
                            disabled={busy || !owner}
                            className="secondary"
                            onClick={() =>
                              act(async () => {
                                await api(`/contacts/${c.id}/verify`, {});
                                await openLead(selected.id);
                              })
                            }
                          >
                            确认公开商务用途
                          </button>
                        )}
                        <button
                          disabled={busy}
                          className="secondary"
                          onClick={() =>
                            act(async () => {
                              await api(`/leads/${selected.id}/draft`, {
                                contact_id: c.id,
                                channel: "simulation",
                              });
                              navigate("review");
                            }, "已生成模拟渠道草稿")
                          }
                        >
                          生成模拟草稿
                        </button>
                        <button
                          disabled={busy}
                          className="text"
                          onClick={() =>
                            act(async () => {
                              await api(`/leads/${selected.id}/draft`, {
                                contact_id: c.id,
                                channel: "smtp",
                              });
                              navigate("review");
                            }, "已生成邮件草稿，尚未批准")
                          }
                        >
                          生成邮件草稿
                        </button>
                        <button
                          className="text danger-text"
                          onClick={() =>
                            act(
                              () =>
                                api("/suppressions", {
                                  address: c.address,
                                  reason: "所有者手动拒收",
                                }),
                              "已加入拒收名单",
                            )
                          }
                        >
                          加入拒收名单
                        </button>
                      </div>
                    </div>
                  ))}
                  <form
                    onSubmit={(e) => {
                      e.preventDefault();
                      act(async () => {
                        await api(`/leads/${selected.id}/contacts`, contact);
                        setContact({ address: "", source_url: "", basis: "" });
                        await openLead(selected.id);
                      });
                    }}
                  >
                    <label>
                      邮箱
                      <input
                        type="email"
                        required
                        value={contact.address}
                        onChange={(e) =>
                          setContact({ ...contact, address: e.target.value })
                        }
                      />
                    </label>
                    <label>
                      公开来源链接
                      <input
                        type="url"
                        required
                        value={contact.source_url}
                        onChange={(e) =>
                          setContact({ ...contact, source_url: e.target.value })
                        }
                      />
                    </label>
                    <label>
                      商务使用依据
                      <textarea
                        required
                        minLength={5}
                        value={contact.basis}
                        onChange={(e) =>
                          setContact({ ...contact, basis: e.target.value })
                        }
                      />
                    </label>
                    <button disabled={busy}>添加为待核实联系方式</button>
                  </form>
                </section>
              </div>
            </>
          )}
          {page === "review" && (
            <>
              <section className="panel">
                <div className="section-title">
                  <h2>逐条审核队列</h2>
                  {badge("附件暂不支持")}
                </div>
                {messages.map((m) => (
                  <article className="message" key={m.id}>
                    <div className="section-title">
                      <div>
                        <h3>{m.subject}</h3>
                        <p>
                          {m.recipient}{" "}
                          <span className="muted">
                            · 客户 #{m.lead_id} · v{m.version}
                          </span>
                        </p>
                      </div>
                      {badge(names[m.status] || m.status)}
                    </div>
                    <dl>
                      <dt>渠道 / 账号</dt>
                      <dd>
                        {m.channel === "simulation"
                          ? "模拟渠道，无外部消息"
                          : `SMTP / ${m.account || "未配置"}`}
                      </dd>
                      <dt>附件</dt>
                      <dd>无</dd>
                      <dt>发送结果</dt>
                      <dd>{m.result || "尚未发送"}</dd>
                    </dl>
                    <details><summary>预览草稿正文</summary><pre>{m.body}</pre></details>
                    {m.block_reason && (
                      <p className="warning">{m.block_reason}</p>
                    )}
                    <div className="actions">
                      <button
                        className="secondary"
                        disabled={busy}
                        onClick={() =>
                          act(async () => {
                            const l = await api("/leads/" + m.lead_id);
                            setReview({
                              ...m,
                              lead: l,
                              contact: l.contacts.find(
                                (c: Row) => c.id === m.contact_id,
                              ),
                            });
                            setEdit(null);
                          }, "")
                        }
                      >
                        查看客户与审核内容
                      </button>
                      {![
                        "sending",
                        "submitted",
                        "sent",
                        "failed",
                        "unknown",
                        "cancelled",
                        "simulated",
                      ].includes(m.status) && (
                        <>
                          <button
                            className="secondary"
                            onClick={() => {
                              setEdit({ ...m });
                              setReview(null);
                            }}
                          >
                            编辑
                          </button>
                          <button
                            className="text"
                            disabled={busy}
                            onClick={() =>
                              act(() =>
                                api(`/messages/${m.id}/cancel`, {
                                  reason: "人工跳过",
                                }),
                              )
                            }
                          >
                            跳过 / 取消
                          </button>
                        </>
                      )}
                      {m.status === "approved" && (
                        <button
                          disabled={busy || overview.paused}
                          onClick={() =>
                            act(
                              () => api(`/messages/${m.id}/queue`, {}),
                              "已进入持久化发送队列",
                            )
                          }
                        >
                          将已确认版本加入队列
                        </button>
                      )}
                    </div>
                  </article>
                ))}
                {!messages.length && (
                  <Empty
                    title="还没有待审核消息"
                    text="先在客户档案添加有来源的联系方式，再生成草稿。AI 和模板都不会自动批准。"
                  />
                )}
              </section>
              {edit && (
                <div className="modal" role="dialog" aria-label="编辑草稿">
                  <section className="panel">
                    <h2>编辑草稿 · v{edit.version}</h2>
                    <p className="warning">保存后原批准失效，必须重新审核。</p>
                    <label>
                      主题
                      <input
                        value={edit.subject}
                        maxLength={200}
                        onChange={(e) =>
                          setEdit({ ...edit, subject: e.target.value })
                        }
                      />
                    </label>
                    <label>
                      完整正文
                      <textarea
                        rows={8}
                        value={edit.body}
                        onChange={(e) =>
                          setEdit({ ...edit, body: e.target.value })
                        }
                      />
                    </label>
                    <div className="actions">
                      <button
                        disabled={busy}
                        onClick={() =>
                          act(async () => {
                            await api(
                              `/messages/${edit.id}`,
                              {
                                version: edit.version,
                                subject: edit.subject,
                                body: edit.body,
                                contact_id: edit.contact_id,
                                channel: edit.channel,
                                attachments: [],
                              },
                              "PUT",
                            );
                            setEdit(null);
                          })
                        }
                      >
                        保存新版本
                      </button>
                      <button
                        className="secondary"
                        onClick={() => setEdit(null)}
                      >
                        关闭
                      </button>
                    </div>
                  </section>
                </div>
              )}
              {review && (
                <div className="modal" role="dialog" aria-label="完整消息审核">
                  <section className="panel">
                    <h2>完整审核 · 客户 #{review.lead_id}</h2>
                    <h3>{review.lead.title}</h3>
                    <p>{link(review.lead.url, "原始需求 ↗")}</p>
                    <pre className="source">{review.lead.text}</pre>
                    <p>建议依据：{review.lead.analysis.summary}</p>
                    <p>
                      联系方式：{review.recipient} ·{" "}
                      {link(review.contact?.source_url || "", "来源 ↗")}
                    </p>
                    <p>
                      {review.contact?.basis} ·{" "}
                      {review.contact?.verified ? "已核实" : "未核实"}
                    </p>
                    <p>
                      渠道：{review.channel} / 账号：
                      {review.account || "未配置"} / 附件：无 / v
                      {review.version}
                    </p>
                    <h3>{review.subject}</h3>
                    <pre>{review.body}</pre>
                    {review.block_reason && (
                      <p className="warning">{review.block_reason}</p>
                    )}
                    <div className="actions">
                      {review.status === "pending_review" && (
                        <button disabled={busy || !owner || !!review.block_reason || overview.paused}
                          onClick={() => act(async () => {
                            await api(`/messages/${review.id}/approve`, {
                              version: review.version,
                              content_hash: review.content_hash,
                              queue_now: true,
                            });
                            setReview(null);
                          }, "已确认并加入发送队列")}>
                          确认收件人和全文并排队
                        </button>
                      )}
                      <button
                        disabled={
                          busy ||
                          !owner ||
                          !!review.block_reason ||
                          review.status !== "pending_review"
                        }
                        onClick={() =>
                          act(async () => {
                            await api(`/messages/${review.id}/approve`, {
                              version: review.version,
                              content_hash: review.content_hash,
                            });
                            setReview(null);
                          }, "已确认这个具体内容版本；尚未加入发送队列")
                        }
                      >
                        仅确认，稍后排队
                      </button>
                      <button
                        className="secondary"
                        onClick={() => setReview(null)}
                      >
                        返回
                      </button>
                    </div>
                  </section>
                </div>
              )}
            </>
          )}
          {page === "channels" && section === "social" && <SocialChannels key="social" api={api} owner={owner} group="social" />}
          {page === "channels" && section === "sources" && (
            <>
              <DiscoverySources api={api} />
              <section className="panel">
                <div className="section-title">
                  <div>
                    <p className="eyebrow">SOURCE 01</p>
                    <h2>Hacker News · Ask</h2>
                  </div>
                  {badge(
                    activity.runs.some((r: Row) => r.channel === "hackernews" && r.status === "success")
                      ? "读取已验证"
                      : "读取待验证",
                  )}
                </div>
                <p>
                  官方公开
                  API，小批量需求筛选。英文社区仅用于验证采集流程，国内客户适配尚待评估。
                </p>
                <div className="capabilities">
                  读取公开帖子 ✓ <span>商务联系方式：人工核实</span>
                  <span>主动联系 / 回复：不支持</span>
                </div>
                <p className="muted">
                  每小时最多读取一批新条目；已处理 ID
                  命中缓存。发布时间保留，不把旧需求当作新需求。
                </p>
                <button
                  disabled={busy}
                  onClick={() =>
                    act(
                      () => api("/sources/hackernews/sync", {}),
                      "采集已排队，结果会在任务记录中更新",
                    )
                  }
                >
                  运行一次小规模采集
                </button>{" "}
                <a
                  href="https://github.com/HackerNews/API"
                  target="_blank"
                  rel="noreferrer"
                >
                  官方资料 ↗
                </a>
              </section>
              <div className="channel-group"><SocialChannels key="public" api={api} owner={owner} group="public" /></div>
            </>
          )}
          {page === "channels" && section === "runs" && (
              <section className="panel">
                <h2>采集运行记录</h2>
                {activity.runs.length === 0 ? <Empty title="暂无采集运行记录" text="渠道执行后，实际读取和筛选结果会显示在这里。" /> : (
                <div className="table-wrap">
                  <table>
                    <thead>
                      <tr>
                        <th>开始时间</th>
                        <th>渠道</th>
                        <th>状态</th>
                        <th>实际处理结果</th>
                      </tr>
                    </thead>
                    <tbody>
                      {activity.runs.map((r: Row) => (
                        <tr key={r.id}>
                          <td>{date(r.started_at)}</td>
                          <td>{r.channel}</td>
                          <td>{r.status}</td>
                          <td>
                            新增 {r.stats.new_leads ?? "—"} · 过滤{" "}
                            {r.stats.filtered ?? "—"} · 缓存{" "}
                            {r.stats.cache_hits ?? "—"}
                            <small>{r.error}</small>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                )}
              </section>
          )}
          {page === "channels" && section === "audit" && (
              <section className="panel">
                <h2>审计事件</h2>
                {activity.events.length === 0 && <Empty title="暂无审计事件" text="配置更新、审核等操作会在这里留下记录。" />}
                {activity.events.map((e: Row) => (
                  <div className="event" key={e.id}>
                    <span>{date(e.created_at)}</span>
                    <strong>{e.kind}</strong>
                    <small>
                      #{e.entity} {JSON.stringify(e.detail)}
                    </small>
                  </div>
                ))}
              </section>
          )}
          {page === "settings" && section === "prompts" && owner && <PromptSettings api={api} />}
          {page === "settings" && section === "model" && <ModelSettings api={api} owner={owner} />}
          {page === "settings" && section === "account" && (
              <OwnerAccount
                api={api}
                owner={owner}
                onLogout={() => {
                  setToken("");
                  setOverview(null);
                  setLoginMode("password");
                  setPasswordConfigured(true);
                }}
              />
          )}
          {page === "settings" && section === "metrics" && <Metrics api={api} />}
          {page === "settings" && section === "product" && (
            <div className="columns">
              <section className="panel">
                <h2>已确认产品事实</h2>
                <p>{overview.product.description}</p>
                <p className="muted">
                  依据：{overview.product.evidence} · v
                  {overview.product.version}
                </p>
                <h3>仍待确认</h3>
                <p>{overview.product.unknown.join("、")}</p>
                <hr />
                <h2>接入状态</h2>
                {Object.entries(overview.integrations).map(([key, value]) => (
                  <div className="config-row" key={key}>
                    <span>
                      {
                        {
                          ai: "AI 分析",
                          smtp: "邮件发送",
                          inbox: "收件同步",
                          conversion: "转化事件",
                        }[key]
                      }
                    </span>
                    {badge(
                      value === "not_configured"
                        ? "待配置"
                        : value === "not_connected"
                          ? "未接通"
                          : value === "auth_verified_send_unverified"
                            ? "TLS/认证已验证，发送未验证"
                            : value === "auth_check_failed"
                              ? "认证检查失败"
                              : "已配置，待实测",
                    )}
                  </div>
                ))}
                <p className="muted">
                  密钥通过服务器环境配置管理，工作台不会返回密钥。
                </p>
              </section>
            </div>
          )}
        </>}
      </main>
    </div>
  );
}
function Empty({ title, text }: { title: string; text: string }) {
  return (
    <div className="empty">
      <span>◇</span>
      <h3>{title}</h3>
      <p>{text}</p>
    </div>
  );
}
createRoot(document.getElementById("root")!).render(<App />);

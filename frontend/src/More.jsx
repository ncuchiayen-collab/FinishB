import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "./api.js";
import { download } from "./csv.js";
import { Card, ExpiryTag, Table } from "./ui.jsx";
import { ZN, ZONES, brandGroups, daysFrom, groupName, kindOf, nameOf, needsRefill, sum, total } from "./stock.js";

export const scopeName = (s) => `${nameOf(s)}${s.maker ? `・${s.maker}` : ""}`;
const unopened = (s) => s.standby + s.spare + s.central;
export const TYPE_NAMES = {
  INI: "期初", RCV: "到貨入庫", TRF: "調撥", RPL: "補位", OPN: "開新罐",
  EMP: "用罄", DSP: "報廢", ADJ: "盤點調整", REV: "沖銷",
};
const ROLE_NAMES = { DISPENSER: "調劑人員", PHARMACIST: "藥師", MANAGER: "管理者", ADMIN: "系統管理員", ASSISTANT: "診所助理" };

const moved = (m) => (m.type === "ADJ"
  ? `${ZN[m.from ?? m.to]} ${m.to ? "增加" : "減少"} ${m.qty} 罐`
  : `${[ZN[m.from], ZN[m.to]].filter(Boolean).join(" → ")} ${m.qty} 罐`);
export const movementText = (m) =>
  [moved(m), `批號 ${m.lot}`, m.reason, m.supplier,
    m.arrivalDate && `到貨 ${m.arrivalDate}`].filter(Boolean).join("・");

const REASONS = ["過期", "破損", "受潮變質", "召回", "其他"];

/** 報廢原因；選「其他」要填文字。回傳 [要送出的原因（不完整時為 null）, 欄位]。 */
export function useReason() {
  const [code, setCode] = useState(REASONS[0]);
  const [text, setText] = useState("");
  const value = code !== "其他" ? code : text.trim() ? `其他：${text.trim()}` : null;
  const field = (
    <>
      <label>報廢原因 <select value={code} onChange={(e) => setCode(e.target.value)}>
        {REASONS.map((r) => <option key={r}>{r}</option>)}
      </select></label>
      {code === "其他" && <input maxLength={60} placeholder="說明原因" value={text} onChange={(e) => setText(e.target.value)} />}
    </>
  );
  return [value, field];
}

/** 報廢要按兩次；第二次超過 6 秒就重新確認。 */
export function useDispose(post, toast, reason) {
  const [pending, setPending] = useState("");
  return async (item, batch, zone) => {
    if (!reason) return toast("請填「其他」的原因");
    const qty = batch[zone.toLowerCase()];
    const id = `${batch.batchId}-${zone}-${qty}-${reason}`;
    if (pending !== id) {
      setPending(id);
      setTimeout(() => setPending((v) => (v === id ? "" : v)), 6000);
      return toast(`再按一次，確認丟棄 ${nameOf(item)} ${ZN[zone]} ${qty} 罐`);
    }
    setPending("");
    await post("/disposals", { batchId: batch.batchId, zone, qty, reason }, `${nameOf(item)} 已報廢`);
  };
}

/** 有新的缺口時在首頁彈一次摘要；同樣內容當天不再彈。配藥頁面不會出現。 */
function NewGaps({ username, today, gaps }) {
  const storageKey = `gap-seen:${username}`;
  const [seen, setSeen] = useState(() => {
    try {
      const saved = JSON.parse(localStorage.getItem(storageKey));
      return saved?.date === today ? saved.keys : [];
    } catch {
      return [];
    }
  });
  const fresh = gaps.filter((g) => !seen.includes(g.key));
  if (!fresh.length) return null;
  const close = () => {
    const keys = [...seen, ...fresh.map((g) => g.key)];
    try {
      localStorage.setItem(storageKey, JSON.stringify({ date: today, keys }));
    } catch {
      // 瀏覽器不給存就只關這一次
    }
    setSeen(keys);
  };
  return (
    <div role="dialog" aria-label="待處理提醒"
      style={{ position: "fixed", inset: 0, background: "rgba(0,0,0,.35)", display: "grid", placeItems: "center", zIndex: 20 }}>
      <div className="card" style={{ maxWidth: 420, width: "90%", maxHeight: "80vh", overflow: "auto" }}>
        <h2>待處理提醒</h2>
        {["待補位", "低量", "叫貨點需重設", "到期"].map((kind) => {
          const list = fresh.filter((g) => g.kind === kind);
          return list.length > 0 && <p key={kind}><b>{kind} {list.length} 項</b><br />{list.map((g) => g.text).join("、")}</p>;
        })}
        <button className="pri" onClick={close}>知道了</button>
      </div>
    </div>
  );
}

export function Home({ usable, today, scopes, stock, alertDays, user }) {
  const expiring = usable.flatMap((item) => item.batches.map((batch) => ({ item, batch, days: daysFrom(today, batch.expiry) })))
    .filter((r) => r.days <= alertDays);
  const orders = scopes.filter((s) => s.suggested > 0);
  const refills = usable.filter((i) => needsRefill(i, today));
  const resets = scopes.filter((s) => s.needsPar);
  const batchName = (r) => `${nameOf(r.item)}${brandGroups(r.item).length > 1 ? `・${r.batch.manufacturer}` : ""}`;
  const gaps = [
    ...refills.map((i) => ({ key: `r:${i.id}`, kind: "待補位", text: nameOf(i) })),
    ...orders.map((s) => ({ key: `o:${s.itemId}:${s.productId}`, kind: "低量", text: scopeName(s) })),
    ...resets.map((s) => ({ key: `p:${s.itemId}:${s.productId}`, kind: "叫貨點需重設", text: scopeName(s) })),
    ...expiring.map((r) => ({ key: `e:${r.batch.batchId}`, kind: "到期", text: batchName(r) })),
  ];
  const Stat = ({ page, label, value, tone }) => (
    <button className={`stat ${tone}`} onClick={() => { window.location.hash = page; }}>{label}<strong>{value}</strong></button>
  );
  return (
    <>
      <NewGaps username={user.username} today={today} gaps={gaps} />
      <div className="stats">
        <Stat page="refill" label="待補位" value={refills.length} tone="amber" />
        <Stat page="order" label="低量提醒" value={orders.length} tone="red" />
        <Stat page="expiry" label={`${alertDays} 天內到期／過期`} value={expiring.length} tone="amber" />
      </div>
      <Card title="需要優先處理">
        <Table heads={["藥名", "事項"]} rows={[
          ...expiring.filter((r) => r.days < 0).map((r) => (
            <tr key={r.batch.batchId}><td>{batchName(r)}</td><td><ExpiryTag days={r.days} /> 批號 {r.batch.lot}，請下架報廢</td></tr>
          )),
          ...orders.map((s) => (
            <tr key={`${s.itemId}-${s.productId}`}><td>{scopeName(s)}</td><td>未開封剩 {unopened(s)} 罐，叫貨點 {s.reorderPoint}</td></tr>
          )),
          ...resets.map((s) => (
            <tr key={`p-${s.itemId}-${s.productId}`}><td>{scopeName(s)}</td><td style={{ whiteSpace: "normal" }}>廠牌狀態改變，叫貨點需要重新設定（目前 {unopened(s)} 罐）</td></tr>
          )),
        ]} />
      </Card>
      <Card title="近期異動">
        <Table heads={["類型", "藥名", "內容", "人員"]} rows={stock.movements.slice(0, 5).map((m) => (
          <tr key={m.id}><td>{TYPE_NAMES[m.type]}</td><td>{m.itemName}</td><td style={{ whiteSpace: "normal" }}>{movementText(m)}</td><td>{m.actor}</td></tr>
        ))} />
      </Card>
    </>
  );
}

export function Search({ usable, today, post, toast }) {
  const [q, setQ] = useState("");
  const [maker, setMaker] = useState("");
  const [zone, setZone] = useState("");
  const [detail, setDetail] = useState(0);
  const [panel, setPanel] = useState(null); // { batchId, mode }
  const text = q.trim().toLowerCase();
  const makers = [...new Set(usable.flatMap((i) => [...i.products, ...i.batches].map((x) => x.manufacturer)))].sort();
  const list = usable.flatMap(brandGroups).filter((g) => {
    const source = g.maker ? g.batches : [...g.products, ...g.batches];
    const names = [g.name, g.maker ?? "", ...source.flatMap((x) => [x.manufacturer, x.tradeName, x.lot ?? ""])];
    return (!text || names.some((v) => v.toLowerCase().includes(text)))
      && (!maker || source.some((x) => x.manufacturer === maker) || g.maker?.startsWith(maker))
      && (!zone || sum(g, zone) > 0);
  });
  const item = usable.find((i) => i.id === detail) ?? usable.find((i) => i.id === list[0]?.id);

  const exportStock = () => download("庫存清單", ["藥名", "類型", "廠牌", "商品名稱", "批號", "效期", ...Object.values(ZN)],
    usable.flatMap((i) => i.batches.map((b) => [nameOf(i), kindOf(i), b.manufacturer, b.tradeName, b.lot, b.expiry,
      ...ZONES.map((z) => b[z.toLowerCase()])])));
  const reset = () => { setDetail(0); setPanel(null); };

  return (
    <>
      <Card title="查詢">
        <div className="row">
          <input placeholder="藥名、廠牌、商品名、批號" value={q} onChange={(e) => { setQ(e.target.value); reset(); }} />
          <label>廠牌 <select value={maker} onChange={(e) => { setMaker(e.target.value); reset(); }}>
            <option value="">全部</option>
            {makers.map((m) => <option key={m}>{m}</option>)}
          </select></label>
          <label>位置 <select value={zone} onChange={(e) => { setZone(e.target.value); reset(); }}>
            <option value="">全部</option>
            {ZONES.map((z) => <option key={z} value={z}>{ZN[z]}有貨</option>)}
          </select></label>
          <button onClick={exportStock}>匯出庫存清單</button>
        </div>
        <Table heads={["藥名", "類型", ...Object.values(ZN), ""]} rows={list.map((g) => (
          <tr key={`${g.id}-${g.productId ?? 0}`}>
            <td>{groupName(g)}</td><td>{kindOf(g)}</td>
            {ZONES.map((z) => <td key={z}>{sum(g, z)}</td>)}
            <td><button onClick={() => { setDetail(g.id); setPanel(null); }}>明細</button></td>
          </tr>
        ))} />
      </Card>
      {item && (
        <Card title={`${nameOf(item)}　批次明細`}>
          <Table heads={["批號", "廠牌", "效期", "狀態", ...Object.values(ZN), ""]} rows={item.batches.map((b) => {
            const days = daysFrom(today, b.expiry);
            return (
              <tr key={b.batchId}>
                <td>{b.lot}</td><td>{b.manufacturer}</td><td>{b.expiry}</td>
                <td>{days <= 90 ? <ExpiryTag days={days} /> : <span className="tag teal">正常</span>}</td>
                {ZONES.map((z) => <td key={z}>{b[z.toLowerCase()]}</td>)}
                <td>
                  <button onClick={() => setPanel({ batchId: b.batchId, mode: "fix" })}>更正</button>{" "}
                  <button onClick={() => setPanel({ batchId: b.batchId, mode: "dispose" })}>報廢</button>
                </td>
              </tr>
            );
          })} />
          {item.batches.filter((b) => b.batchId === panel?.batchId).map((b) => (panel.mode === "fix"
            ? <Correct key={`f${b.batchId}`} batch={b} post={post} toast={toast} close={() => setPanel(null)} />
            : <DisposePanel key={`d${b.batchId}`} item={item} batch={b} post={post} toast={toast} />))}
        </Card>
      )}
    </>
  );
}

function Correct({ batch, post, toast, close }) {
  const [form, setForm] = useState({ lotNo: batch.lot, expiry: batch.expiry, reason: "" });
  const bind = (key) => ({ value: form[key], onChange: (e) => setForm((v) => ({ ...v, [key]: e.target.value })) });
  const submit = async () => {
    if (!form.lotNo.trim() || !form.expiry || !form.reason.trim()) return toast("批號、有效期限、更正原因都要填");
    if (await post(`/batches/${batch.batchId}/correct`, form, "已更正")) close();
  };
  return (
    <>
      <p className="muted">更正批號 {batch.lot}（打錯時使用，僅藥師可更正，前後值會留紀錄）。</p>
      <div className="row">
        <label>批號 <input maxLength={30} {...bind("lotNo")} /></label>
        <label>有效期限 <input type="date" {...bind("expiry")} /></label>
        <label>更正原因 <input maxLength={60} {...bind("reason")} /></label>
        <button className="pri" onClick={submit}>儲存更正</button>
        <button onClick={close}>取消</button>
      </div>
    </>
  );
}

function DisposePanel({ item, batch, post, toast }) {
  const [reason, field] = useReason();
  const dispose = useDispose(post, toast, reason);
  return (
    <>
      <p className="muted">報廢批號 {batch.lot}，按兩次確認。</p>
      <div className="row">
        {field}
        {ZONES.filter((z) => batch[z.toLowerCase()]).map((z) => (
          <button key={z} onClick={() => dispose(item, batch, z)}>報廢{ZN[z]} {batch[z.toLowerCase()]} 罐</button>
        ))}
      </div>
    </>
  );
}

export function UpperRestock({ scopes, usable, today, post, toast, reload }) {
  const [edited, setEdited] = useState({});
  const rows = scopes.filter((s) => s.target > 0 && s.target > s.spare && s.central > 0);
  const keyOf = (s) => `${s.itemId}-${s.productId}`;
  const change = (s, patch) => setEdited((v) => ({ ...v, [keyOf(s)]: { ...v[keyOf(s)], ...patch } }));

  const view = (s) => {
    const item = usable.find((i) => i.id === s.itemId);
    const sources = (item?.batches ?? []).filter((b) => s.products.includes(b.productId) && b.c > 0 && b.expiry >= today);
    const form = edited[keyOf(s)] ?? {};
    const chosen = sources.find((b) => String(b.batchId) === form.batchId);
    const need = s.target - s.spare;
    const max = Math.min(need, chosen ? chosen.c : s.central);
    const later = chosen && chosen.expiry > sources[0].expiry;
    return { form, sources, chosen, need, max, later, qty: form.qty ?? String(max), taken: s.claimedBy && !s.claimedByMe };
  };

  const complete = async (s) => {
    const { chosen, later, qty, form } = view(s);
    if (later && !form.reason?.trim()) {
      toast("改拿較晚到期的批次，請填原因");
      return false;
    }
    const body = {
      itemId: s.itemId, productId: s.productId, qty: Number(qty),
      batchId: chosen?.batchId ?? null, reason: later ? form.reason.trim() : null,
    };
    const ok = await post("/restock", body, `${scopeName(s)} 上方補貨完成`);
    if (ok) setEdited((v) => ({ ...v, [keyOf(s)]: undefined }));
    return ok;
  };

  const task = async (path, options) => {
    try {
      await api(path, options);
    } catch (e) {
      toast(e.message);
    }
    await reload().catch(() => {});
  };

  const checked = rows.filter((s) => edited[keyOf(s)]?.checked && !view(s).taken);
  const completeChecked = async () => {
    let done = 0;
    for (const s of checked) if (await complete(s)) done += 1; // 一項失敗不影響其他
    toast(done === checked.length ? `已完成 ${done} 項` : `完成 ${done} 項，${checked.length - done} 項沒完成`);
  };

  return (
    <Card title="上方備用區補貨：中央 → 上方（選用）">
      <Table heads={["", "藥名", "上方現有", "目標", "拿哪一批", "實際拿幾罐", ""]} rows={rows.map((s) => {
        const { form, sources, need, max, later, qty, taken } = view(s);
        return (
          <tr key={keyOf(s)}>
            <td><input type="checkbox" aria-label={`勾選 ${scopeName(s)}`} disabled={!!taken} checked={!!form.checked}
              onChange={(e) => change(s, { checked: e.target.checked })} /></td>
            <td>{scopeName(s)}</td><td>{s.spare}</td><td>{s.target}</td>
            <td>
              <select value={form.batchId ?? ""} onChange={(e) => change(s, { batchId: e.target.value, qty: undefined })}>
                <option value="">依效期自動</option>
                {sources.map((b) => <option key={b.batchId} value={b.batchId}>{b.lot}（{b.expiry}・{b.c} 罐）</option>)}
              </select>
              {later && <input maxLength={60} placeholder="改批次原因" value={form.reason ?? ""}
                onChange={(e) => change(s, { reason: e.target.value })} />}
            </td>
            <td>
              <input type="number" min={1} max={max} style={{ width: 80 }} value={qty}
                onChange={(e) => change(s, { qty: e.target.value })} />
              {need > s.central && <span className="tag red">中央不足</span>}
            </td>
            <td>
              {taken ? <span className="tag amber">{s.claimedBy} 補貨中</span> : (
                <>
                  {s.claimedByMe
                    ? <button onClick={() => task(`/restock-claims/${s.itemId}/${s.productId}`, { method: "DELETE" })}>放棄</button>
                    : <button onClick={() => task("/restock-claims", { method: "POST", body: { itemId: s.itemId, productId: s.productId } })}>開始</button>}{" "}
                  <button onClick={() => complete(s)}>完成</button>
                </>
              )}
            </td>
          </tr>
        );
      })} />
      {checked.length > 0 && <p><button onClick={completeChecked}>勾選項目完成（{checked.length} 項）</button></p>}
      {rows.length > 0 && <p className="muted">按「開始」後別人不能同時補這一項；超過 2 小時自動釋放。</p>}
    </Card>
  );
}

export function Log({ stock, reverse, toast }) {
  const [filter, setFilter] = useState({ type: "", q: "", actor: "", from: "", to: "" });
  const [all, setAll] = useState(null);
  const active = Object.values(filter).some(Boolean);
  const bind = (key) => ({ value: filter[key], onChange: (e) => setFilter((v) => ({ ...v, [key]: e.target.value })) });
  const fetchAll = () => api("/movements?limit=100000");

  // 有條件時要找全部紀錄，不只最近 200 筆；沖銷後跟著更新
  useEffect(() => {
    if (active) fetchAll().then(setAll).catch((e) => toast(e.message));
  }, [active, stock.movements, toast]);

  const matches = (m) => {
    const day = m.occurredAt.slice(0, 10);
    const text = filter.q.trim().toLowerCase();
    return (!filter.type || m.type === filter.type) && (!filter.actor || m.actor === filter.actor)
      && (!filter.from || day >= filter.from) && (!filter.to || day <= filter.to)
      && (!text || [m.itemName, m.manufacturer, m.lot].some((v) => v.toLowerCase().includes(text)));
  };
  const source = active ? all ?? [] : stock.movements;
  const found = source.filter(matches);
  const actors = [...new Set((all ?? stock.movements).map((m) => m.actor))];

  const exportRows = async () => {
    try {
      const rows = active ? found : await fetchAll();
      download("異動紀錄", ["編號", "發生時間", "補登", "類型", "藥名", "內容", "人員", "已沖銷"], rows.map((m) => [
        m.id, m.occurredAt, m.backdated ? "是" : "", TYPE_NAMES[m.type],
        m.processing ? `${m.itemName}（${m.processing}）` : m.itemName, movementText(m), m.actor, m.reversed ? "是" : ""]));
    } catch (e) {
      toast(e.message);
    }
  };

  return (
    <Card title={active ? `符合條件 ${found.length} 筆` : "最近 200 筆異動"}>
      <div className="row">
        <input placeholder="藥名、廠牌、批號" {...bind("q")} />
        <label>類型 <select {...bind("type")}>
          <option value="">全部</option>
          {Object.entries(TYPE_NAMES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
        </select></label>
        <label>人員 <select {...bind("actor")}>
          <option value="">全部</option>
          {actors.map((a) => <option key={a}>{a}</option>)}
        </select></label>
        <label>從 <input type="date" {...bind("from")} /></label>
        <label>到 <input type="date" {...bind("to")} /></label>
        <button onClick={exportRows}>{active ? "匯出符合條件的紀錄" : "匯出全部異動紀錄"}</button>
      </div>
      <Table heads={["#", "發生時間", "類型", "藥名", "內容", "人員", ""]} rows={found.slice(0, 200).map((m) => (
        <tr key={m.id}>
          <td>{m.id}</td>
          <td>{m.occurredAt}{m.backdated && <span className="tag amber">補登</span>}</td>
          <td>{TYPE_NAMES[m.type]}</td>
          <td>{m.processing ? `${m.itemName}（${m.processing}）` : m.itemName}</td>
          <td style={{ whiteSpace: "normal" }}>{movementText(m)}</td>
          <td>{m.actor}</td>
          <td>{m.reversed || m.type === "REV"
            ? <span className="tag gray">不可沖銷</span>
            : <button onClick={() => reverse(m.id)}>沖銷</button>}</td>
        </tr>
      ))} />
      {found.length > 200 && <p className="muted">畫面只列前 200 筆，其餘請匯出。</p>}
    </Card>
  );
}

export function Order({ scopes, toast, reload }) {
  const busy = useRef(false);
  const suggest = scopes.filter((s) => s.suggested > 0);
  const transit = scopes.filter((s) => s.inTransit > 0);
  const send = async (path, options, message) => {
    if (busy.current) return;
    busy.current = true;
    try {
      await api(path, options);
      await reload();
      toast(message);
    } catch (e) {
      toast(e.message);
      await reload().catch(() => {}); // 多半是別人剛標記過
    } finally {
      busy.current = false;
    }
  };
  const resets = scopes.filter((s) => s.needsPar);
  return (
    <>
      {resets.length > 0 && (
        <Card title="叫貨點需要重新設定">
          <p className="muted">廠牌的合併／分開狀態改變後，原本的叫貨點與上方目標不再適用。系統不代為決定，請到「主資料與目標量 → 叫貨設定」填寫後儲存。</p>
          <Table heads={["藥名", "原叫貨點", "本項未開封", "全部廠牌合計", ""]} rows={resets.map((s) => (
            <tr key={`${s.itemId}-${s.productId}`}>
              <td><b>{scopeName(s)}</b></td>
              <td>{s.previousPoint || "—"}</td><td>{unopened(s)}</td><td>{s.itemUnopened}</td>
              <td>{s.orphanTransit > 0 && (
                <button onClick={() => send(`/reorder-marks/${s.itemId}/0`, { method: "DELETE" }, "已取消舊標記")}>
                  取消舊叫貨標記（{s.orphanTransit} 罐）
                </button>
              )}</td>
            </tr>
          ))} />
          <p><button onClick={() => { window.location.hash = "master"; }}>前往設定</button></p>
        </Card>
      )}
      <Card title="低量提醒">
        <p className="muted">到貨約 1～2 天。「已叫貨」只做標記，不增加庫存。</p>
        <Table heads={["藥名", "類型", "未開封", "叫貨點", "建議叫", ""]} rows={suggest.map((s) => (
          <tr key={`${s.itemId}-${s.productId}`}>
            <td><b>{scopeName(s)}</b></td><td>{kindOf(s)}</td>
            <td>{unopened(s)}{s.standby === 0 && <span className="tag amber">原位無待用</span>}</td>
            <td>{s.reorderPoint}</td><td>{s.suggested} 罐</td>
            <td><button onClick={() => send("/reorder-marks",
              { method: "POST", body: { itemId: s.itemId, productId: s.productId, qty: s.suggested, expectedInTransit: s.inTransit } },
              `${scopeName(s)} 已標記叫貨`)}>標記已叫貨</button></td>
          </tr>
        ))} />
        {suggest.length > 0 && (
          <p><button onClick={() => download("低量提醒清單", ["藥名", "類型", "未開封", "叫貨點", "建議叫"],
            suggest.map((s) => [scopeName(s), kindOf(s), unopened(s), s.reorderPoint, s.suggested]))}>匯出低量提醒清單</button></p>
        )}
      </Card>
      <Card title="已叫貨、未到貨">
        <Table heads={["藥名", "罐數", ""]} rows={transit.map((s) => (
          <tr key={`${s.itemId}-${s.productId}`}>
            <td>{scopeName(s)}</td><td>{s.inTransit}</td>
            <td><button onClick={() => send(`/reorder-marks/${s.itemId}/${s.productId}`, { method: "DELETE" }, "已取消標記")}>取消標記</button></td>
          </tr>
        ))} />
      </Card>
    </>
  );
}

const COUNT_REASONS = ["漏登記", "破損", "找不到", "其他"];
const reasonText = ({ pick = "", other = "" }) => {
  if (pick !== "其他") return pick;
  return other.trim() ? `其他：${other.trim()}` : "";
};

export function Stocktake({ usable, post, toast }) {
  const [zone, setZone] = useState("B");
  const [values, setValues] = useState({});
  const [stale, setStale] = useState([]);
  const [differs, setDiffers] = useState([]); // 實盤與帳面不符的批次（不顯示帳面數）
  const [unsaved, setUnsaved] = useState([]);
  const [reasons, setReasons] = useState({});
  const saving = useRef(Promise.resolve());
  const typed = useRef(new Set()); // 只有真的重打過數字才重記帳面數
  const failed = useRef(new Set());

  const load = useCallback(async (z) => {
    const lines = await api(`/stocktakes?zone=${z}`);
    setValues(Object.fromEntries(lines.map((l) => [l.batchId, String(l.counted)])));
    setStale(lines.filter((l) => l.needsRecount).map((l) => l.batchId));
    setDiffers(lines.filter((l) => l.differs).map((l) => l.batchId));
  }, []);
  useEffect(() => { load(zone).catch((e) => toast(e.message)); }, [zone, load, toast]);

  const without = (id) => (list) => list.filter((x) => x !== id);

  // 離開欄位就存：帳面數以輸入當下為準
  const save = (batchId) => {
    if (!typed.current.delete(batchId)) return;
    const raw = values[batchId] ?? "";
    saving.current = saving.current.then(async () => {
      try {
        const result = await api("/stocktakes",
          { method: "PUT", body: { batchId, zone, counted: raw === "" ? null : Number(raw) } });
        failed.current.delete(batchId);
        setUnsaved(without(batchId));
        setStale(without(batchId));
        setDiffers((list) => (result.differs ? [...without(batchId)(list), batchId] : without(batchId)(list)));
      } catch (e) {
        failed.current.add(batchId);
        typed.current.add(batchId); // 下次離開欄位再存一次
        setUnsaved((list) => [...without(batchId)(list), batchId]);
        toast(e.message);
      }
    });
  };

  const pickZone = (z) => {
    if (z === zone) return;
    typed.current.clear();
    failed.current.clear();
    setValues({});
    setStale([]);
    setDiffers([]);
    setUnsaved([]);
    setReasons({});
    setZone(z);
  };

  const submit = async () => {
    await saving.current;
    if (failed.current.size) return toast("有罐數沒有存成功，請重新輸入標示「未儲存」的欄位");
    const body = { zone, reasons: Object.fromEntries(Object.entries(reasons).map(([id, r]) => [id, reasonText(r)])) };
    if (await post("/stocktakes/post", body, (r) => (r.adjusted ? `已更新 ${r.adjusted} 筆庫存` : "清點完成，沒有差異"))) {
      setReasons({});
    }
    await load(zone).catch((e) => toast(e.message));
  };

  const rows = usable.flatMap((item) => item.batches
    .filter((b) => b[zone.toLowerCase()] > 0 || values[b.batchId] !== undefined)
    .map((batch) => ({ item, batch })));
  const setReason = (id, patch) => setReasons((r) => ({ ...r, [id]: { ...r[id], ...patch } }));

  return (
    <Card title="盤點">
      <div className="row seg">
        {ZONES.map((z) => <button key={z} className={z === zone ? "on" : ""} onClick={() => pickZone(z)}>{ZN[z]}</button>)}
      </div>
      <Table heads={["藥名", "批號", "實盤罐數"]} rows={rows.map(({ item, batch }) => {
        const id = batch.batchId;
        const label = `${nameOf(item)} ${batch.lot}`;
        return (
          <tr key={id}>
            <td>{nameOf(item)}{brandGroups(item).length > 1 ? `・${batch.manufacturer}` : ""}</td><td>{batch.lot}</td>
            <td>
              <div className="row">
                <input type="number" min={0} style={{ width: 100 }} aria-label={`${label} 實盤罐數`} value={values[id] ?? ""}
                  onChange={(e) => {
                    typed.current.add(id);
                    setValues((v) => ({ ...v, [id]: e.target.value }));
                    setDiffers(without(id));
                  }}
                  onBlur={() => save(id)} />
                {differs.includes(id) && (
                  <>
                    <span className="tag amber">數量不符</span>
                    <select aria-label={`${label} 差異原因`} value={reasons[id]?.pick ?? ""}
                      onChange={(e) => setReason(id, { pick: e.target.value })}>
                      <option value="">請選擇差異原因</option>
                      {COUNT_REASONS.map((r) => <option key={r}>{r}</option>)}
                    </select>
                    {reasons[id]?.pick === "其他" && (
                      <input maxLength={60} style={{ width: 240 }} placeholder="請填寫理由" aria-label={`${label} 其他理由`}
                        value={reasons[id]?.other ?? ""} onChange={(e) => setReason(id, { other: e.target.value })} />
                    )}
                  </>
                )}
                {stale.includes(id) && <span className="tag red">請重盤</span>}
                {unsaved.includes(id) && <span className="tag red">未儲存</span>}
              </div>
            </td>
          </tr>
        );
      })} />
      <p className="row">
        <button className="pri" onClick={submit}>送出並更新庫存</button>
        <span className="muted">帳面數量隱藏（盲盤）。空白列不列入。數量不符的列需選差異原因。</span>
      </p>
    </Card>
  );
}

const PARAM_NAMES = {
  "expiry.alert_days": ["效期提醒天數", (v) => v.replaceAll(",", "、")],
  "expiry.min_days_on_receipt": ["到貨剩餘效期需註記", (v) => `少於 ${v} 天`],
  "movement.backdate_hours": ["可補登時數", (v) => `${v} 小時`],
  "init.mode_open": ["期初建帳", (v) => (v === "true" ? "進行中" : "已結束")],
};

function ItemLimits({ usable, post }) {
  const [edits, setEdits] = useState({});
  const items = usable.filter((i) => i.active);
  const value = (item, field) => edits[item.id]?.[field] ?? item[field];
  const change = (id, field, v) => setEdits((e) => ({ ...e, [id]: { ...e[id], [field]: v } }));
  const save = async () => {
    const rows = items.filter((i) => edits[i.id]).map((i) => ({
      itemId: i.id, maxInUse: Number(value(i, "maxInUse")), maxStandby: Number(value(i, "maxStandby")),
    }));
    if (await post("/item-limits", { rows }, "已儲存罐數上限", "PUT")) setEdits({});
  };
  return (
    <Card title="藥品罐數上限">
      <p className="muted">每種藥各自設定，預設 1 罐。由藥師、管理者或診所助理修改。</p>
      <Table heads={["藥名", "類型", "使用中最多", "原位待用最多"]} rows={items.map((i) => (
        <tr key={i.id}>
          <td>{nameOf(i)}</td><td>{kindOf(i)}</td>
          {["maxInUse", "maxStandby"].map((f) => (
            <td key={f}><input type="number" min={1} max={20} style={{ width: 80 }}
              aria-label={`${nameOf(i)} ${f === "maxInUse" ? "使用中最多" : "原位待用最多"}`}
              value={value(i, f)} onChange={(e) => change(i.id, f, e.target.value)} /></td>
          ))}
        </tr>
      ))} />
      <p className="row"><button className="pri" disabled={!Object.keys(edits).length} onClick={save}>儲存罐數上限</button></p>
    </Card>
  );
}

export function Settings({ params, toast, usable, post }) {
  const [users, setUsers] = useState([]);
  useEffect(() => { api("/users").then(setUsers).catch((e) => toast(e.message)); }, [toast]);
  return (
    <>
      <Card title="系統參數">
        <Table heads={["項目", "目前值"]} rows={Object.entries(PARAM_NAMES).map(([key, [label, show]]) => (
          <tr key={key}><td>{label}</td><td>{show(params[key] ?? "")}</td></tr>
        ))} />
      </Card>
      <ItemLimits usable={usable} post={post} />
      <Card title="帳號">
        <Table heads={["姓名", "角色"]} rows={users.map((u, i) => (
          <tr key={i}><td>{u.displayName}</td><td>{u.roles.map((r) => ROLE_NAMES[r]).join("、")}</td></tr>
        ))} />
      </Card>
    </>
  );
}

const PAR_FIELDS = ["reorderPoint", "orderUpTo", "target"];

export function ParSettings({ toast }) {
  const [rows, setRows] = useState([]);
  const load = useCallback(async () => setRows(await api("/reorder-suggestions")), []);
  useEffect(() => { load().catch((e) => toast(e.message)); }, [load, toast]);

  const change = (index, field, value) => setRows((list) => list.map((r, i) => (i === index ? { ...r, [field]: value } : r)));
  const save = async () => {
    const body = {
      rows: rows.map((r) => ({
        itemId: r.itemId, productId: r.productId,
        ...Object.fromEntries(PAR_FIELDS.map((f) => [f, Number(r[f] || 0)])),
      })),
    };
    try {
      await api("/par-policies", { method: "PUT", body });
      await load();
      toast("已儲存");
    } catch (e) {
      toast(e.message);
    }
  };

  return (
    <Card title="叫貨設定">
      <p className="muted">由診所助理設定（管理者可代理）。尚未確認可替代的藥品，各廠牌分開設定。</p>
      <Table heads={["藥名", "類型", "叫貨點", "叫到幾罐", "上方目標"]} rows={rows.map((r, i) => (
        <tr key={`${r.itemId}-${r.productId}`}>
          <td>{scopeName(r)}</td><td>{kindOf(r)}</td>
          {PAR_FIELDS.map((f) => (
            <td key={f}><input type="number" min={0} style={{ width: 80 }} value={r[f]} onChange={(e) => change(i, f, e.target.value)} /></td>
          ))}
        </tr>
      ))} />
      <p className="row"><button className="pri" onClick={save}>儲存叫貨設定</button></p>
    </Card>
  );
}

import { useRef, useState } from "react";
import { api } from "./api.js";
import { Card, Table } from "./ui.jsx";
import {
  ZN, ZONES, ZY, daysFrom, fefo, good, kindOf, nameOf, keyFor, needsRefill, settle, sum, total,
} from "./stock.js";

const BACK_PAGES = ["open", "refill", "receive", "adjust"];
const TYPES = {
  INI: "期初", RCV: "到貨入庫", TRF: "調撥", RPL: "補位", OPN: "開新罐",
  EMP: "用罄", DSP: "報廢", ADJ: "盤點調整", REV: "沖銷",
};
const REASONS = ["過期", "破損", "受潮變質", "召回"];

/** 所有庫存頁共用：找藥條件、補登時間、送出作業。換頁時整個重建，補登因此自動結束。 */
export default function Stock({ page, stock, params, reload, toast }) {
  const [filter, setFilter] = useState({ kind: "全部", zy: "" });
  const [back, setBack] = useState({ on: false, at: "" });
  const busy = useRef(false);

  /** 送出一個庫存作業。過帳成功回傳 true（即使之後重讀畫面失敗）。 */
  const post = async (path, body, message) => {
    if (busy.current) return false;
    const late = body && back.on && BACK_PAGES.includes(page);
    if (late && !back.at) {
      toast("請填紙本紀錄的實際時間");
      return false;
    }
    busy.current = true;
    const payload = late ? { ...body, occurredAt: back.at } : body;
    const signature = `${path} ${JSON.stringify(payload)}`;
    try {
      let result;
      try {
        result = await api(path, { method: "POST", body: payload, key: keyFor(signature) });
        settle(signature);
      } catch (e) {
        settle(signature, e);
        if (!e.status || e.status >= 500) toast("不確定有沒有記到。請用同樣內容再送一次，系統不會重複記帳");
        else toast(e.message);
        if (e.status === 409) await reload().catch(() => {}); // 多半是別人剛改過
        return false;
      }
      const fresh = await reload().catch(() => null);
      const undo = result.movementId ? () => reverse(result.movementId) : undefined;
      const text = result.replayed ? "這筆先前已經記過，沒有重複記帳"
        : typeof message === "function" ? message(result) : message;
      if (!fresh) toast(`${text ?? "已記帳"}（畫面更新失敗，請重新整理）`);
      else if (text) toast(text, undo);
      return true;
    } finally {
      busy.current = false;
    }
  };

  const reverse = (movementId) => post(`/movements/${movementId}/reverse`, undefined, "已沖銷");

  const today = stock.today;
  const usable = stock.items.filter((i) => i.active || i.batches.length);
  const shown = usable.filter(
    (i) => (filter.kind === "全部" || kindOf(i) === filter.kind) && (!filter.zy || i.zhuyin[0] === filter.zy));
  const finder = <Finder items={usable} filter={filter} setFilter={setFilter} />;
  const shared = { stock, today, usable, shown, finder, post, reverse, toast, params, reload };
  const View = { open: Open, refill: Refill, receive: Receive, init: Init, expiry: Expiry, adjust: Adjust, log: Log }[page];

  return (
    <>
      {BACK_PAGES.includes(page) && (back.on ? (
        <div className="draft row">
          補登中：以下作業記為紙本紀錄的時間
          <input type="datetime-local" value={back.at} onChange={(e) => setBack({ on: true, at: e.target.value })} />
          <button onClick={() => setBack({ on: false, at: "" })}>結束補登</button>
          <span>限 {params["movement.backdate_hours"]} 小時內；換頁自動結束。</span>
        </div>
      ) : (
        <p className="row"><button onClick={() => setBack({ on: true, at: "" })}>補登紙本紀錄</button></p>
      ))}
      <View {...shared} />
    </>
  );
}

function Finder({ items, filter, setFilter }) {
  const has = new Set(items.filter((i) => filter.kind === "全部" || kindOf(i) === filter.kind).map((i) => i.zhuyin[0]));
  return (
    <Card title="找藥">
      <div className="row seg">
        {["全部", "單方", "複方"].map((k) => (
          <button key={k} className={k === filter.kind ? "on" : ""} onClick={() => setFilter({ ...filter, kind: k })}>{k}</button>
        ))}
      </div>
      <div className="row keys" style={{ marginTop: 8 }}>
        <button className={filter.zy ? "" : "on"} onClick={() => setFilter({ ...filter, zy: "" })}>全</button>
        {[...ZY].map((k) => (
          <button key={k} className={k === filter.zy ? "on" : has.has(k) ? "" : "none"}
            onClick={() => setFilter({ ...filter, zy: k })}>{k}</button>
        ))}
      </div>
    </Card>
  );
}

const Pick = ({ items, value, onPick, mark }) => (
  <div className="row seg">
    {items.map((i) => (
      <button key={i.id} className={i.id === value ? "on" : ""} onClick={() => onPick(i.id)}>
        {nameOf(i)}{mark?.(i) ? " ✓" : ""}
      </button>
    ))}
    {!items.length && <span className="muted">沒有符合的藥品</span>}
  </div>
);

const Empty = () => <p className="muted">沒有符合的藥品。請先到「主資料與目標量」建檔。</p>;

function Open({ shown, today, finder, post }) {
  const opened = (item) => (result) => `${nameOf(item)} 已開新罐，未開封剩 ${result.unopened} 罐`;
  return (
    <>
      {finder}
      <p className="muted">大數字＝未開封總量（原位＋上方＋中央），取代罐上手寫數字。</p>
      <div className="herbs">
        {shown.filter((i) => i.active).map((i) => (
          <div className="herb" key={i.id}>
            <h3>{nameOf(i)}<span className="tag gray">{kindOf(i)}</span></h3>
            <div className="num">{total(i, today)}<span className="muted"> 罐未開封</span></div>
            <div className="zones">{ZONES.map((z) => <div key={z}>{ZN[z]}<b>{sum(i, z)}</b></div>)}</div>
            <button className="pri" onClick={() => post("/movements/open", { itemId: i.id }, opened(i))}>開新罐</button>
            <button style={{ width: "100%", marginTop: 8 }}
              onClick={() => post("/movements/refill", { itemId: i.id, from: "B" }, `${nameOf(i)} 已從上方備用移到原位待用`)}>
              上方備用 → 原位待用
            </button>
            {sum(i, "S") === 0 && <div className="row" style={{ marginTop: 8 }}><span className="tag amber">待補位</span></div>}
          </div>
        ))}
        {!shown.length && <Empty />}
      </div>
    </>
  );
}

function Refill({ usable, today, post, toast }) {
  const list = usable.filter((i) => needsRefill(i, today));
  const refill = (i) => post("/movements/refill", { itemId: i.id }, `${nameOf(i)} 已補位`);
  const all = async () => {
    let done = 0;
    for (const i of list) {
      if (!(await post("/movements/refill", { itemId: i.id }))) break;
      done += 1;
    }
    if (done === list.length) toast(`已補位 ${done} 項`);
  };
  return (
    <>
      <Card title="待補位：上方備用 → 原位">
        <p className="muted">這一單配完再做。依單方、複方與注音排序。</p>
        <Table heads={["藥名", "拿哪一批", "從哪裡拿", "未開封總量", ""]} rows={list.map((i) => {
          const zone = fefo(i, "B", today) ? "B" : "C";
          const batch = fefo(i, zone, today);
          return (
            <tr key={i.id}>
              <td><b>{nameOf(i)}</b></td>
              <td>{batch.lot}<br /><span className="muted">效期 {batch.expiry}</span></td>
              <td>{ZN[zone]}・{kindOf(i)}區</td>
              <td>{total(i, today)}</td>
              <td><button className="pri" onClick={() => refill(i)}>已補位</button></td>
            </tr>
          );
        })} />
        {list.length > 1 && <p><button onClick={all}>全部已補位（{list.length} 項）</button></p>}
      </Card>
      <Card title="上方備用區補貨：中央 → 上方（選用）">
        <p className="muted">需要目標量設定，之後開放。要先搬幾罐可用「盤點・調撥」。</p>
      </Card>
    </>
  );
}

const NEW_RECEIPT = { productId: "", lot: "", expiry: "", supplier: "", date: "", qty: "", why: "" };

function useFields(initial) {
  const [values, setValues] = useState(initial);
  const bind = (key) => ({ value: values[key], onChange: (e) => setValues((v) => ({ ...v, [key]: e.target.value })) });
  return [values, bind, setValues];
}

const productText = (p) => `${p.manufacturer}・${p.tradeName}・${p.pack}${p.confirmed ? "" : "（對應未確認）"}`;

function Receive({ usable, shown, today, finder, post, toast, params }) {
  const [itemId, setItemId] = useState(0);
  const [form, bind, setForm] = useFields({ ...NEW_RECEIPT, date: today });
  const [draft, setDraft] = useState(null);
  const item = usable.find((i) => i.id === itemId);
  const products = item?.products ?? [];
  const minDays = Number(params["expiry.min_days_on_receipt"]);
  const left = form.expiry ? daysFrom(today, form.expiry) : null;
  const short = left !== null && left >= 0 && left < minDays;

  const review = () => {
    if (!item) return toast("請先點選藥品");
    const product = products.find((p) => String(p.id) === form.productId) ?? products[0];
    if (!product) return toast("請先新增廠牌品項");
    const lot = form.lot.trim();
    const qty = Number(form.qty || 0);
    if (!lot || !form.expiry) return toast("批號與有效期限必填（E-EXPIRY-REQUIRED）");
    if (left < 0) return toast("已過期，拒收");
    if (!Number.isInteger(qty) || qty < 1) return toast("請輸入罐數");
    if (!form.date || form.date > today) return toast("請填到貨日（不可填未來）");
    const why = short ? form.why.trim() : "";
    if (short && !why) return toast(`剩餘效期不足 ${minDays} 天，請填收貨原因`);
    const warnings = [];
    if (left > 3650) warnings.push("效期超過 10 年，請再確認是否打錯");
    if (item.batches.some((x) => x.productId === product.id && x.lot === lot && x.expiry !== form.expiry)) {
      warnings.push("同批號已有不同效期，將建立為不同批次");
    }
    setDraft({
      product, warnings,
      body: {
        productId: product.id, lotNo: lot, expiry: form.expiry, supplier: form.supplier.trim(), arrivalDate: form.date,
        qty, shortReason: why, confirmFarExpiry: left > 3650,
      },
    });
  };

  const submit = async () => {
    const { body } = draft;
    if (await post("/movements/receive", body, `${nameOf(item)} 入庫 ${body.qty} 罐`)) {
      setDraft(null);
      setItemId(0);
      setForm({ ...NEW_RECEIPT, date: today });
    }
  };

  if (draft) {
    const d = draft.body;
    const rows = [
      ["藥品", `${nameOf(item)}（${kindOf(item)}）`],
      ["廠牌品項", productText(draft.product)],
      ["批號", d.lotNo],
      ["有效期限", `${d.expiry}（剩 ${daysFrom(today, d.expiry)} 天）`],
      ["供應商", d.supplier || "未填"],
      ["到貨日", d.arrivalDate],
      ["放到", `${ZN.C} ${d.qty} 罐`],
      ...(d.shortReason ? [["短效期原因", d.shortReason]] : []),
    ];
    return (
      <Card title="送出前確認">
        <Table heads={["項目", "內容"]} rows={rows.map(([k, v]) => (
          <tr key={k}><td>{k}</td><td style={{ whiteSpace: "normal" }}>{v}</td></tr>
        ))} />
        {draft.warnings.map((w) => <p key={w}><span className="tag amber">{w}</span></p>)}
        <p className="row">
          <button className="pri" onClick={submit}>確認送出</button>
          <button onClick={() => setDraft(null)}>返回修改</button>
        </p>
      </Card>
    );
  }

  return (
    <>
      {finder}
      <Card title="1. 點選藥品">
        <Pick items={shown.filter((i) => i.active)} value={itemId}
          onPick={(id) => { setItemId(id); setForm((v) => ({ ...v, productId: "" })); }} />
        <p className="row">
          <button onClick={() => { window.location.hash = "master"; }}>清單沒有？新增藥品</button>
          <span className="muted">由調劑人員或藥師建檔</span>
        </p>
      </Card>
      <Card title="2. 登錄到貨">
        <p>藥品：<b>{item ? `${nameOf(item)}（${kindOf(item)}）` : "尚未選擇"}</b>
          {item && !products.length && <span className="tag amber">還沒有廠牌品項，請先到主資料新增</span>}</p>
        <div className="row">
          <label>廠牌品項 <select {...bind("productId")}>
            {products.map((p) => <option key={p.id} value={p.id}>{productText(p)}</option>)}
          </select></label>
          <label>批號 <input maxLength={30} {...bind("lot")} /></label>
          <label>有效期限 <input type="date" {...bind("expiry")} /></label>
          <label>供應商 <input maxLength={40} {...bind("supplier")} /></label>
          <label>到貨日 <input type="date" {...bind("date")} /></label>
        </div>
        <div className="row" style={{ marginTop: 10 }}>
          <label>罐數 <input type="number" min={1} style={{ width: 90 }} {...bind("qty")} /> 罐</label>
          <span className="muted">到貨一律放{ZN.C}；要放上方備用請用調撥。</span>
        </div>
        {short && (
          <p className="row">
            <span className="tag amber">剩餘效期不足 {minDays} 天</span>
            <label>收貨原因 <input maxLength={60} style={{ width: 260 }} {...bind("why")} /></label>
          </p>
        )}
        <p className="row">
          <button className="pri" onClick={review}>下一步：確認內容</button>
          <span className="muted">批號、效期必填，系統不代填。</span>
        </p>
      </Card>
    </>
  );
}

const NEW_COUNT = { productId: "", lot: "", expiry: "", A: "", S: "", B: "", C: "" };

function Init({ usable, shown, today, finder, post, toast, params, reload }) {
  const [itemId, setItemId] = useState(0);
  const [form, bind, setForm] = useFields(NEW_COUNT);
  const [confirmClose, setConfirmClose] = useState(0); // 第一次按下的時間
  const item = usable.find((i) => i.id === itemId);
  const products = item?.products ?? [];

  if (params["init.mode_open"] !== "true") {
    return (
      <Card title="期初建帳已結束">
        <p className="muted">之後的庫存只能由到貨入庫、盤點等作業變動。再建期初會回 E-INIT-CLOSED。</p>
      </Card>
    );
  }
  const active = usable.filter((i) => i.active);
  const done = (i) => i.batches.length > 0;
  const todo = active.filter((i) => !done(i));

  const submit = async () => {
    if (!item) return toast("請先點選藥品");
    const product = products.find((p) => String(p.id) === form.productId) ?? products[0];
    if (!product) return toast("請先新增廠牌品項");
    if (!form.lot.trim() || !form.expiry) return toast("批號與有效期限必填（E-EXPIRY-REQUIRED）");
    const qty = ZONES.map((z) => Number(form[z] || 0));
    if (qty.some((n) => !Number.isInteger(n) || n < 0)) return toast("罐數要填 0 以上的整數");
    if (!qty.some(Boolean)) return toast("請輸入罐數");
    const body = {
      productId: product.id, lotNo: form.lot.trim(), expiry: form.expiry,
      qtyA: qty[0], qtyS: qty[1], qtyB: qty[2], qtyC: qty[3],
    };
    const note = form.expiry < today ? "（此批已過期，請到效期管理報廢）" : "";
    if (await post("/movements/init", body, `${nameOf(item)} 期初已登錄${note}`)) setForm(NEW_COUNT);
  };

  const close = async () => {
    if (!confirmClose || Date.now() - confirmClose > 10000) {
      setConfirmClose(Date.now());
      return toast("再按一次，確認結束期初建帳（之後不能再開啟）");
    }
    if (Date.now() - confirmClose < 800) return; // 連點兩下不算確認
    setConfirmClose(0);
    try {
      await api("/params/init.mode_open", { method: "PUT", body: { value: "false" } });
      await reload();
      toast("期初建帳已結束");
    } catch (e) {
      toast(e.message);
    }
  };

  return (
    <>
      <div className="draft">期初建帳中：照現場實際罐數清點。已建帳 {active.length - todo.length} 種，尚未 {todo.length} 種。</div>
      {finder}
      <Card title="1. 點選藥品">
        <Pick items={shown.filter((i) => i.active)} value={itemId} mark={done}
          onPick={(id) => { setItemId(id); setForm(NEW_COUNT); }} />
        <p className="muted">✓＝已有庫存。同一藥品有多個批號時，一批登錄一次。</p>
      </Card>
      <Card title="2. 清點這一批">
        <p>藥品：<b>{item ? `${nameOf(item)}（${kindOf(item)}）` : "尚未選擇"}</b>
          {item && `　目前帳上：${ZONES.map((z) => `${ZN[z]} ${sum(item, z)}`).join("、")}`}</p>
        <div className="row">
          <label>廠牌品項 <select {...bind("productId")}>
            {products.map((p) => <option key={p.id} value={p.id}>{productText(p)}</option>)}
          </select></label>
          <label>批號 <input maxLength={30} {...bind("lot")} /></label>
          <label>有效期限 <input type="date" {...bind("expiry")} /></label>
        </div>
        <div className="row" style={{ marginTop: 10 }}>
          {ZONES.map((z) => (
            <label key={z}>{ZN[z]} <input type="number" min={0} max={z === "A" || z === "S" ? 1 : undefined}
              style={{ width: 80 }} {...bind(z)} /></label>
          ))}
        </div>
        <p className="row">
          <button className="pri" onClick={submit}>登錄這一批</button>
          <span className="muted">使用中、原位待用各最多 1 罐。</span>
        </p>
      </Card>
      <Card title="尚未建帳">
        <Table heads={["藥名", "類型"]} rows={todo.map((i) => <tr key={i.id}><td>{nameOf(i)}</td><td>{kindOf(i)}</td></tr>)} />
      </Card>
      <Card title="結束期初建帳">
        <p className="muted">由管理者操作，結束後不能再開啟。</p>
        <button onClick={close}>結束期初建帳</button>
      </Card>
    </>
  );
}

const ExpiryTag = ({ days }) =>
  days < 0 ? <span className="tag red">已過期 {-days} 天</span>
    : <span className={`tag ${days <= 30 ? "red" : "amber"}`}>剩 {days} 天</span>;

function Expiry({ usable, today, post, toast }) {
  const [reason, setReason] = useState(REASONS[0]);
  const [pending, setPending] = useState("");
  const rows = usable
    .flatMap((item) => item.batches.map((batch) => ({ item, batch, days: daysFrom(today, batch.expiry) })))
    .filter((r) => r.days <= 90)
    .sort((a, b) => a.days - b.days);

  const dispose = async (item, batch, zone) => {
    const qty = batch[zone.toLowerCase()];
    const id = `${batch.batchId}-${zone}-${qty}`;
    if (pending !== id) {
      setPending(id);
      setTimeout(() => setPending((v) => (v === id ? "" : v)), 6000); // 過一陣子要重新確認
      return toast(`再按一次，確認丟棄 ${nameOf(item)} ${ZN[zone]} ${batch[zone.toLowerCase()]} 罐`);
    }
    setPending("");
    await post("/disposals", { batchId: batch.batchId, zone, qty, reason }, `${nameOf(item)} 已報廢`);
  };

  return (
    <>
      <div className="card row">
        <label>報廢原因 <select value={reason} onChange={(e) => setReason(e.target.value)}>
          {REASONS.map((r) => <option key={r}>{r}</option>)}
        </select></label>
        <span className="muted">按報廢後需再按一次確認，立即扣庫存。</span>
      </div>
      <Card title="90 天內到期與已過期">
        <Table heads={["藥名", "批號", "廠牌", "效期", "狀態", "所在位置", ""]} rows={rows.map(({ item, batch, days }) => {
          const zones = ZONES.filter((z) => batch[z.toLowerCase()]);
          return (
            <tr key={batch.batchId}>
              <td>{nameOf(item)}</td><td>{batch.lot}</td><td>{batch.manufacturer}</td><td>{batch.expiry}</td>
              <td><ExpiryTag days={days} /></td>
              <td style={{ whiteSpace: "normal" }}>{zones.map((z) => `${ZN[z]} ${batch[z.toLowerCase()]}`).join("、")}</td>
              <td>
                <div className="row" style={{ minWidth: 230 }}>
                  {zones.map((z) => <button key={z} onClick={() => dispose(item, batch, z)}>報廢{ZN[z]}</button>)}
                </div>
              </td>
            </tr>
          );
        })} />
      </Card>
    </>
  );
}

function Adjust({ usable, today, post, toast }) {
  const [form, bind] = useFields({ itemId: "", from: "C", to: "B" });
  const stocked = usable.filter((i) => i.batches.length);

  const transfer = () => {
    const item = stocked.find((i) => String(i.id) === form.itemId) ?? stocked[0];
    if (!item) return toast("目前沒有庫存");
    if (form.from === form.to) return toast("來源與目的相同");
    const batch = fefo(item, form.from, today);
    if (!batch) return toast("來源沒有可用的罐");
    post("/movements/transfer", { batchId: batch.batchId, from: form.from, to: form.to, qty: 1 }, "調撥完成");
  };

  return (
    <>
      <Card title="盤點"><p className="muted">盤點功能之後開放。</p></Card>
      <Card title="調撥">
        <div className="row">
          <label>藥品 <select {...bind("itemId")}>
            {stocked.map((i) => <option key={i.id} value={i.id}>{nameOf(i)}</option>)}
          </select></label>
          <label>從 <select {...bind("from")}>{["C", "B", "S"].map((z) => <option key={z} value={z}>{ZN[z]}</option>)}</select></label>
          <label>到 <select {...bind("to")}>{["B", "C", "S"].map((z) => <option key={z} value={z}>{ZN[z]}</option>)}</select></label>
          <button onClick={transfer}>調撥 1 罐</button>
        </div>
      </Card>
    </>
  );
}

function Log({ stock, reverse }) {
  // 異動清單隨庫存一起重新載入
  return (
    <Card title="最近 200 筆異動">
      <Table heads={["#", "發生時間", "類型", "藥名", "內容", "人員", ""]} rows={stock.movements.map((m) => (
        <tr key={m.id}>
          <td>{m.id}</td>
          <td>{m.occurredAt}{m.backdated && <span className="tag amber">補登</span>}</td>
          <td>{TYPES[m.type]}</td>
          <td>{m.processing ? `${m.itemName}（${m.processing}）` : m.itemName}</td>
          <td style={{ whiteSpace: "normal" }}>
            {[ZN[m.from], ZN[m.to]].filter(Boolean).join(" → ")} {m.qty} 罐・批號 {m.lot}{m.reason && `・${m.reason}`}
            {m.supplier && `・${m.supplier}`}{m.arrivalDate && `・到貨 ${m.arrivalDate}`}
          </td>
          <td>{m.actor}</td>
          <td>{m.reversed || m.type === "REV"
            ? <span className="tag gray">不可沖銷</span>
            : <button onClick={() => reverse(m.id)}>沖銷</button>}</td>
        </tr>
      ))} />
    </Card>
  );
}

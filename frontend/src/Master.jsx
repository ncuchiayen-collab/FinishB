import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "./api.js";
import { Card, Table } from "./ui.jsx";

const TABS = ["藥品", "廠牌品項", "匯入", "叫貨設定"];
const TYPE_NAMES = { EXTRACT_SINGLE: "單方", EXTRACT_FORMULA: "複方", HERB: "飲片" };
const PROCESSING = ["生", "炙", "炒", "薑製", "酒製", "鹽製"];
const itemLabel = (name, processing) => (processing ? `${name}（${processing}）` : name);
const State = ({ active }) =>
  active ? <span className="tag teal">啟用</span> : <span className="tag gray">已停用</span>;

export default function Master({ toast }) {
  const [tab, setTab] = useState("藥品");
  const [data, setData] = useState({ items: [], manufacturers: [], products: [] });
  const busy = useRef(false);

  const load = useCallback(async () => {
    const [items, manufacturers, products] = await Promise.all(
      ["/items", "/manufacturers", "/products"].map((p) => api(p)));
    setData({ items, manufacturers, products });
  }, []);

  useEffect(() => { load().catch((e) => toast(e.message)); }, [load, toast]);

  /** 執行一個寫入動作後重新載入；進行中忽略重複點擊。成功回傳 true。 */
  const run = async (action, done) => {
    if (busy.current) return false;
    busy.current = true;
    try {
      const result = await action();
      await load();
      if (done) toast(typeof done === "function" ? done(result) : done);
      return true;
    } catch (e) {
      toast(e.message);
      return false;
    } finally {
      busy.current = false;
    }
  };

  return (
    <>
      <div className="card row seg">
        {TABS.map((t) => (
          <button key={t} className={t === tab ? "on" : ""} onClick={() => setTab(t)}>{t}</button>
        ))}
      </div>
      {tab === "藥品" && <Items items={data.items} run={run} />}
      {tab === "廠牌品項" && <Products {...data} run={run} toast={toast} />}
      {tab === "匯入" && <Import run={run} toast={toast} />}
      {tab === "叫貨設定" && (
        <Card title="叫貨設定"><p className="muted">叫貨點與目標量要等庫存功能完成後開放。</p></Card>
      )}
    </>
  );
}

function useForm(initial) {
  const [values, setValues] = useState(initial);
  const bind = (key) => ({ value: values[key], onChange: (e) => setValues((v) => ({ ...v, [key]: e.target.value })) });
  const set = (key, value) => setValues((v) => ({ ...v, [key]: value }));
  return [values, bind, () => setValues(initial), set];
}

function Items({ items, run }) {
  const [form, bind, reset] = useForm({ name: "", type: "EXTRACT_SINGLE", processing: "", zhuyin: "" });
  const [edits, setEdits] = useState({});

  const add = async () => {
    const ok = await run(() => api("/items", { method: "POST", body: form }), (r) =>
      r.similar.length ? `已新增。注意：另有名稱相近的藥品：${r.similar.join("、")}` : "已新增");
    if (ok) reset();
  };

  return (
    <>
      <Card title="新增藥品">
        <div className="row">
          <label>藥名 <input maxLength={50} {...bind("name")} /></label>
          <label>類型 <select {...bind("type")}>
            <option value="EXTRACT_SINGLE">單方</option>
            <option value="EXTRACT_FORMULA">複方</option>
          </select></label>
          <label>炮製 <select {...bind("processing")}>
            <option value="">未標示</option>
            {PROCESSING.map((p) => <option key={p}>{p}</option>)}
          </select></label>
          <label>注音排序 <input placeholder="留空自動帶入" {...bind("zhuyin")} /></label>
          <button className="pri" onClick={add}>新增</button>
        </div>
        <p className="muted">同藥名、同類型、同炮製不可重複。藥名與炮製建立後不能改，打錯請停用後重建。注音表沒有的字，需自己填。</p>
      </Card>
      <Card title="藥品清單">
        <Table
          heads={["代碼", "藥名", "炮製", "類型", "注音", "狀態", ""]}
          rows={items.map((i) => (
            <tr key={i.id}>
              <td>{i.code}</td>
              <td>{i.name}</td>
              <td>{i.processing || <span className="muted">未標示</span>}</td>
              <td>{TYPE_NAMES[i.type]}</td>
              <td>
                <input style={{ width: 170 }} value={edits[i.id] ?? i.zhuyin}
                  onChange={(e) => setEdits((v) => ({ ...v, [i.id]: e.target.value }))} />
              </td>
              <td><State active={i.active} /></td>
              <td>
                <button onClick={async () => {
                  const body = { zhuyin: edits[i.id] ?? i.zhuyin, category: i.category, note: i.note };
                  if (await run(() => api(`/items/${i.id}`, { method: "PUT", body }), "已儲存")) {
                    setEdits(({ [i.id]: _, ...rest }) => rest);
                  }
                }}>存注音</button>{" "}
                <button onClick={() => run(
                  () => api(`/items/${i.id}/${i.active ? "deactivate" : "activate"}`, { method: "POST" }),
                  i.active ? "已停用" : "已啟用")}>{i.active ? "停用" : "啟用"}</button>
              </td>
            </tr>
          ))}
        />
      </Card>
    </>
  );
}

function Products({ items, manufacturers, products, run, toast }) {
  const [form, bind, reset, set] = useForm({ itemId: "", manufacturerId: "", tradeName: "", pack: "" });
  const [maker, setMaker] = useState("");
  const [reason, setReason] = useState("");
  const [checked, setChecked] = useState([]);
  const activeMakers = manufacturers.filter((m) => m.active);
  const makerId = form.manufacturerId || activeMakers[0]?.id || "";

  // 只送出目前仍可勾選的品項（勾選後又被停用或已確認的要排除）
  const selectable = (p) => p.active && !(p.mappingStatus === "CONFIRMED" && p.substitutable);
  const chosen = checked.filter((id) => products.some((p) => p.id === id && selectable(p)));

  const add = async () => {
    const pack = form.pack.trim().match(/^(\d+(?:\.\d{1,2})?)\s*([^\d\s.]+)$/);
    if (!form.itemId || !makerId || !form.tradeName.trim() || !pack) {
      toast("藥品、製造商、商品名稱、包裝規格（例 200 g）都要填");
      return;
    }
    const body = {
      itemId: Number(form.itemId), manufacturerId: Number(makerId),
      tradeName: form.tradeName, packSize: Number(pack[1]), packUnit: pack[2],
    };
    if (await run(() => api("/products", { method: "POST", body }), "已新增，狀態為對應未確認")) reset();
  };

  const confirm = async () => {
    if (!chosen.length) { toast("請先勾選品項"); return; }
    const body = { ids: chosen, substitutable: true };
    if (await run(() => api("/products/confirm", { method: "POST", body }), (r) => `已確認 ${r.confirmed} 項`)) {
      setChecked([]);
    }
  };

  return (
    <>
      <Card title="新增廠牌品項">
        <div className="row">
          <label>藥品 <select {...bind("itemId")}>
            <option value="">請選擇</option>
            {items.filter((i) => i.active).map((i) => (
              <option key={i.id} value={i.id}>{itemLabel(i.name, i.processing)}</option>
            ))}
          </select></label>
          <label>製造商 <select {...bind("manufacturerId")} value={makerId}>
            {!activeMakers.length && <option value="">請先新增製造商</option>}
            {activeMakers.map((m) => <option key={m.id} value={m.id}>{m.name}</option>)}
          </select></label>
          <label>商品名稱（照包裝抄） <input maxLength={100} {...bind("tradeName")} /></label>
          <label>包裝規格 <input placeholder="200 g" style={{ width: 100 }} {...bind("pack")} /></label>
          <button className="pri" onClick={add}>新增</button>
        </div>
        <div className="row" style={{ marginTop: 10 }}>
          <label>清單沒有的製造商 <input maxLength={60} value={maker} onChange={(e) => setMaker(e.target.value)} /></label>
          <button onClick={async () => {
            const created = (r) => { set("manufacturerId", String(r.id)); return "已新增製造商"; };
            if (await run(() => api("/manufacturers", { method: "POST", body: { name: maker } }), created)) {
              setMaker("");
            }
          }}>新增製造商</button>
        </div>
      </Card>
      <Card title="廠牌品項清單">
        <Table
          heads={["選取", "藥品", "製造商", "商品名稱", "包裝", "對應", "狀態", ""]}
          rows={products.map((p) => (
            <tr key={p.id}>
              <td>
                {selectable(p) && (
                  <input type="checkbox" aria-label={`選取 ${p.tradeName}`} style={{ minHeight: "auto", width: 22, height: 22 }}
                    checked={checked.includes(p.id)}
                    onChange={(e) => setChecked((c) => (e.target.checked ? [...c, p.id] : c.filter((x) => x !== p.id)))} />
                )}
              </td>
              <td>{itemLabel(p.itemName, p.processing)}</td>
              <td>{p.manufacturer}</td>
              <td>{p.tradeName}</td>
              <td>{p.packSize} {p.packUnit}</td>
              <td>
                {p.mappingStatus === "CONFIRMED"
                  ? <span className="tag teal">{p.substitutable ? "已確認可替代" : "已確認"}</span>
                  : <span className="tag amber">對應未確認</span>}
              </td>
              <td><State active={p.active} /></td>
              <td>
                {p.mappingStatus === "CONFIRMED" && (
                  <>
                    <button onClick={async () => {
                      if (await run(() => api(`/products/${p.id}/revoke`, { method: "POST", body: { reason } }), "已撤回確認")) {
                        setReason("");
                      }
                    }}>撤回確認</button>{" "}
                  </>
                )}
                <button onClick={() => run(
                  () => api(`/products/${p.id}/${p.active ? "deactivate" : "activate"}`, { method: "POST" }),
                  p.active ? "已停用" : "已啟用")}>{p.active ? "停用" : "啟用"}</button>
              </td>
            </tr>
          ))}
        />
        <div className="row" style={{ marginTop: 10 }}>
          <button className="pri" onClick={confirm}>藥師確認勾選的品項</button>
          <label>撤回原因 <input maxLength={200} value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        </div>
      </Card>
    </>
  );
}

function Import({ run, toast }) {
  const file = useRef();
  const [report, setReport] = useState(null);

  const upload = async () => {
    const chosen = file.current.files[0];
    if (!chosen) { toast("請先選擇檔案"); return; }
    const form = new FormData();
    form.append("file", chosen);
    setReport(null);
    await run(async () => setReport(await api("/imports", { method: "POST", form })), "匯入完成");
  };

  return (
    <>
      <Card title="從檔案匯入藥品與廠牌品項">
        <p className="muted">接受 CSV 或 Excel（.xlsx）。欄位依序：藥名、類型、炮製、注音、製造商、商品名稱、包裝規格、單位。含公式的列不收；已存在的列略過；匯入的品項一律「對應未確認」。</p>
        <div className="row">
          <input type="file" accept=".csv,.xlsx" ref={file} />
          <button className="pri" onClick={upload}>匯入</button>
        </div>
      </Card>
      {report && (
        <Card title="匯入結果">
          <p>
            <span className="tag teal">新增 {report.created} 列</span>{" "}
            <span className="tag gray">略過 {report.skipped} 列</span>{" "}
            <span className="tag red">失敗 {report.failed.length} 列</span>
          </p>
          {report.failed.length > 0 && (
            <Table heads={["列號", "原因"]}
              rows={report.failed.map((f) => <tr key={f.row}><td>{f.row}</td><td>{f.reason}</td></tr>)} />
          )}
        </Card>
      )}
    </>
  );
}

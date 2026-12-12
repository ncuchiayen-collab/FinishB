import { useCallback, useEffect, useRef, useState } from "react";
import { api, devUsers, signInAs } from "./api.js";
import Master from "./Master.jsx";
import Stock from "./Stock.jsx";
import { needsRefill } from "./stock.js";
import { Card } from "./ui.jsx";

// 選單與 Mockup 相同；尚未接資料庫的頁面先標示未開放
const PAGES = {
  home: "首頁", open: "開新罐", refill: "待補位／上方補貨", order: "叫貨建議", search: "藥品查詢",
  receive: "到貨入庫", init: "期初建帳", expiry: "效期管理", adjust: "盤點・調撥", master: "主資料與目標量",
  log: "異動紀錄", settings: "參數與帳號",
};
const STOCK_PAGES = ["open", "refill", "receive", "init", "expiry", "adjust", "log"];
const ROLE_NAMES = { DISPENSER: "調劑人員", PHARMACIST: "藥師", MANAGER: "管理者", ASSISTANT: "診所助理" };
const pageFromHash = () => (window.location.hash.slice(1) in PAGES ? window.location.hash.slice(1) : "master");

export default function App() {
  const [page, setPage] = useState(pageFromHash);
  const [users, setUsers] = useState(undefined); // undefined 載入中、null 無法免登入
  const [user, setUser] = useState(null);
  const [message, setMessage] = useState("");
  const [data, setData] = useState(null); // 庫存、異動、參數
  const timer = useRef();

  const toast = useCallback((text, undo) => {
    setMessage({ text, undo });
    clearTimeout(timer.current);
    timer.current = setTimeout(() => setMessage(""), 6000);
  }, []);

  const reload = useCallback(async () => {
    const [stock, movements, list] = await Promise.all(["/stock", "/movements", "/params"].map((p) => api(p)));
    const fresh = { stock: { ...stock, movements }, params: Object.fromEntries(list.map((p) => [p.key, p.value])) };
    setData(fresh);
    return fresh;
  }, []);

  const switchUser = useCallback(async (name) => {
    setUser(null);
    try {
      setUser(await signInAs(name));
    } catch (e) {
      toast(e.message);
    }
  }, [toast]);

  useEffect(() => {
    const onHash = () => setPage(pageFromHash());
    window.addEventListener("hashchange", onHash);
    devUsers()
      .then((list) => {
        setUsers(list);
        if (list) switchUser(list[0].username);
      })
      .catch(() => setUsers(null));
    return () => window.removeEventListener("hashchange", onHash);
  }, [switchUser]);

  // 換頁或換使用者就重新讀庫存（多人同時使用時看到最新數字）
  useEffect(() => { if (user) reload().catch((e) => toast(e.message)); }, [user, page, reload, toast]);

  const pending = data ? data.stock.items.filter((i) => needsRefill(i, data.stock.today)).length : 0;

  return (
    <>
      <div className="app">
        <nav>
          <b>藥匣</b>
          {Object.entries(PAGES).map(([key, title]) => (
            <button key={key} className={key === page ? "on" : ""} onClick={() => { window.location.hash = key; }}>
              {title}
              {key === "refill" && pending > 0 && <span className="tag amber">{pending}</span>}
            </button>
          ))}
        </nav>
        <main>
          <div className="draft">開發版：免登入切換示範帳號。這裡的資料會寫進資料庫，庫存異動不能刪除，只能沖銷。</div>
          <header>
            <h1>{PAGES[page]}</h1>
            {users && (
              <div className="tools">
                <label>
                  目前使用者{" "}
                  <select value={user?.username ?? ""} onChange={(e) => switchUser(e.target.value)}>
                    {users.map((u) => (
                      <option key={u.username} value={u.username}>{u.displayName}（{ROLE_NAMES[u.role]}）</option>
                    ))}
                  </select>
                </label>
              </div>
            )}
          </header>
          {users === null && (
            <Card title="無法連線或尚未開放登入">
              <p>登入畫面尚未製作。開發時請用 docker-compose.dev.yml 啟動。</p>
            </Card>
          )}
          {user && (page === "master" ? (
            <Master key={user.username} toast={toast} />
          ) : STOCK_PAGES.includes(page) ? (
            data && <Stock key={`${page}-${user.username}`} page={page} stock={data.stock} params={data.params}
              reload={reload} toast={toast} />
          ) : (
            <Card title="尚未開放">
              <p className="muted">這一頁之後才會接上。畫面設計請看 Mockup（localhost:8123）。</p>
            </Card>
          ))}
        </main>
      </div>
      <div className="toast" role="status" hidden={!message}>
        <span>{message?.text}</span>
        {message?.undo && <button onClick={() => { setMessage(""); message.undo(); }}>按錯了，沖銷</button>}
      </div>
    </>
  );
}

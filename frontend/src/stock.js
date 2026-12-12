// 庫存畫面共用的計算；後端回傳的批次已依效期排序（FEFO）
export const ZN = { A: "使用中", S: "原位待用", B: "上方備用", C: "中央儲藏" };
export const ZONES = Object.keys(ZN);
export const ZY = "ㄅㄆㄇㄈㄉㄊㄋㄌㄍㄎㄏㄐㄑㄒㄓㄔㄕㄖㄗㄘㄙㄧㄨㄩㄚㄛㄜㄝㄞㄟㄠㄡㄢㄣㄤㄥㄦ";

export const kindOf = (item) => (item.type === "EXTRACT_FORMULA" ? "複方" : "單方");
export const nameOf = (item) => (item.processing ? `${item.name}（${item.processing}）` : item.name);
export const daysFrom = (today, date) => Math.round((Date.parse(date) - Date.parse(today)) / 864e5);
export const sum = (item, zone) => item.batches.reduce((n, b) => n + b[zone.toLowerCase()], 0);
export const good = (item, zone, today) =>
  item.batches.reduce((n, b) => n + (b.expiry < today ? 0 : b[zone.toLowerCase()]), 0);
export const total = (item, today) => good(item, "S", today) + good(item, "B", today) + good(item, "C", today);
export const fefo = (item, zone, today) =>
  item.batches.find((b) => b[zone.toLowerCase()] > 0 && b.expiry >= today);
// 原位待用未達這個藥品的上限，而且後面還有罐可以補
export const needsRefill = (item, today) =>
  sum(item, "S") < item.maxStandby && good(item, "B", today) + good(item, "C", today) > 0;

/** 區網是 http，不能用 crypto.randomUUID。 */
const newKey = () => `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;

// 結果不明（斷線、伺服器錯誤）的請求：同樣內容再送時沿用同一個鍵，後端只會記一次。
// 放在模組層，換頁重建畫面也不會遺失。
const unsure = new Map();
export function keyFor(signature) {
  if (!unsure.has(signature)) unsure.set(signature, newKey());
  return unsure.get(signature);
}
export function settle(signature, error) {
  if (!error || (error.status && error.status < 500)) unsure.delete(signature);
}

/**
 * 廠牌尚未全部經藥師確認可替代時，罐數依廠牌品項分開顯示（IR-5，2026-12-12 使用者裁示）。
 * 回傳的每一組都可當作一個「藥品」傳給 sum／total／fefo。
 */
export function brandGroups(item) {
  const ids = [...new Set([...item.products.map((p) => p.id), ...item.batches.map((b) => b.productId)])];
  const find = (id) => item.products.find((p) => p.id === id);
  const pooled = ids.length <= 1 || ids.every((id) => find(id)?.confirmed && find(id)?.substitutable);
  if (pooled) return [{ ...item, maker: null }];
  const groups = ids.map((id) => {
    const batches = item.batches.filter((b) => b.productId === id);
    const source = find(id) ?? batches[0];
    return { ...item, productId: id, batches, maker: source.manufacturer, trade: source.tradeName };
  });
  return groups.map((g) => (groups.filter((x) => x.maker === g.maker).length > 1
    ? { ...g, maker: `${g.maker} ${g.trade}` } : g));
}

export const groupName = (g) => `${nameOf(g)}${g.maker ? `・${g.maker}` : ""}`;

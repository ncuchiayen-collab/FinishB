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
export const needsRefill = (item, today) =>
  sum(item, "S") === 0 && good(item, "B", today) + good(item, "C", today) > 0;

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

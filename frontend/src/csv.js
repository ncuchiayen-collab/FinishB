// 匯出 CSV：UTF-8 BOM 讓 Excel 正確顯示中文；= + - @ 開頭的值加單引號，避免被當成公式（spec-060 §4）
const cell = (value) => {
  let text = value === null || value === undefined ? "" : String(value);
  if (/^[=+\-@\t\r]/.test(text)) text = `'${text}`;
  return `"${text.replace(/"/g, '""')}"`;
};

export const toCsv = (heads, rows) => "﻿" + [heads, ...rows].map((r) => r.map(cell).join(",")).join("\r\n");

export function download(name, heads, rows) {
  const url = URL.createObjectURL(new Blob([toCsv(heads, rows)], { type: "text/csv;charset=utf-8" }));
  const link = document.createElement("a");
  link.href = url;
  link.download = `${name}.csv`;
  link.click();
  URL.revokeObjectURL(url);
}

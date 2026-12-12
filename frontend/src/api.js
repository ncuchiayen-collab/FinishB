// 權杖只放記憶體，重新整理頁面即重新取得
let token = null;
let username = null;

async function request(path, { method = "GET", body, form, key } = {}) {
  const headers = {};
  if (key) headers["Idempotency-Key"] = key;
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  return fetch(`/api/v1${path}`, { method, headers, body: form ?? (body === undefined ? undefined : JSON.stringify(body)) });
}

export async function signInAs(name) {
  token = null;
  username = name;
  const res = await request("/auth/dev-login", { method: "POST", body: { username: name } });
  if (!res.ok) throw new Error("無法切換使用者");
  const data = await res.json();
  token = data.token;
  return data.user;
}

export async function api(path, options) {
  let res = await request(path, options);
  if (res.status === 401 && username) { // 權杖過期
    await signInAs(username);
    res = await request(path, options);
  }
  const text = await res.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    // 非 JSON 回應（例如上傳檔案過大時的錯誤頁）
  }
  if (!res.ok) {
    const message = res.status === 403 ? "目前的使用者沒有這項權限"
      : res.status === 413 ? "檔案太大（上限 2 MB）"
      : data?.message || `操作失敗（${res.status}）`;
    // status 讓呼叫端分辨「伺服器明確拒絕」與「不知道有沒有成功」
    throw Object.assign(new Error(message), { status: res.status });
  }
  return data;
}

export async function devUsers() {
  const res = await request("/auth/dev-users");
  return res.ok ? res.json() : null;
}

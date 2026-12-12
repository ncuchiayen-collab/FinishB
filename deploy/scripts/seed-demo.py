"""練習版示範資料（藥廠與藥品皆為虛構情境）。用法見 README「練習版」。

庫存異動不能刪除，所以只灌空的練習版（預設 8181），不要指向正式資料庫。
"""
import datetime
import json
import urllib.request
import uuid

BASE = "http://127.0.0.1:8181/api/v1"  # 只灌練習版


def call(token, path, body=None, method="POST"):
    headers = {"Content-Type": "application/json", "Idempotency-Key": str(uuid.uuid4())}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req) as res:
        text = res.read().decode("utf-8")
    return json.loads(text) if text else None


def login(name):
    return call(None, "/auth/dev-login", {"username": name})["token"]


disp, pharm, assist = login("demo-dispenser"), login("demo-pharmacist"), login("demo-assistant")
assert not call(disp, "/items", method="GET"), "練習版已有資料，不重複灌"

maker_a = call(disp, "/manufacturers", {"name": "示範藥廠甲"})["id"]
maker_b = call(disp, "/manufacturers", {"name": "示範藥廠乙"})["id"]

def days(n):
    return (datetime.date.today() + datetime.timedelta(days=n)).isoformat()


NEAR, SOON, PAST = days(24), days(79), days(-11)  # 30 天內、90 天內、已過期
S, F = "EXTRACT_SINGLE", "EXTRACT_FORMULA"
# 藥名, 類型, [(廠, 商品名, [(批號, 效期, A, S, B, C)], (上方目標, 叫貨點, 叫到))]
DRUGS = [
    ("甘草", S, [(maker_a, "甘草濃縮散", [("GC2601", days(262), 1, 1, 2, 6), ("GC2602", days(566), 0, 0, 0, 4)], (4, 5, 15))]),
    ("黃耆", S, [(maker_a, "黃耆濃縮散", [("HQ2601", NEAR, 1, 0, 3, 2)], (5, 6, 12))]),
    ("當歸", S, [(maker_a, "當歸濃縮散", [("DG2601", days(475), 1, 1, 0, 1)], (3, 5, 10))]),
    ("杏仁", S, [(maker_b, "杏仁濃縮散", [("XR2601", PAST, 0, 0, 1, 0), ("XR2602", days(415), 1, 1, 1, 3)], (2, 3, 8))]),
    ("白朮", S, [(maker_a, "白朮濃縮散", [("BZ2601", days(536), 1, 1, 2, 3)], (3, 4, 10)),
                (maker_b, "白朮濃縮粉", [("BZ9001", days(323), 0, 0, 0, 2)], (0, 1, 4))]),
    ("四物湯", F, [(maker_a, "四物湯濃縮散", [("SW2601", SOON, 1, 1, 1, 0)], (3, 4, 10))]),
    ("六味地黃丸", F, [(maker_b, "六味地黃丸濃縮散", [("LW2601", days(658), 1, 0, 2, 5)], (4, 4, 10))]),
    ("葛根湯", F, [(maker_a, "葛根湯濃縮散", [("GG2601", days(443), 1, 1, 3, 8)], (3, 4, 10))]),
]

pars, confirmed = [], []
for name, kind, brands in DRUGS:
    item = call(disp, "/items", {"name": name, "type": kind})["id"]
    for maker, trade, batches, par in brands:
        product = call(disp, "/products", {"itemId": item, "manufacturerId": maker, "tradeName": trade,
                                           "packSize": 200, "packUnit": "g"})["id"]
        if len(brands) == 1:
            confirmed.append(product)
        pooled = len(brands) == 1
        pars.append({"itemId": item, "productId": 0 if pooled else product,
                     "target": par[0], "reorderPoint": par[1], "orderUpTo": par[2]})
        for lot, expiry, a, s, b, c in batches:
            call(disp, "/movements/init", {"productId": product, "lotNo": lot, "expiry": expiry,
                                           "qtyA": a, "qtyS": s, "qtyB": b, "qtyC": c})

call(pharm, "/products/confirm", {"ids": confirmed, "substitutable": True})
call(assist, "/par-policies", {"rows": pars}, "PUT")

rows = call(disp, "/reorder-suggestions", method="GET")
print("藥品", len(DRUGS), "／建議叫貨", sum(r["suggested"] > 0 for r in rows),
      "／可上方補貨", sum(r["target"] > r["spare"] and r["central"] > 0 for r in rows))

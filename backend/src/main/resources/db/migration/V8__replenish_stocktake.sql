-- 目標量與叫貨標記（spec-040）、盤點暫存（spec-030 §8）
CREATE SCHEMA IF NOT EXISTS replenish;

-- product_id = 0 表示標準藥品層；大於 0 表示廠牌品項層（可替代確認前）
CREATE TABLE replenish.par_policy (
  clinic_id     bigint NOT NULL DEFAULT 1,
  item_id       bigint NOT NULL,
  product_id    bigint NOT NULL DEFAULT 0,
  target_spare  integer NOT NULL CHECK (target_spare BETWEEN 0 AND 999),
  reorder_point integer NOT NULL CHECK (reorder_point BETWEEN 0 AND 999),
  order_up_to   integer NOT NULL CHECK (order_up_to BETWEEN 0 AND 999),
  updated_by    bigint NOT NULL REFERENCES core.app_user(id),
  updated_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (item_id, product_id)
);

-- 已叫貨只是標記，不是庫存；取消標記可刪除（稽核另有紀錄）
CREATE TABLE replenish.reorder_mark (
  clinic_id  bigint NOT NULL DEFAULT 1,
  item_id    bigint NOT NULL,
  product_id bigint NOT NULL DEFAULT 0,
  qty        integer NOT NULL CHECK (qty > 0),
  marked_at  timestamptz NOT NULL DEFAULT now(),
  marked_by  bigint NOT NULL REFERENCES core.app_user(id),
  PRIMARY KEY (item_id, product_id)
);

GRANT USAGE ON SCHEMA replenish TO tcm_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON replenish.par_policy, replenish.reorder_mark TO tcm_app;

-- 盤點送出前的暫存；送出後差異寫進帳本（ADJ），暫存刪除
CREATE TABLE inventory.stocktake_draft (
  actor_id    bigint NOT NULL REFERENCES core.app_user(id),
  batch_id    bigint NOT NULL REFERENCES inventory.batch(id),
  location_id bigint NOT NULL REFERENCES inventory.location(id),
  counted_qty integer NOT NULL CHECK (counted_qty BETWEEN 0 AND 999),
  book_qty    integer NOT NULL,
  input_at    timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (actor_id, batch_id, location_id)
);
GRANT SELECT, INSERT, UPDATE, DELETE ON inventory.stocktake_draft TO tcm_app;

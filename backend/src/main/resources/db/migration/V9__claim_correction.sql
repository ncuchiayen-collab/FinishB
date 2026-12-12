-- 補貨任務認領（spec-040 §3）：有認領＝補貨中；超過 2 小時視為自動釋放
CREATE TABLE replenish.restock_claim (
  item_id    bigint NOT NULL,
  product_id bigint NOT NULL DEFAULT 0,
  claimed_by bigint NOT NULL REFERENCES core.app_user(id),
  claimed_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (item_id, product_id)
);
GRANT SELECT, INSERT, UPDATE, DELETE ON replenish.restock_claim TO tcm_app;

-- 批號、效期打錯時由藥師更正（spec-050 §5），前後值記在 audit_log
GRANT UPDATE (lot_no, expiry_date) ON inventory.batch TO tcm_app;

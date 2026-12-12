-- 一次按鍵＝一筆作業（可含多筆異動）：用於整組沖銷與重送防護。帳本以 ref_type='op'、ref_id 指向這裡。
CREATE TABLE inventory.operation (
  id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id       bigint NOT NULL DEFAULT 1,
  op_type         text NOT NULL,
  idempotency_key text NOT NULL,
  actor_id        bigint NOT NULL REFERENCES core.app_user(id),
  backdated       boolean NOT NULL DEFAULT false,
  created_at      timestamptz NOT NULL DEFAULT now(),
  UNIQUE (actor_id, idempotency_key)
);
CREATE INDEX stock_movement_op_idx ON inventory.stock_movement (ref_id) WHERE ref_type = 'op';
GRANT SELECT, INSERT ON inventory.operation TO tcm_app;

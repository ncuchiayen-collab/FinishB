-- inventory：帳本與餘額骨架（IR-1、IR-2）。批次與儲位外鍵於 E1／E2 補上。

CREATE TABLE inventory.stock_movement (
  id               bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id        bigint NOT NULL DEFAULT 1,
  move_type        text NOT NULL CHECK (move_type IN ('INI','RCV','TRF','RPL','OPN','EMP','DSP','ADJ','REV')),
  batch_id         bigint NOT NULL,
  from_location_id bigint,
  to_location_id   bigint,
  qty              integer NOT NULL CHECK (qty > 0),
  reason           text,
  actor_id         bigint NOT NULL REFERENCES core.app_user(id),
  occurred_at      timestamptz NOT NULL,
  recorded_at      timestamptz NOT NULL DEFAULT now(),
  ref_type         text,
  ref_id           bigint,
  reversal_of      bigint UNIQUE REFERENCES inventory.stock_movement(id),
  idempotency_key  text UNIQUE,
  CHECK (from_location_id IS NOT NULL OR to_location_id IS NOT NULL),
  -- IR-6：報廢與盤點調整必填原因
  CHECK (move_type NOT IN ('DSP','ADJ','REV') OR length(btrim(coalesce(reason, ''))) > 0)
);
CREATE INDEX stock_movement_batch_idx ON inventory.stock_movement (batch_id, occurred_at);

CREATE TRIGGER stock_movement_append_only BEFORE UPDATE OR DELETE ON inventory.stock_movement
  FOR EACH ROW EXECUTE FUNCTION core.reject_change();
CREATE TRIGGER stock_movement_no_truncate BEFORE TRUNCATE ON inventory.stock_movement
  FOR EACH STATEMENT EXECUTE FUNCTION core.reject_change();

CREATE TABLE inventory.stock_balance (
  batch_id    bigint NOT NULL,
  location_id bigint NOT NULL,
  qty         integer NOT NULL CHECK (qty >= 0),
  PRIMARY KEY (batch_id, location_id)
);

GRANT USAGE ON SCHEMA inventory TO tcm_app;
GRANT SELECT, INSERT ON inventory.stock_movement TO tcm_app;
GRANT SELECT, INSERT, UPDATE ON inventory.stock_balance TO tcm_app;

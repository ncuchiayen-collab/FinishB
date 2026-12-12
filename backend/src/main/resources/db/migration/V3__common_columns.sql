-- spec-010 §2 通則：業務表含 clinic_id、created_at、created_by
ALTER TABLE core.user_role
  ADD COLUMN clinic_id  bigint NOT NULL DEFAULT 1,
  ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
  ADD COLUMN created_by bigint REFERENCES core.app_user(id);
ALTER TABLE core.sys_param
  ADD COLUMN clinic_id  bigint NOT NULL DEFAULT 1;
ALTER TABLE inventory.stock_balance
  ADD COLUMN clinic_id  bigint NOT NULL DEFAULT 1,
  ADD COLUMN created_at timestamptz NOT NULL DEFAULT now(),
  ADD COLUMN created_by bigint REFERENCES core.app_user(id);

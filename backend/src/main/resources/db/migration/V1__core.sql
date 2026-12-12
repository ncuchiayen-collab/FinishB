-- core：帳號、角色、參數、稽核（spec-010）

CREATE FUNCTION core.reject_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION '% 為唯加資料表，不得 %（IR-1）', TG_TABLE_NAME, TG_OP;
END $$;

CREATE TABLE core.app_user (
  id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id     bigint NOT NULL DEFAULT 1,
  username      text NOT NULL UNIQUE,
  password_hash text NOT NULL,
  display_name  text NOT NULL,
  active        boolean NOT NULL DEFAULT true,
  created_at    timestamptz NOT NULL DEFAULT now(),
  created_by    bigint REFERENCES core.app_user(id)
);

CREATE TABLE core.user_role (
  user_id bigint NOT NULL REFERENCES core.app_user(id),
  role    text NOT NULL CHECK (role IN ('DISPENSER','PHARMACIST','MANAGER','ADMIN','ASSISTANT')),
  PRIMARY KEY (user_id, role)
);

CREATE TABLE core.sys_param (
  key         text PRIMARY KEY,
  value       text NOT NULL,
  description text NOT NULL,
  updated_by  bigint REFERENCES core.app_user(id),
  updated_at  timestamptz NOT NULL DEFAULT now()
);

INSERT INTO core.sys_param(key, value, description) VALUES
  ('expiry.alert_days',          '90,60,30', '效期提醒門檻（天）'),
  ('expiry.min_days_on_receipt', '180',      '到貨剩餘效期低於此值需填原因'),
  ('par.default_target',         '0',        '未設定者不進上方補貨清單'),
  ('movement.backdate_hours',    '72',       '可補登之最長回溯時數'),
  ('init.mode_open',             'true',     '期初模式；關閉後不可重開');

CREATE TABLE core.audit_log (
  id        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id bigint NOT NULL DEFAULT 1,
  actor_id  bigint REFERENCES core.app_user(id),
  action    text NOT NULL,
  entity    text NOT NULL,
  entity_id text NOT NULL,
  before    jsonb,
  after     jsonb,
  reason    text,
  at        timestamptz NOT NULL DEFAULT now()
);
CREATE TRIGGER audit_log_append_only BEFORE UPDATE OR DELETE ON core.audit_log
  FOR EACH ROW EXECUTE FUNCTION core.reject_change();
CREATE TRIGGER audit_log_no_truncate BEFORE TRUNCATE ON core.audit_log
  FOR EACH STATEMENT EXECUTE FUNCTION core.reject_change();

GRANT USAGE ON SCHEMA core TO tcm_app;
GRANT SELECT, INSERT, UPDATE ON core.app_user, core.sys_param TO tcm_app;
GRANT SELECT, INSERT, DELETE ON core.user_role TO tcm_app;
GRANT SELECT, INSERT ON core.audit_log TO tcm_app;

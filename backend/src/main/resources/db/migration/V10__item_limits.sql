-- 每種藥可各自設定使用中、原位待用的罐數上限（2026-12-12 使用者要求；預設維持 1 罐）
ALTER TABLE catalog.item
  ADD COLUMN max_in_use  integer NOT NULL DEFAULT 1 CHECK (max_in_use BETWEEN 1 AND 20),
  ADD COLUMN max_standby integer NOT NULL DEFAULT 1 CHECK (max_standby BETWEEN 1 AND 20);
GRANT UPDATE (max_in_use, max_standby) ON catalog.item TO tcm_app;

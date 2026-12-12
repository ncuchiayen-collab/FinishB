-- 重送比對用的內容雜湊與原結果；到貨的供應商、到貨日逐次記錄（批次列只有第一次的值）。
ALTER TABLE inventory.operation
  ADD COLUMN request_hash text,
  ADD COLUMN supplier     text,
  ADD COLUMN arrival_date date,
  ADD COLUMN unopened     integer;
GRANT UPDATE (unopened) ON inventory.operation TO tcm_app;

-- catalog：標準藥品、製造商、廠牌品項（spec-020）
-- 不授與 DELETE（IR-8）；藥名、類型、炮製、代碼建立後不可改（IR-5），由欄位層級授權強制。

CREATE SEQUENCE catalog.item_code_seq;

CREATE FUNCTION catalog.next_item_code() RETURNS text LANGUAGE plpgsql AS $$
DECLARE n text := nextval('catalog.item_code_seq')::text;
BEGIN
  RETURN 'HB-' || lpad(n, greatest(4, length(n)), '0');   -- 超過 9999 不截斷
END $$;

CREATE TABLE catalog.item (
  id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id  bigint NOT NULL DEFAULT 1,
  code       text NOT NULL UNIQUE DEFAULT catalog.next_item_code(),
  std_name   text NOT NULL CHECK (length(btrim(std_name)) > 0),
  zhuyin_key text NOT NULL CHECK (length(btrim(zhuyin_key)) > 0),
  item_type  text NOT NULL CHECK (item_type IN ('HERB','EXTRACT_SINGLE','EXTRACT_FORMULA')),
  processing text NOT NULL DEFAULT '',              -- 空字串＝未標示
  category   text,
  note       text,
  active     boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(),
  created_by bigint REFERENCES core.app_user(id),
  UNIQUE (clinic_id, std_name, item_type, processing)
);

CREATE TABLE catalog.manufacturer (
  id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id  bigint NOT NULL DEFAULT 1,
  name       text NOT NULL CHECK (length(btrim(name)) > 0),
  active     boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(),
  created_by bigint REFERENCES core.app_user(id),
  UNIQUE (clinic_id, name)
);

CREATE TABLE catalog.product (
  id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id       bigint NOT NULL DEFAULT 1,
  item_id         bigint NOT NULL REFERENCES catalog.item(id),
  manufacturer_id bigint NOT NULL REFERENCES catalog.manufacturer(id),
  trade_name      text NOT NULL CHECK (length(btrim(trade_name)) > 0),
  pack_size       numeric(10,2) NOT NULL CHECK (pack_size > 0),
  pack_unit       text NOT NULL,
  barcode         text,
  mapping_status  text NOT NULL DEFAULT 'PENDING' CHECK (mapping_status IN ('PENDING','CONFIRMED')),
  substitutable   boolean NOT NULL DEFAULT false,
  confirmed_by    bigint REFERENCES core.app_user(id),
  confirmed_at    timestamptz,
  active          boolean NOT NULL DEFAULT true,
  created_at      timestamptz NOT NULL DEFAULT now(),
  created_by      bigint REFERENCES core.app_user(id),
  UNIQUE (clinic_id, manufacturer_id, trade_name, pack_size, pack_unit),
  CHECK (NOT substitutable OR mapping_status = 'CONFIRMED')
);
CREATE INDEX product_item_idx ON catalog.product (item_id);

GRANT USAGE ON SCHEMA catalog TO tcm_app;
GRANT USAGE ON SEQUENCE catalog.item_code_seq TO tcm_app;
GRANT SELECT, INSERT ON catalog.item, catalog.manufacturer, catalog.product TO tcm_app;
GRANT UPDATE (zhuyin_key, category, note, active) ON catalog.item TO tcm_app;
GRANT UPDATE (active) ON catalog.manufacturer TO tcm_app;
GRANT UPDATE (mapping_status, substitutable, confirmed_by, confirmed_at, active) ON catalog.product TO tcm_app;

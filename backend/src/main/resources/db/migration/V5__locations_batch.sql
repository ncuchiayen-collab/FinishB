-- inventory：固定儲位、批次，並補上帳本與餘額的外鍵

CREATE TABLE inventory.location (
  id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id  bigint NOT NULL DEFAULT 1,
  zone       text NOT NULL CHECK (zone IN ('A','S','B','C')),
  section    text NOT NULL CHECK (section IN ('SINGLE','FORMULA')),
  code       text NOT NULL UNIQUE,
  floor      text,
  cabinet    text,
  shelf      text,
  active     boolean NOT NULL DEFAULT true,
  created_at timestamptz NOT NULL DEFAULT now(),
  created_by bigint REFERENCES core.app_user(id)
);

INSERT INTO inventory.location(zone, section, code)
SELECT z, s, z || '-' || s
FROM unnest(ARRAY['A','S','B','C']) z CROSS JOIN unnest(ARRAY['SINGLE','FORMULA']) s;

CREATE TABLE inventory.batch (
  id                  bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  clinic_id           bigint NOT NULL DEFAULT 1,
  product_id          bigint NOT NULL REFERENCES catalog.product(id),
  lot_no              text NOT NULL CHECK (length(btrim(lot_no)) > 0),
  expiry_date         date NOT NULL,                 -- IR-3：無預設值，系統不代填
  supplier            text,
  first_received_date date,
  created_at          timestamptz NOT NULL DEFAULT now(),
  created_by          bigint REFERENCES core.app_user(id),
  UNIQUE (product_id, lot_no, expiry_date)
);

ALTER TABLE inventory.stock_movement
  ADD FOREIGN KEY (batch_id) REFERENCES inventory.batch(id),
  ADD FOREIGN KEY (from_location_id) REFERENCES inventory.location(id),
  ADD FOREIGN KEY (to_location_id) REFERENCES inventory.location(id);
ALTER TABLE inventory.stock_balance
  ADD FOREIGN KEY (batch_id) REFERENCES inventory.batch(id),
  ADD FOREIGN KEY (location_id) REFERENCES inventory.location(id);

GRANT SELECT ON inventory.location TO tcm_app;
GRANT SELECT, INSERT ON inventory.batch TO tcm_app;

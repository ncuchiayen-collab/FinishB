#!/bin/sh
# 還原演練：當場做一份備份，還原到暫存資料庫，逐表比對筆數，不動正式資料庫。
# 演練期間請勿操作系統。
set -eu
file="/backups/tcm-$(date +%Y%m%d-%H%M%S)-drill.dump"
pg_dump -Fc -f "$file"
echo "using $file"
createdb tcm_drill
trap 'dropdb tcm_drill' EXIT
pg_restore --exit-on-error -d tcm_drill "$file"

q="select schemaname||'.'||tablename from pg_tables where schemaname in ('core','inventory','catalog','replenish') order by 1"
tables=$(psql -d tcm -Atc "$q")
restored=$(psql -d tcm_drill -Atc "$q")
[ -n "$tables" ] || { echo "RESTORE FAILED: no tables" >&2; exit 1; }
[ "$tables" = "$restored" ] || { echo "RESTORE MISMATCH: table list differs" >&2; exit 1; }

fail=0
for t in $tables; do
  a=$(psql -d tcm -Atc "select count(*) from $t")
  b=$(psql -d tcm_drill -Atc "select count(*) from $t")
  echo "$t live=$a restored=$b"
  [ -n "$a" ] && [ "$a" = "$b" ] || fail=1
done
[ $fail -eq 0 ] && echo "RESTORE OK" || { echo "RESTORE MISMATCH"; exit 1; }

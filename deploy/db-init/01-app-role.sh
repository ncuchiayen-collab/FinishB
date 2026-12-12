#!/bin/sh
# 建立執行期帳號（只有 Flyway 授與的權限，不能修改帳本）
set -e
psql -v ON_ERROR_STOP=1 -v pw="$DB_APP_PASSWORD" -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
CREATE ROLE tcm_app LOGIN PASSWORD :'pw';
SQL

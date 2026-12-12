#!/bin/sh
# 啟動時備份一次，之後每日一次；保留 30 天（spec-010 §6）
while true; do
  file="/backups/tcm-$(date +%Y%m%d-%H%M%S).dump"
  if pg_dump -Fc -f "$file.tmp" && mv "$file.tmp" "$file"; then
    echo "backup ok: $file"
    find /backups -name 'tcm-*.dump' -mtime +30 -delete
    sleep 86400
  else
    rm -f "$file.tmp"
    echo "backup FAILED" >&2
    sleep 600
  fi
done

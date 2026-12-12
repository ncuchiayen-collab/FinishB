# 中醫診所智慧藥品儲藏管理系統

進度見 `backlog.md`。根目錄 `index.html` 是介面原型，不是正式系統。

## 啟動（開發機）

1. 將 `.env.example` 複製為 `.env`，填入隨機密碼。
2. 在 `backend/` 執行 `mvn clean package`（含測試，需 Docker 執行中）。
3. 在專案根目錄執行 `docker compose up -d --build`。
4. 健康檢查：`http://localhost:18180/actuator/health`

管理員帳號為 `admin`，密碼是 `.env` 的 `ADMIN_INITIAL_PASSWORD`。

## 備份與還原演練

備份服務啟動時備份一次，之後每日一次，存於 `backups/`，保留 30 天。
演練：`docker compose exec backup sh /scripts/restore-drill.sh`

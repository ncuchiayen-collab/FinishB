# 中醫診所智慧藥品儲藏管理系統

進度見 `backlog.md`。根目錄 `index.html` 是介面原型，不是正式系統。

## 啟動（開發機）

1. 將 `.env.example` 複製為 `.env`，填入隨機密碼。
2. 在 `backend/` 執行 `mvn clean package`（含測試，需 Docker 執行中）。
3. 在 `frontend/` 執行 `npm install`、`npm run build`。
4. 在專案根目錄執行 `docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d --build`。
5. 開啟 `http://localhost:8180`。健康檢查：`http://localhost:18180/actuator/health`

`docker-compose.dev.yml` 開啟開發用免登入（可切換虛構示範帳號）。**診所部署不可帶這個檔案**，且部署前須先做登入畫面。開發資料庫若要沿用到正式環境，須先停用 `demo-` 開頭的帳號。

管理員帳號為 `admin`，密碼是 `.env` 的 `ADMIN_INITIAL_PASSWORD`。

## 練習版

示範藥品與虛構藥廠，資料和正式版分開，可以隨便試。先完成上面第 1～3 步（需要 Python 3）。

啟動：

    docker compose -p tcm-practice -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.practice.yml up -d --build

放入示範資料（只需第一次）：

    python deploy/scripts/seed-demo.py

開啟 `http://localhost:8181`。整套刪掉重來（`-p tcm-practice` 一定要帶，否則刪到正式版）：

    docker compose -p tcm-practice -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.practice.yml down -v

## 備份與還原演練

備份服務啟動時備份一次，之後每日一次，存於 `backups/`，保留 30 天。
演練：`docker compose exec backup sh /scripts/restore-drill.sh`

# 中醫診所智慧藥品儲藏管理系統（練習版）

用虛構的藥廠與示範藥品，練習開新罐、補位、到貨入庫、盤點、效期管理與低量提醒。**請勿放入真實診所或病人資料。**

進度見 `backlog.md`。根目錄 `index.html` 是介面原型，不是系統本體。

## 啟動練習版

需要：Docker Desktop、JDK 與 Maven、Node.js、Python 3。

1. 將 `.env.example` 複製為 `.env`，填入隨機密碼。
2. 在 `backend/` 執行 `mvn clean package`（含測試，需 Docker 執行中）。
3. 在 `frontend/` 執行 `npm install`、`npm run build`。
4. 在專案根目錄啟動：

        docker compose -p tcm-practice -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.practice.yml up -d --build

5. 放入示範資料（只需第一次）：

        python deploy/scripts/seed-demo.py

6. 開啟 `http://localhost:8181`。右上角可切換虛構示範帳號（免密碼）。

停止後要再開，重跑第 4 步即可，資料會保留。

整套刪掉重來（`-p tcm-practice` 一定要帶，否則刪到正式版），再跑第 4、5 步：

    docker compose -p tcm-practice -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.practice.yml down -v

練習版只開放本機連線，且不做每日備份。

## 正式版（開發中，尚未可供診所使用）

和練習版是同一套程式，資料分開。目前沒有登入畫面，**不可放真實診所資料**。

在完成上面第 1～3 步後：

    docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d --build

開啟 `http://localhost:8180`。健康檢查：`http://localhost:18180/actuator/health`

`docker-compose.dev.yml` 開啟開發用免登入。**診所部署不可帶這個檔案**，且部署前須先做登入畫面。開發資料庫若要沿用到正式環境，須先停用 `demo-` 開頭的帳號。

管理員帳號為 `admin`，密碼是 `.env` 的 `ADMIN_INITIAL_PASSWORD`。

### 備份與還原演練

備份服務啟動時備份一次，之後每日一次，存於 `backups/`，保留 30 天。
演練：`docker compose exec backup sh /scripts/restore-drill.sh`

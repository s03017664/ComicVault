# ComicVault `v1.0.0`

跨平台（Android 手機 + Windows 電腦）網頁圖片批次下載與 PDF 合併工具。

## 功能特色

- **登入與 Session 管理**：支援內建瀏覽器（Android WebView / Windows Playwright Persistent Profile）登入 `pixiv.net`、`DMM` 及自訂網站，自動同步 Cookie 並依來源網域注入防盜鏈 `Referer` 與 `User-Agent`；另支援手動匯入 Cookie。
- **核心解析與批次排隊**：多連結批次佇列、Pixiv 多頁作品原圖解析、通用動態與懶載入圖片提取（`data-original`、`data-src`、`srcset`）、自動翻頁偵測（可設最大翻頁數與間隔秒數）。
- **下載前預覽與篩選**：縮圖網格勾選、自動過濾過小圖片（排除廣告與圖示）、批次免預覽直接下載開關。
- **雙輸出模式**：
  1. 儲存至指定資料夾（自動建立子資料夾並以 `001.jpg` 依序編號）。
  2. 一鍵合併為單一 `.pdf`（支援合併後自動刪除暫存圖片）。
- **響應式深色模式與備份**：支援手機、摺疊機（如 Galaxy Z Fold 7 摺疊／展開雙欄）、平板與電腦寬螢幕；支援歷史紀錄查重與本機 `.json` 備份匯出／匯入。

## 快速開始

### Windows 電腦版
1. 進入 `desktop/` 目錄。
2. 雙擊執行 `start_comicvault.bat`（首次執行會自動建立 Python 虛擬環境、安裝依賴並下載 Playwright Chromium）。
3. 自動開啟瀏覽器進入 `http://127.0.0.1:8765`（可透過瀏覽器「安裝應用程式」安裝為獨立桌面 PWA 視窗）。

### Android 手機版
- 直接從 [GitHub Releases](https://github.com/s03017664/ComicVault/releases) 下載已簽名之 `ComicVault-v1.0.0.apk` 安裝。

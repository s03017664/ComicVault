# ComicVault `v1.1.0`

跨平台（Android 手機 + Windows 電腦）網頁圖片批次下載、書架管理與 PDF 工具箱。

## v1.1.0 新功能與特色

- **PDF 工具箱（自由排序合併 + 自動章節書籤）**：支援多檔選取、拖曳／上移下移自由排序合併為單一 PDF，自動依來源檔名建立章節書籤目錄（Outline / Bookmarks），並提供「合併後刪除原獨立 PDF」開關（預設關閉）。
- **高成功率抓取引擎**：自動分段捲動觸發所有懶載入圖片、Pixiv 專用極速原圖 API（`/ajax/illust/{id}/pages`）、指數退避自動重試（針對 `429` 與逾時）與單張失敗圖片一鍵補抓。
- **併發加速與畫質控制**：可調式併發下載（預設 `3`，可調 `1–6`）；PDF 合併支援「原圖無損模式」與「閱讀最佳化模式（統一寬度 85% JPEG）」。
- **Android 原生體驗升級**：系統分享整合（Chrome / Pixiv 分享 → ComicVault 直接入列）、前景服務（Foreground Service）背景下載與通知欄進度／取消按鈕、已下載書架（第一頁封面縮圖、頁數、檔案大小、一鍵閱讀與多選送入 PDF 工具箱）。
- **登入與 Session 管理**：Android 內建 WebView / Windows Playwright Persistent Profile 持久化登入（`pixiv.net`、`DMM` 及自訂網站），自動注入防盜鏈 `Referer`、`User-Agent` 與 `Cookie`，另支援手動匯入 Cookie 與本機 `.json` 備份。

## 快速開始

### Windows 電腦版
1. 進入 `desktop/` 目錄。
2. 雙擊執行 `start_comicvault.bat`（自動安裝或更新依賴，含 `pypdf` 與 Playwright Chromium）。
3. 自動開啟瀏覽器進入 `http://127.0.0.1:8765`（可安裝為獨立桌面 PWA 視窗）。

### Android 手機版
- 直接從 [GitHub Releases](https://github.com/s03017664/ComicVault/releases) 下載已簽名之 `ComicVault-v1.1.0.apk` 直接覆蓋安裝。

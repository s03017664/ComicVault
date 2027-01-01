# ComicVault `v1.2.2`

跨平台（Android 手機 + Windows 電腦）網頁圖片批次下載、書架管理與 PDF 工具箱。

## v1.2.0 新功能與特色

- **PDF 工具箱封面縮圖與放大預覽**：清單中自動顯示每個 PDF 第一頁直式圓角封面縮圖（電腦端使用 `PyMuPDF / fitz` 渲染快取、Android 端使用 `PdfRenderer` 非同步渲染快取），點擊縮圖可彈出大圖預覽視窗，拖曳或上移／下移排序一目了然。
- **主頁多連結直接合併為單一 PDF**：輸出選擇 PDF 時可切換「每條連結各自輸出獨立 PDF」或「批次連結全部合併為單一 PDF（自訂合訂本檔名 + 自動依作品標題建立章節書籤）」，佇列支援勾選納入、調整章節順序、失敗重試後補合併，以及合併後自動清理暫存檔開關。
- **高成功率抓取、併發加速與原生體驗**：分段捲動觸發懶載入、Pixiv 極速原圖 API、指數退避重試與單張補抓、併發 `1–6` 線程、原圖無損／閱讀最佳化（85% JPEG）模式、Android Share Intent 與前景背景下載服務、書架封面檢視。

## 快速開始

### Windows 電腦版
1. 進入 `desktop/` 目錄。
2. 雙擊執行 `start_comicvault.bat`（每次啟動自動檢查並補裝 `requirements.txt` 依賴，含 `pymupdf`、`pypdf` 與 Playwright）。
3. 自動開啟瀏覽器進入 `http://127.0.0.1:8765`。

### Android 手機版
- 直接從 [GitHub Releases](https://github.com/s03017664/ComicVault/releases) 下載已簽名之 `ComicVault-v1.2.0.apk` 直接覆蓋安裝。

# 哈寶寶閱讀器（HabaoReader）

為電子墨水閱讀器打造的 Android 閱讀軟體，支援書籍與漫畫分櫃、
直排閱讀與跨裝置進度同步。

## 功能

- 格式：EPUB、PDF、TXT、MOBI/AZW3（無加密）、FB2、DOCX、HTML、
  Markdown、漫畫 CBZ/CBR（含 RAR5）
- PDF 重排（保留圖片）、直排、簡體轉繁體
- 目錄、書籤、畫線；書籍／漫畫分櫃，漫畫同資料夾歸同一系列
- 雙色前光（冷暖光）調整
- 跨裝置書籍與閱讀進度雲端同步（漫畫可選擇不同步）
- 安全啟動與錯誤記錄，資料損壞自動隔離重建

## 下載

APK 請至 Releases 下載，可覆蓋安裝保留資料。

## 自行編譯

不使用 Gradle，以 aapt2＋javac＋d8＋zipalign＋apksigner 手工編譯，
需要 JDK 17 與 Android SDK platform-34／build-tools 34：

    ./build.sh

第三方函式庫（PDFBox、BouncyCastle、junrar、commons-compress、xz、
slf4j）置於 libs/；簡轉繁資料來自 OpenCC。

## 版本紀錄

見 assets/changelog.txt。

## 授權

哈寶寶閱讀器（HabaoReader）僅供個人非商業使用。

你可以免費下載、安裝與使用本軟體，也可以查看、修改與分享原始碼供個人學習研究；引用或修改本程式碼時，須附上來源與作者名稱（hobobkang／哈寶寶閱讀器），並保留本授權聲明。

未經作者書面同意，禁止：
- 將本軟體或其修改版本用於任何商業用途，包括販售、付費下載、廣告營利、內建於商品販售
- 重新打包後上架應用商店或以其他名稱發布

本軟體按「現況」提供，不附任何擔保；使用造成的損失作者不負責任。
第三方函式庫依其各自授權條款。

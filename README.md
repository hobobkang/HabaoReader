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

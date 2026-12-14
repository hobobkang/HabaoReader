package com.kang.watermelonreader;

public class SyncStatusTextTest {
    static int checks = 0;
    static void check(boolean ok, String msg) {
        checks++;
        if (!ok) throw new AssertionError(msg);
    }
    public static void main(String[] args) {
        String full = "已同步 12/13 13:58（雲端資料夾列舉到 3 個項目、進度檔 2 份、"
                + "雲端 15 本／雲端檔案 16 個、本機 15 本、應下載 0 本、實際下載 0 本、"
                + "應上傳 0 本、實際上傳 0 本、進度更新 3 本）；未上傳原因：已在雲端 15 本；"
                + "同步資料夾：Haboo-1（指紋 1ad2ecda）；SAF authority："
                + "com.google.android.apps.docs.storage；tree URI 類型：tree；"
                + "根 docId：acc=1;...izHw==（長74）；根 doc=：encode...izHw==（長64）；"
                + "本裝置進度檔：watermelon-progress-9dfd2dc8.json；"
                + "進度合併決策：《好人主管》雲端 71% vs 本機 43% → 套用雲端；"
                + "進度檔：watermelon-progress-9dfd2dc8.json（指紋 98d52f84、9214 bytes）";
        String s = SyncStatusText.summary(full, "Haboo-1", null);
        check(s.contains("同步完成・12/13 13:58"), "time: " + s);
        check(s.contains("同步資料夾：Haboo-1"), "folder");
        check(s.contains("雲端 15 本／本機 15 本"), "counts");
        check(s.contains("上傳 0、下載 0、進度更新 3 本"), "transfers");
        check(!s.contains("SAF") && !s.contains("docId") && !s.contains("合併決策"),
                "no diagnostics in summary");
        check(s.split("\n").length <= 3, "summary stays short");

        String fb = SyncStatusText.feedbackSummary(
                "同步完成 ✓ 13:58:14（" + full + "）");
        check(fb.startsWith("同步完成 ✓ 13:58:14"), "feedback time: " + fb);
        check(!fb.contains("SAF") && fb.split("\n").length <= 3,
                "feedback compact");

        String fail = SyncStatusText.summary(
                "同步失敗：無法寫入同步檔案（雲端 15 本／雲端檔案 16 個、本機 15 本、"
                + "應下載 0 本、實際下載 0 本）", "Haboo-1", "12/13 14:00");
        check(fail.contains("同步失敗") && fail.contains("原因：無法寫入同步檔案"),
                "failure reason: " + fail);
        check(fail.contains("雲端 15 本／本機 15 本"), "failure counts");

        String inc = SyncStatusText.summary(
                "同步未完全成功 12/13 13:41（雲端 0 本／雲端檔案 0 個、本機 15 本、"
                + "應下載 0 本、實際下載 0 本、應上傳 15 本、實際上傳 13 本、進度更新 0 本）；"
                + "略過：《怪畫謎案》（上傳後雲端清單未確認）", "Haboo-1", null);
        check(inc.contains("同步未完全成功") && inc.contains("上傳 13"),
                "incomplete: " + inc);

        check(SyncStatusText.feedbackSummary("同步中…（寫回雲端…）")
                .equals("同步中…（寫回雲端…）"), "stage passthrough");
        check(SyncStatusText.summary("尚未同步", "Haboo-1", null)
                .contains("尚未同步"), "not synced");
        System.out.println("SyncStatusTextTest OK (" + checks + " checks)");
    }
}

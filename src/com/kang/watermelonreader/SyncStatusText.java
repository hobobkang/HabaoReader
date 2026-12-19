package com.kang.watermelonreader;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compact sync-status summaries for the settings page and its sticky
 * header (v1.14, unreleased).
 *
 * The full diagnostic status produced by SyncManager is intentionally
 * verbose (SAF authority, docIds, progress-file list, merge decisions).
 * Showing it verbatim in the sticky settings header made the header
 * grow until the ScrollView below it had almost no viewport left, so
 * the settings page appeared impossible to scroll. The UI therefore
 * shows only this summary by default and keeps the full text behind a
 * collapsed "詳細診斷" toggle inside the scrollable sync section.
 */
final class SyncStatusText {
    private SyncStatusText() {}

    /** Shown after a finished sync (v2.2 vc70, wording revised
     *  vc71 after Kang's 2026-12-19 device test): the Drive/SAF
     *  folder listing can stay stale and show only this device's
     *  own progress file. Opening the folder in the Drive app
     *  refreshes the listing; re-selecting the folder in
     *  HabaoReader and syncing again then picks up the other
     *  devices' progress. Plain two-step wording for general
     *  users. */
    static final String CLOUD_DELAY_HINT =
            "進度沒跟上時：1. 開 Google Drive，點進同步資料夾重新整理 "
            + "2. 回哈寶寶重新選擇該資料夾，再同步一次";

    private static final Pattern TIME =
            Pattern.compile("(?:已同步|同步未完全成功)\\s+([0-9]{2}/[0-9]{2}\\s+[0-9]{2}:[0-9]{2})");
    private static final Pattern FEEDBACK_TIME =
            Pattern.compile("同步完成\\s*✓\\s*([0-9]{2}:[0-9]{2}:[0-9]{2})");
    private static final Pattern FOLDER =
            Pattern.compile("同步資料夾：([^（；]+)");
    private static final Pattern CLOUD =
            Pattern.compile("雲端\\s+([0-9]+)\\s+本");
    private static final Pattern LOCAL =
            Pattern.compile("本機\\s+([0-9]+)\\s+本");
    private static final Pattern UPLOADED =
            Pattern.compile("實際上傳\\s+([0-9]+)\\s+本");
    private static final Pattern DOWNLOADED =
            Pattern.compile("實際下載\\s+([0-9]+)\\s+本");
    private static final Pattern PROGRESS =
            Pattern.compile("進度更新\\s+([0-9]+)\\s+本");
    private static final Pattern SKIPPED =
            Pattern.compile("；略過：([^；]+)");
    private static final Pattern CONFLICT =
            Pattern.compile("；進度衝突未套用：([^；]+)");

    private static String find(Pattern p, String text) {
        if (text == null) return null;
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String counts(String status) {
        String cloud = find(CLOUD, status);
        String local = find(LOCAL, status);
        String up = find(UPLOADED, status);
        String down = find(DOWNLOADED, status);
        String progress = find(PROGRESS, status);
        StringBuilder sb = new StringBuilder();
        if (cloud != null || local != null) {
            sb.append("雲端 ").append(cloud == null ? "?" : cloud)
              .append(" 本／本機 ").append(local == null ? "?" : local)
              .append(" 本");
        }
        if (up != null || down != null || progress != null) {
            if (sb.length() > 0) sb.append("；");
            sb.append("上傳 ").append(up == null ? "0" : up)
              .append("、下載 ").append(down == null ? "0" : down)
              .append("、進度更新 ").append(progress == null ? "0" : progress)
              .append(" 本");
        }
        return sb.toString();
    }

    private static String failureReason(String status) {
        return reasonAfter(status, "同步失敗");
    }

    private static String reasonAfter(String status, String prefix) {
        if (status == null) return "";
        String s = status.trim();
        int start = s.indexOf(prefix);
        if (start < 0) return "";
        s = s.substring(start + prefix.length());
        if (s.startsWith("：") || s.startsWith(":")) s = s.substring(1);
        int cut = s.indexOf("（雲端 ");
        if (cut >= 0) s = s.substring(0, cut);
        cut = s.indexOf("；SAF authority");
        if (cut >= 0) s = s.substring(0, cut);
        return s.trim();
    }

    /**
     * Settings sync-section summary: completion time, folder,
     * cloud/local counts, upload/download/progress counts and the
     * failure reason when there is one. Never includes SAF/docId
     * diagnostics; those stay in the collapsed detail view.
     */
    static String summary(String status, String folder, String lastSyncText) {
        if (status == null || status.trim().isEmpty()
                || "尚未同步".equals(status.trim())) {
            StringBuilder sb = new StringBuilder("尚未同步");
            if (folder != null && !folder.isEmpty())
                sb.append("\n同步資料夾：").append(folder);
            return sb.toString();
        }
        String time = find(TIME, status);
        if (time == null) time = lastSyncText;
        String shownFolder = folder;
        if (shownFolder == null || shownFolder.isEmpty())
            shownFolder = find(FOLDER, status);

        StringBuilder sb = new StringBuilder();
        if (status.contains("同步已取消")) {
            sb.append("同步已取消");
            if (time != null && !time.isEmpty()) sb.append("・").append(time);
            String reason = reasonAfter(status, "同步已取消");
            if (!reason.isEmpty()) sb.append("\n原因：").append(reason);
        } else if (status.contains("同步失敗")) {
            sb.append("同步失敗");
            if (time != null && !time.isEmpty()) sb.append("・").append(time);
            String reason = failureReason(status);
            if (!reason.isEmpty()) sb.append("\n原因：").append(reason);
        } else if (status.contains("同步未完全成功")) {
            sb.append("同步未完全成功");
            if (time != null && !time.isEmpty()) sb.append("・").append(time);
            String skipped = find(SKIPPED, status);
            if (skipped != null && !skipped.isEmpty())
                sb.append("\n未完成：").append(skipped);
        } else {
            sb.append("同步完成");
            if (time != null && !time.isEmpty()) sb.append("・").append(time);
        }
        if (shownFolder != null && !shownFolder.isEmpty())
            sb.append("\n同步資料夾：").append(shownFolder);
        String counts = counts(status);
        if (!counts.isEmpty()) sb.append("\n").append(counts);
        String conflict = find(CONFLICT, status);
        if (conflict != null && !conflict.isEmpty())
            sb.append("\n進度衝突未套用：").append(conflict);
        if (!status.contains("同步已取消")
                && !status.contains("同步失敗")
                && !status.contains("同步未完全成功"))
            sb.append("\n").append(CLOUD_DELAY_HINT);
        return sb.toString();
    }

    /**
     * Sticky-header feedback: stage text passes through unchanged;
     * a finished sync collapses to the same compact summary so the
     * header can never crowd out the scrollable settings body.
     */
    static String feedbackSummary(String text) {
        if (text == null) return "";
        if (text.startsWith("同步中") || text.startsWith("同步仍在進行")
                || text.startsWith("下載中")
                || text.startsWith("正在取消同步")
                || text.startsWith("下載失敗")
                || text.startsWith("已下載"))
            return text;
        String time = find(FEEDBACK_TIME, text);
        String summary = summary(text, null, time);
        if (text.startsWith("同步完成") && time != null)
            return "同步完成 ✓ " + time + summary.substring("同步完成".length());
        return summary;
    }
}

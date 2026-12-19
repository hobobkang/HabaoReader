package com.kang.watermelonreader;

/** Pure decision logic for the "open sync folder" button
 *  (v2.3): which cloud app may receive the folder URI.
 *  The URI is only ever sent to that cloud's own app
 *  (package-pinned intent), never to an arbitrary handler. */
final class SyncFolderOpen {
    private SyncFolderOpen() {}

    static String packageForCloud(String cloud) {
        if (SyncManager.CLOUD_DRIVE.equals(cloud))
            return "com.google.android.apps.docs";
        if (SyncManager.CLOUD_DROPBOX.equals(cloud))
            return "com.dropbox.android";
        if (SyncManager.CLOUD_ONEDRIVE.equals(cloud))
            return "com.microsoft.skydrive";
        return null;
    }

    static String buttonLabel(String cloud) {
        if (SyncManager.CLOUD_DRIVE.equals(cloud) || cloud == null)
            return "開啟 Drive 同步資料夾";
        return "開啟雲端同步資料夾";
    }
}

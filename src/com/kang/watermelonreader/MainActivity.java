package com.kang.watermelonreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewConfiguration;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;

public class MainActivity extends Activity {
    private static final int REQ_OPEN_BOOK = 1001;
    private static final int REQ_SYNC_FOLDER = 1002;
    private static final int REQ_ORIGINAL_DIR = 1003;
    private static final int REQ_LOCAL_SYNC_DIR = 1004;
    private static final int REQ_IMPORT_FONT = 1005;
    private static final int REQ_ADD_ORIGINAL_FILES = 1006;
    private static final int REQ_EXPORT_NOTES = 1007;

    private SharedPreferences settings;
    private BookStore store;
    private SyncManager sync;
    private FrontLightController frontLight;

    // Settings
    private float fontSp;
    // Front light dual channel (Pubook built-in style): cold and
    // warm are independent 0-100 levels, each with its own on/off
    // (off writes 0, value kept); sync-adjust moves both by the
    // same delta. Legacy brightness/warmth are kept in prefs for
    // downgrade compatibility and derived from the channels.
    private int coldLevel;       // 0-100
    private int warmLevel;       // 0-100
    private boolean coldOn = true;
    private boolean warmOn = true;
    private boolean frontLightTouched = false; // this session only
    private boolean lightSyncAdjust = true;
    // Font selection: FontChoice id (builtin family or imported
    // file in app-internal fonts/; imported fonts do not sync).
    private String fontChoiceId = FontChoice.DEFAULT_ID;
    private android.graphics.Typeface cachedTypeface;
    private String cachedTypefaceId;
    private boolean vertical;
    private int orientationMode; // 0 auto, 1 portrait, 2 landscape
    // Tap-to-turn-page zones: 0 auto (follow layout), 1 right=next,
    // 2 left=next, 3 bottom=next, 4 top=next.
    private int tapMode;
    private float pdfZoom = 1f; // paged-image zoom 1..5 (PDF original + comics)
    private float pagePanX = 0f, pagePanY = 0f; // pan offset from centred
    private float pageContentW = 0f, pageContentH = 0f; // last rendered page size
    private long lastZoomRenderAt = 0;
    private final android.os.Handler zoomHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable pendingZoomRender;
    private int comicFit; // 0 = fit width, 1 = fit height (v1.7 comics)
    // Comic spread splitting (v1.18): a clearly two-page-wide image
    // is shown as two logical half-pages. Default on, right half
    // first (Japanese manga order); both configurable in settings
    // section 3 (漫畫功能). Book.pdfPage/pdfTotal count logical
    // pages while on, physical pages while off (ComicSpread maps
    // stored progress between the two bases).
    private boolean comicSplitSpread = true;
    private boolean comicSplitRightFirst = true;
    // v1.9 typography: letter spacing (em), line spacing multiplier,
    // independent content margins (dp), simplified->traditional toggle.
    private float letterSpacingEm;
    private float lineSpacing;
    private int marginTopDp, marginBottomDp, marginLeftDp, marginRightDp;
    private boolean s2tEnabled;
    // Library display mode (v1.10): false = plain text list,
    // true = cover grid. Persisted.
    private boolean libraryCoverMode;
    // Bookshelf tab: 0 = 全部, 1 = 書籍櫃, 2 = 漫畫櫃. Persisted.
    private int libraryShelf;
    // Bookshelf sort (LibrarySort): 最近閱讀/書名/加入時間/進度,
    // one choice shared by all shelves. Persisted.
    private int librarySort;
    // Shelf mark filter (v2.2): 0 = 全部, 1 = 收藏,
    // 2 = 已讀完, 3 = 未讀完. Persisted, applies inside the
    // current shelf tab (a series shows its matching books).
    private int libraryMarkFilter;
    // Series second level (any shelf): key of the series
    // being browsed ("book:<folder>" / "comic:<key>"), null
    // = first level. Session only, never persisted.
    private String librarySeriesKey;
    // Book series on the 書籍/全部 shelves (Kang): books from
    // the same folder merge into one series cell. Default on;
    // the comic shelf always groups and ignores this.
    private boolean bookSeriesEnabled = true;
    // Auto page turn / sleep timer (v2.2), persisted choices;
    // 0 = off. Auto-turn runs only while reading; the sleep
    // countdown starts when a book is opened (or when the
    // choice changes while reading) and closes the app.
    private int autoPageSeconds;
    private int sleepMinutes;
    // Dictionary mode (v2.2): 0 = 線上查, 1 = 離線查.
    private int dictMode;
    // Eye-care mode (v2.4 vc77, Kang): warm paper colours +
    // optional night dark page for tablet/phone text
    // reading. Persisted per device; never applied on a
    // known e-ink make (brand/model only) or on comic /
    // PDF-original image pages. Defaults: off, strength
    // 50, night never, auto hours 22:00-07:00 when chosen.
    private boolean eyeCareEnabled;
    private int eyeStrength = EyeCare.DEFAULT_STRENGTH;
    private int eyeNightMode = EyeCare.NIGHT_OFF;
    private int eyeNightStart = EyeCare.DEFAULT_NIGHT_START;
    private int eyeNightEnd = EyeCare.DEFAULT_NIGHT_END;
    private volatile boolean dictDownloading = false;
    private volatile String dictDownloadStage = "";
    private boolean autoTurning = false;
    private long sleepRemainingMs = 0;
    private long sleepDeadlineAt = 0;
    private final android.os.Handler readerTimerHandler =
            new android.os.Handler(
                    android.os.Looper.getMainLooper());
    private final Runnable autoTurnTask = new Runnable() {
        @Override public void run() {
            if (!inReader || autoPageSeconds <= 0
                    || currentBook == null) return;
            boolean blocked = loading || ttsSpeaking
                    || seekDragging
                    || (settingsPanel != null
                            && settingsPanel.getVisibility()
                                    == View.VISIBLE)
                    || (quickOverlay != null
                            && quickOverlay.getVisibility()
                                    == View.VISIBLE);
            if (blocked) {
                readerTimerHandler.postDelayed(this, 2000L);
                return;
            }
            if (!coverPageShowing
                    && progressCurrentPage()
                            >= progressTotalPages() - 1) {
                toast("已到最後一頁，自動翻頁停止");
                return;
            }
            autoTurning = true;
            try {
                nextPage();
            } finally {
                autoTurning = false;
            }
            scheduleAutoTurn();
        }
    };
    private final Runnable sleepTask = () -> {
        sleepDeadlineAt = 0;
        sleepRemainingMs = 0;
        toast("睡眠定時到，關閉軟體");
        exitApp();
    };
    // Auto night boundary flip while reading: re-apply eye
    // colours exactly at the start/end hour, no polling.
    private final Runnable eyeCareTask = () -> {
        applyEyeCare();
        scheduleEyeCareCheck();
    };
    // Library search query (session only; empty = show all).
    private String libraryQuery = "";
    // Update check (GitHub latest release, at most once a
    // day on open; cached result drives the home banner).
    // Never forced: banner only, tap opens the download.
    private String latestKnownVersion = "";
    private String latestKnownUrl = "";
    private String latestKnownNotes = "";
    private boolean updateCheckRunning = false;
    private String lastBookSearchQuery = "";
    // TTS (system voice): lazy engine, one chunk at a time so
    // the page can follow and progress can be saved.
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsSpeaking = false;
    private List<ReaderExtras.Chunk> ttsChunks;
    private int ttsChunkIndex = 0;
    private BookStore.Book ttsBook;
    private int ttsRateIndex = 0;
    // Utterance identity guard: restarting a chunk for a
    // speed change flushes the old utterance, whose late
    // onDone/onError must not advance the chunk index.
    private int ttsUtteranceSeq = 0;
    private String ttsCurrentUtteranceId;
    private Button quickTtsBtn;
    private Button[] quickTtsRateBtns;
    private String pendingNotesText;
    private String pendingNotesName;
    // Library multi-select (Kang): long-press a book/series to
    // enter, tap to toggle (a series toggles as a whole), then
    // batch-delete (tombstones) or batch-move shelf from the
    // fixed bottom bar. Keys are hash/legacy identity pairs so
    // a hash computed mid-selection does not lose the tick.
    private boolean librarySelectMode;
    private final Set<String> selectedBookKeys = new HashSet<>();
    private List<BookStore.Book> libraryVisibleBooks =
            new ArrayList<>();
    private int librarySelectedCount;
    private ScrollView libraryScroll;
    private int pendingLibraryScrollY = -1;
    private final java.util.concurrent.ExecutorService coverExecutor =
            java.util.concurrent.Executors.newFixedThreadPool(3);
    // Safe startup (v1.26): previous launch died before reaching
    // a stable point, so this launch skips auto scan/sync/cover
    // loading until the user chooses how to proceed (CrashLog).
    private boolean safeMode = false;
    private boolean startupStableMarked = false;
    private long lastScanBatchRefreshAt = 0;
    private Bitmap coverPlaceholder;
    private volatile int coverGeneration;
    // Current cover-grid batching state (ShelfGridBatch);
    // replaced on every shelf rebuild, null outside the
    // cover shelf so stale posted slices do nothing.
    private CoverGridState coverGridState;
    // Floating quick button position as fractions of its travel range
    // (-1 = never moved, use default corner); survives rotation.
    private float floatBtnXFrac = -1f, floatBtnYFrac = -1f;
    // Auto-sync every 10 minutes while the app is open (persisted).
    private boolean autoSync;
    private boolean pendingAutoSync = false; // enable once a cloud folder is picked
    private final android.os.Handler autoSyncHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable autoSyncTask = new Runnable() {
        @Override public void run() {
            if (!autoSync) return;
            // Silent, no popup; refresh the library so newly
            // downloaded books appear without restarting the app.
            if (sync.getFolderUri() != null)
                runSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
            autoSyncHandler.postDelayed(this, 10 * 60 * 1000L);
        }
    };
    private final List<Button> autoSyncButtons = new ArrayList<>();
    private final List<Button> comicNoSyncButtons = new ArrayList<>();
    private final List<Button> streamingButtons = new ArrayList<>();
    // Cloud-choice buttons (library + settings sync section share the
    // builder); parallel list holds each button's cloud name so the
    // currently configured cloud can be marked ● (v1.5).
    private final List<Button> cloudButtons = new ArrayList<>();
    private final List<String> cloudButtonNames = new ArrayList<>();

    // Manual-sync progress feedback (v1.4): every manual entry point
    // (settings sync section, sticky header, library bottom bar) shares
    // one state, so the progress bar / result text survive UI rebuilds
    // (e.g. the library list refreshing after a sync).
    private final List<Button> manualSyncButtons = new ArrayList<>();
    private final List<Button> cancelSyncButtons = new ArrayList<>();
    private final List<ProgressBar> syncProgressBars = new ArrayList<>();
    private final List<TextView> syncFeedbackViews = new ArrayList<>();
    private boolean manualSyncRunning = false;
    private SyncManager.Result lastSyncResult = null;
    private long manualSyncStartedAt = 0;
    private long manualSyncLastStageAt = 0;
    private int manualSyncGeneration = 0;
    private String syncFeedbackText = null; // null: nothing to show yet
    private int syncFeedbackPercent = 0;
    private final android.os.Handler syncWatchdogHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    // One visible sync operation at a time (opening / auto /
    // manual / single-book download share feedback + 取消同步).
    // A full-sync request arriving mid-operation queues ONE
    // follow-up sync plus its after-callbacks instead of being
    // dropped; if the current operation is cancelled/times out
    // the queued sync does not start (that would defeat the
    // cancel), but its after-callbacks still run.
    private interface SyncStarter {
        SyncManager.Result run(SyncManager.SyncHandle handle,
                               SyncManager.ProgressListener progress);
    }
    private interface SyncTerminal {
        void onDone(SyncManager.Result result);
    }
    private SyncManager.SyncHandle currentSyncHandle = null;
    private String currentSyncKind = "同步";
    private SyncTerminal currentSyncTerminal = null;
    private boolean pendingSyncQueued = false;
    private final List<Runnable> pendingSyncAfters = new ArrayList<>();
    private static final long FEEDBACK_CLEAR_MS = 8000L;

    // Reader state
    private BookStore.Book currentBook;
    // 串流模式 session: the cloud book currently open from the
    // cache dir, if any. currentBook is then a reading copy
    // whose uri points at streamingCacheFile; the stored
    // record keeps no uri (BookStore strips cache uris), and
    // the cache copy + extraction caches are deleted when the
    // book is closed, another book opens, or the app exits.
    private BookStore.Book streamingSessionBook;
    private File streamingCacheFile;
    // Reading-stats timing: tick every 30s while reading;
    // credit stops IDLE_CAP after the last page turn/tap so a
    // book left open does not inflate the totals.
    private long statsLastTickAt = 0;
    private long statsLastActivityAt = 0;
    private double statsPendingSeconds = 0;
    private final android.os.Handler statsHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable statsTick = new Runnable() {
        @Override public void run() {
            flushStats();
            if (inReader)
                statsHandler.postDelayed(this, 30 * 1000L);
        }
    };
    /** Pre-open document check / stale-record relocation in
     *  flight; extra taps are ignored until it resolves. */
    private boolean openCheckRunning = false;
    private PagedTextView textView;
    private ImageView pdfImage;
    // Cover as first page (v2.1): overlay above the reading area,
    // shown only when opening a book with no progress and a real
    // cover exists. Turning forward hides it into the text;
    // turning back from the first text page shows it again.
    private ImageView coverPageView;
    private boolean coverPageShowing = false;
    private boolean coverPageAvailable = false;
    private TextView footer;
    private SeekBar progressBar;
    private FrameLayout readerRoot;
    private LinearLayout bottomBar;
    /** Transparent touch inset around the 26dp visual circle
     *  (40dp view); v1.17 clamping is by the circle, not the view. */
    private static final int FLOAT_VISUAL_INSET_DP = 7;
    private Button floatBtn;
    private BookmarkRibbonView bookmarkRibbon;
    private FrameLayout quickOverlay;
    private TextView quickFontLabel;
    private Button quickFontMinus, quickFontPlus;
    private Button quickHorizBtn, quickVertBtn;
    private Button quickS2tOffBtn, quickS2tOnBtn;
    private Button quickBookmarkBtn;
    private TextView quickEyeLabel;
    private SeekBar quickEyeBar;
    private TextView quickNote;
    // Settings-panel controls that the quick panel can also change;
    // kept so opening settings re-syncs them (v1.9).
    private SeekBar settingsFontBar;
    private SeekBar[] settingsMarginBars;
    private Runnable settingsFontLabelRefresh;
    private Runnable settingsVerticalRefresh;
    private Runnable settingsS2tRefresh;
    // Raw (unconverted) text of the current text book; the displayed
    // text is this or its simplified->traditional conversion. Offsets
    // are identical either way (conversion preserves length).
    private String currentRawText;
    private S2TConverter s2tConverter;
    private int s2tGeneration = 0;
    private long footerLastTapAt = 0;
    private boolean seekDragging = false;
    private Runnable fontPreviewRefresh;
    private boolean exiting = false;
    private View warmthOverlay;
    private LinearLayout settingsPanel;
    private TextView frontLightStatusView;
    private TextView frontLightDiagView;
    private boolean frontLightDiagExpanded = false;
    private final List<TextView> syncStatusViews = new ArrayList<>();
    private final List<TextView> syncDetailViews = new ArrayList<>();
    private final List<Button> syncDetailButtons = new ArrayList<>();
    private final List<Button> openSyncFolderButtons = new ArrayList<>();
    private boolean syncDetailExpanded = false;
    private final List<TextView> localDirStatusViews = new ArrayList<>();
    private final List<LinearLayout> localDirListViews = new ArrayList<>();
    // Duplicate downloaded copies (Kang: a book already in the
    // original library must not also occupy the sync directory).
    // Last check result is kept across settings rebuilds; the
    // cleanup button is enabled only with a proven duplicate.
    private final List<TextView> duplicateStatusViews = new ArrayList<>();
    private final List<Button> duplicateCheckButtons = new ArrayList<>();
    private final List<Button> duplicateCleanupButtons = new ArrayList<>();
    private SyncManager.DuplicateReport lastDuplicateReport = null;
    private boolean duplicateCheckRunning = false;
    private boolean localScanRunning = false;
    // Original-library scan progress (Kang): hashing a folder of
    // large comics takes a while and used to look like nothing
    // happened until every book suddenly appeared. The scan now
    // reports 「掃描中…已找到 N 本」 and the shelf refreshes per
    // saved batch. Explicit path adds show the prompt at once;
    // ordinary background scans only if they run long.
    private final List<TextView> scanFeedbackViews = new ArrayList<>();
    private String scanFeedbackText = null;
    private int scanGeneration = 0;
    private boolean scanPromptShown = false;
    private long scanStartedAt = 0;
    private long scanLastActivityAt = 0;
    private int scanFound = 0;
    private int scanProcessed = 0;
    private int scanChanged = 0;
    private final android.os.Handler scanClearHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    // Set before a batch/completion shelf refresh so the rebuild
    // does not immediately start a redundant rescan.
    private boolean suppressLibraryScanOnce = false;
    // Scan request that arrived while a scan was running (e.g.
    // a path added mid-scan): queued, never dropped, or the
    // newly added path would not be scanned until next visit.
    private Set<String> pendingScanReviveUris;
    private boolean pendingScanSyncAfter;
    private boolean pendingScanExplicit;
    private String pendingExpectedCloud;
    private boolean inReader = false;
    // Library settings page (v1.10): same settings UI as the reader
    // panel, shown full-screen from the library 設定 button. All sync
    // and local-directory settings live there, not on the home screen.
    private boolean inSettingsPage = false;
    private PdfRenderer pdfRenderer;
    private ParcelFileDescriptor pdfFd;
    // Comic reader state (v1.7): extracted page files in comicDir,
    // current page reuses Book.pdfPage/pdfTotal for progress sync.
    private List<String> comicPages;
    // Split logical-page map for the open comic (built from page
    // image dimensions at load; null until then / not a comic).
    private ComicSpread comicSpreadMap;
    private boolean[] comicSpreads;
    private File comicDir;
    private Bitmap comicBitmap;
    private int comicBitmapPage = -1;
    private Bitmap comicNextBitmap;
    private int comicNextPage = -1;
    private boolean loading = false;
    // v1.29: image-dominant MOBI/AZW3/EPUB (comic) detected at
    // open; read page by page in the comic reader, not as
    // reflow text (whole-book text parse OOMs on image books).
    private boolean imageBookComic = false;
    // v1.12: true only after the user actually turns/jumps a page in
    // this reading session. Opening/restoring/repaginating/closing
    // must never stamp a fresh updatedAt or overwrite a newer stored
    // record (ProgressCore.shouldStamp).
    private boolean progressUserMoved = false;
    // TOC of the open book (v1.21): EPUB nav/NCX, PDF outline,
    // or detected chapters. Bookmarks/highlights live in
    // BookStore annotations and sync via the progress JSON.
    private List<Annotations.TocEntry> currentToc = new ArrayList<>();
    private String tocSourceNote = "";
    // PDF-reflow page-separator offsets, cached per raw text
    // (bookmark ribbon cross-mode mapping; regex over the whole
    // book on every page turn would be wasteful).
    private String cachedPageOffsetsText;
    private Map<Integer, Integer> cachedPageOffsets;

    /**
     * Current-page bookmark ribbon (Kang, 2026-12-13): small
     * 16x28dp-max, 50% grey (#808080), swallowtail notch, flush
     * with the top edge at the top-right. Geometry comes from
     * ReaderLayout.bookmarkRibbonDp, which confines the visual
     * ribbon to the top/right margin corner so it never covers
     * body content; the view itself is the (wider) touch rect,
     * extending only along the top margin strip.
     */
    private class BookmarkRibbonView extends View {
        private final android.graphics.Paint paint =
                new android.graphics.Paint();
        private final android.graphics.Path path =
                new android.graphics.Path();
        private int visualWPx, visualHPx, rightInsetPx;
        BookmarkRibbonView() {
            super(MainActivity.this);
            paint.setColor(0xFF808080); // 50% grey
            paint.setStyle(android.graphics.Paint.Style.FILL);
            setContentDescription("本頁已加入書籤，點按移除");
        }
        void setGeometry(int visualW, int visualH, int rightInset) {
            visualWPx = visualW;
            visualHPx = visualH;
            rightInsetPx = rightInset;
            invalidate();
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            if (visualWPx <= 0 || visualHPx <= 0) return;
            float x1 = getWidth() - rightInsetPx;
            float x0 = x1 - visualWPx;
            float y1 = visualHPx;
            float notch = Math.min(y1 * 0.30f, visualWPx * 0.55f);
            path.reset();
            path.moveTo(x0, 0);
            path.lineTo(x1, 0);
            path.lineTo(x1, y1);
            path.lineTo((x0 + x1) / 2f, y1 - notch);
            path.lineTo(x0, y1);
            path.close();
            c.drawPath(path, paint);
        }
    }

    // Corrupt-state-safe preference reads: a type-mismatched
    // value must fall back to the default, not crash-loop the
    // startup (Kang had to clear app data to reopen).
    private float safeFloat(String key, float def) {
        try { return settings.getFloat(key, def); }
        catch (ClassCastException e) { return def; }
    }
    private int safeInt(String key, int def) {
        try { return settings.getInt(key, def); }
        catch (ClassCastException e) { return def; }
    }
    private boolean safeBool(String key, boolean def) {
        try { return settings.getBoolean(key, def); }
        catch (ClassCastException e) { return def; }
    }
    private String safeString(String key, String def) {
        try {
            String v = settings.getString(key, def);
            return v == null ? def : v;
        } catch (ClassCastException e) { return def; }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        CrashLog.install(this);
        safeMode = CrashLog.beginStartup(this);
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        store = new BookStore(this);
        sync = new SyncManager(this, store);
        purgeSystemLogBooks();
        frontLight = new FrontLightController(this);

        float widthDp = getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density;
        float defaultFont = widthDp < 380 ? 18f : 20f; // Palma / Pubook Mobile narrow screens
        fontSp = safeFloat("fontSp", defaultFont);
        if (settings.contains("coldLevel")) {
            coldLevel = FrontLightController.clampLevel(
                    safeInt("coldLevel", 50));
            warmLevel = FrontLightController.clampLevel(
                    safeInt("warmLevel", 50));
        } else {
            // Migrate legacy brightness+warmth to dual channels.
            int[] cw = FrontLightController.legacyToColdWarm(
                    safeInt("brightness", 50),
                    safeInt("warmth", 0));
            coldLevel = cw[0];
            warmLevel = cw[1];
        }
        coldOn = safeBool("coldOn", true);
        warmOn = safeBool("warmOn", true);
        lightSyncAdjust = safeBool("lightSyncAdjust", true);
        fontChoiceId = safeString("fontChoiceId",
                FontChoice.DEFAULT_ID);
        vertical = safeBool("vertical", false);
        orientationMode = safeInt("orientationMode", 0);
        tapMode = safeInt("tapMode", 0);
        comicFit = safeInt("comicFit", 0);
        comicSplitSpread = safeBool("comicSplitSpread", true);
        comicSplitRightFirst = safeBool(
                "comicSplitRightFirst", true);
        letterSpacingEm = ReaderLayout.clampLetterSpacingEm(
                safeFloat("letterSpacingEm", 0f));
        lineSpacing = ReaderLayout.clampLineSpacing(safeFloat(
                "lineSpacing", ReaderLayout.LINE_SPACING_DEFAULT));
        marginTopDp = ReaderLayout.clampMarginDp(
                safeInt("marginTopDp", 16));
        marginBottomDp = ReaderLayout.clampMarginDp(
                safeInt("marginBottomDp", 16));
        marginLeftDp = ReaderLayout.clampMarginDp(
                safeInt("marginLeftDp", 16));
        marginRightDp = ReaderLayout.clampMarginDp(
                safeInt("marginRightDp", 16));
        s2tEnabled = safeBool("s2tEnabled", false);
        libraryCoverMode = safeBool("libraryCoverMode", false);
        libraryShelf = Math.max(0, Math.min(2,
                safeInt("libraryShelf", 0)));
        librarySort = LibrarySort.clamp(
                safeInt("librarySort", LibrarySort.RECENT));
        libraryMarkFilter = Math.max(0, Math.min(3,
                safeInt("libraryMarkFilter", 0)));
        bookSeriesEnabled = safeBool("bookSeriesEnabled", true);
        autoPageSeconds = Math.max(0, Math.min(300,
                safeInt("autoPageSeconds", 0)));
        sleepMinutes = Math.max(0, Math.min(600,
                safeInt("sleepMinutes", 0)));
        dictMode = Math.max(0, Math.min(1,
                safeInt("dictMode", 0)));
        // vc80: 1.15x removed; migrate old five-step index.
        int savedRate = safeInt("ttsRateIndexV2", -1);
        ttsRateIndex = savedRate >= 0
                ? ReaderExtras.clampTtsRateIndex(savedRate)
                : ReaderExtras.migrateOldTtsRateIndex(
                        safeInt("ttsRateIndex", 0));
        eyeCareEnabled = safeBool("eyeCareEnabled", false);
        eyeStrength = EyeCare.clampStrength(safeInt(
                "eyeStrength", EyeCare.DEFAULT_STRENGTH));
        eyeNightMode = EyeCare.clampNightMode(safeInt(
                "eyeNightMode", EyeCare.NIGHT_OFF));
        eyeNightStart = EyeCare.clampHour(safeInt(
                "eyeNightStart", EyeCare.DEFAULT_NIGHT_START));
        eyeNightEnd = EyeCare.clampHour(safeInt(
                "eyeNightEnd", EyeCare.DEFAULT_NIGHT_END));
        floatBtnXFrac = safeFloat("floatBtnXFrac", -1f);
        floatBtnYFrac = safeFloat("floatBtnYFrac", -1f);
        autoSync = safeBool("autoSync", false);
        latestKnownVersion = safeString("latestKnownVersion", "");
        latestKnownUrl = safeString("latestKnownUrl", "");
        latestKnownNotes = safeString("latestKnownNotes", "");
        applyOrientation();
        // 串流模式 crash/process-death leftover: a streamed
        // book's cache copy is only for the reading session
        // that fetched it. Nothing is being read yet at
        // startup, so clear it (and stale extraction caches of
        // cloud-only books) in the background.
        new Thread(() -> {
            sync.clearStreamingCache(null);
            clearStaleStreamingExtractionCaches();
        }).start();
        showLibrary();
        if (!store.quarantineNote.isEmpty())
            toast(store.quarantineNote);
        if (safeMode) {
            // Previous launch died during startup: do not repeat
            // whatever it was doing. No auto scan (gated in
            // scanAfterLibraryShown), no auto sync, no cover
            // loading; let the user clean up or proceed.
            showSafeModeDialog();
        } else {
            // Sync on app open (background). Startup counts as
            // stable once this finishes (or after a generous
            // fallback if sync hangs); a crash before that puts
            // the next launch into safe mode.
            runSync(() -> {
                markStartupStable();
                if (!inReader) refreshLibraryOrSettings();
            });
            if (sync.getFolderUri() == null) {
                // No initial sync to wait for: stable once the
                // library scan has had a chance to run. The scan
                // completion also marks stable (see below).
                new android.os.Handler(getMainLooper())
                        .postDelayed(this::markStartupStable, 30000L);
            } else {
                new android.os.Handler(getMainLooper())
                        .postDelayed(this::markStartupStable, 120000L);
            }
            scheduleAutoSync();
            // A close-time write still owed from last time:
            // the opening full sync above retries it; this persisted
            // job is the backup if that sync fails or the app
            // is closed again before it finishes.
            if (sync.isPendingCloseSync())
                CloseSyncScheduler.schedule(this, 60_000L);
            maybeCheckForUpdate();
            if (CrashLog.hasUnacknowledgedCrash(this))
                showCrashNoticeDialog();
        }
    }

    private void markStartupStable() {
        if (startupStableMarked) return;
        startupStableMarked = true;
        CrashLog.markStable(this);
    }

    /** Safe-mode prompt: cleanup keeps library paths, progress
     *  and settings; only caches and corrupt state go. */
    private void showSafeModeDialog() {
        String crash = CrashLog.read(this);
        String firstLine = crash.isEmpty() ? ""
                : "\n\n上次異常記錄已保存，可在設定「詳細診斷」查看／複製。";
        new AlertDialog.Builder(this)
                .setTitle("安全模式")
                .setMessage("上次啟動未正常結束，已跳過自動掃描、"
                        + "同步與封面載入，避免再次閃退。"
                        + "書庫路徑、閱讀進度與設定都保留。"
                        + firstLine)
                .setPositiveButton("清除快取與損壞狀態", (d, w) -> {
                    clearCachesAndCorruptState();
                    exitSafeMode(true);
                })
                .setNeutralButton("查看錯誤記錄",
                        (d, w) -> showCrashLogDialog(true))
                .setNegativeButton("直接正常啟動", (d, w) ->
                        exitSafeMode(true))
                .setCancelable(false)
                .show();
    }

    private void exitSafeMode(boolean restartWork) {
        safeMode = false;
        CrashLog.acknowledgeCrash(this);
        showLibrary();
        if (restartWork) {
            runSync(() -> {
                markStartupStable();
                if (!inReader) refreshLibraryOrSettings();
            });
            scheduleAutoSync();
            new android.os.Handler(getMainLooper())
                    .postDelayed(this::markStartupStable, 120000L);
        }
    }

    /** One-tap cleanup: cover/comic extraction caches, scan
     *  hash cache and stale feedback state. Library paths,
     *  progress, settings and the crash log are kept. */
    private void clearCachesAndCorruptState() {
        new Thread(() -> {
            deleteRecursive(coverCacheDir());
            File cache = getCacheDir();
            File[] files = cache.listFiles();
            if (files != null)
                for (File f : files) {
                    // Never delete the book being streamed
                    // right now from under the reader.
                    if (streamingSessionBook != null
                            && SyncCore.STREAMING_CACHE_DIR
                                    .equals(f.getName()))
                        continue;
                    deleteRecursive(f);
                }
            sync.clearScanCache();
            runOnUiThread(() ->
                    toast("已清除快取與損壞狀態，書庫路徑／進度／設定保留"));
        }).start();
    }

    private void showCrashNoticeDialog() {
        new AlertDialog.Builder(this)
                .setTitle("上次異常結束")
                .setMessage("軟體上次異常結束，記錄已保存。"
                        + "可在設定「詳細診斷」查看或複製，"
                        + "傳給開發者協助修正。")
                .setPositiveButton("查看錯誤記錄",
                        (d, w) -> showCrashLogDialog(false))
                .setNegativeButton("知道了", (d, w) ->
                        CrashLog.acknowledgeCrash(this))
                .show();
    }

    private void showCrashLogDialog(boolean fromSafeMode) {
        String crash = CrashLog.read(this);
        TextView tv = label(crash.isEmpty()
                ? "目前沒有錯誤記錄。" : crash, 13);
        tv.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(tv);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("錯誤記錄")
                .setView(scroll)
                .setPositiveButton("複製", (d, w) -> {
                    copyToClipboard("哈寶寶閱讀器錯誤記錄", crash);
                    toast("已複製錯誤記錄");
                    if (fromSafeMode) showSafeModeDialog();
                })
                .setNegativeButton("關閉", (d, w) -> {
                    if (fromSafeMode) showSafeModeDialog();
                    else CrashLog.acknowledgeCrash(this);
                });
        builder.show();
    }

    private void copyToClipboard(String labelText, String text) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager)
                        getSystemService(CLIPBOARD_SERVICE);
        if (cm != null)
            cm.setPrimaryClip(android.content.ClipData
                    .newPlainText(labelText, text));
    }

    @Override protected void onPause() {
        super.onPause();
        // Auto-turn pauses with the app; the sleep countdown
        // keeps its remaining time for the next resume
        // instead of closing the app from the background.
        readerTimerHandler.removeCallbacks(autoTurnTask);
        readerTimerHandler.removeCallbacks(eyeCareTask);
        if (sleepDeadlineAt > 0) {
            sleepRemainingMs = Math.max(0,
                    sleepDeadlineAt
                            - System.currentTimeMillis());
            readerTimerHandler.removeCallbacks(sleepTask);
            sleepDeadlineAt = 0;
        }
        flushStats();
        saveProgress();
    }

    @Override protected void onResume() {
        super.onResume();
        // Background time never counts: restart the clock.
        statsLastTickAt = System.currentTimeMillis();
        statsLastActivityAt = statsLastTickAt;
        applyEyeCare();
        scheduleEyeCareCheck();
        if (inReader) {
            statsHandler.removeCallbacks(statsTick);
            statsHandler.postDelayed(statsTick, 30 * 1000L);
            scheduleAutoTurn();
            if (sleepRemainingMs > 0) {
                sleepDeadlineAt = System.currentTimeMillis()
                        + sleepRemainingMs;
                readerTimerHandler.postDelayed(sleepTask,
                        sleepRemainingMs);
            }
        }
    }

    @Override protected void onDestroy() {
        stopTts(true);
        stopReaderTimers();
        autoSyncHandler.removeCallbacks(autoSyncTask);
        statsHandler.removeCallbacks(statsTick);
        super.onDestroy();
    }

    /** (Re)starts the 10-minute auto-sync timer if enabled. */
    private void scheduleAutoSync() {
        autoSyncHandler.removeCallbacks(autoSyncTask);
        if (autoSync) autoSyncHandler.postDelayed(autoSyncTask, 10 * 60 * 1000L);
    }

    private void setAutoSync(boolean on) {
        autoSync = on;
        settings.edit().putBoolean("autoSync", on).apply();
        scheduleAutoSync();
        refreshAutoSyncButtons();
        refreshSyncViews();
    }

    private void refreshAutoSyncButtons() {
        for (Button b : autoSyncButtons) {
            styleOptionButton(b, autoSync,
                    "自動同步（開啟軟體期間每 10 分鐘）："
                            + (autoSync ? "開啟" : "關閉"));
        }
    }

    private void toggleAutoSync() {
        if (autoSync) {
            setAutoSync(false);
            toast("已關閉自動同步");
            return;
        }
        if (sync.getFolderUri() == null) {
            // Guide cloud setup first; enable automatically once picked.
            pendingAutoSync = true;
            toast("先設定雲端同步，設定完成後自動同步會開啟");
            showSyncGuide();
            return;
        }
        setAutoSync(true);
        toast("已開啟自動同步（開啟軟體期間每 10 分鐘）");
    }

    // v2.2 sync choices are two mutually exclusive pairs
    // (Kang): sync mode = 書檔與進度同步 / 串流模式（僅進度
    // 同步）, and comics = 不同步 / 跟隨同步模式. They map
    // onto the existing per-device switches (streamingMode /
    // comicNoSync prefs), so an old setting carries over with
    // no reset and sync behaviour itself is unchanged: the
    // old 串流開 = 串流模式, 串流關 = 書檔與進度同步; the old
    // 漫畫完全不同步開 = 漫畫不同步, 關 = 跟隨同步模式.
    // Auto-sync stays a separate timing switch. Each option
    // button's tag says which side of its pair it is.
    private void refreshComicNoSyncButtons() {
        boolean noSync = sync.isComicNoSync();
        for (Button b : comicNoSyncButtons) {
            boolean isNoSyncSide = Boolean.TRUE.equals(b.getTag());
            styleOptionButton(b, isNoSyncSide == noSync,
                    isNoSyncSide ? "漫畫不同步" : "漫畫跟隨同步模式");
        }
    }

    private void setComicNoSyncChoice(boolean noSync) {
        if (noSync == sync.isComicNoSync()) return;
        sync.setComicNoSync(noSync);
        refreshComicNoSyncButtons();
        refreshSyncViews();
        toast(noSync
                ? "漫畫改為不同步：漫畫進度不進雲端、不上傳、"
                + "不下載，刪除也不傳（閱讀統計時間仍同步）；"
                + "雲端舊漫畫保留不自動刪除"
                : "漫畫改為跟隨同步模式：跟著上面的同步模式走，"
                + "下次同步時漫畫照該模式上傳／下載或點開才抓");
    }

    private void refreshStreamingButtons() {
        boolean streaming = sync.isStreamingMode();
        for (Button b : streamingButtons) {
            boolean isStreamingSide =
                    Boolean.TRUE.equals(b.getTag());
            styleOptionButton(b, isStreamingSide == streaming,
                    isStreamingSide
                            ? "串流模式（僅進度同步）"
                            : "書檔與進度同步");
        }
    }

    private void setSyncModeChoice(boolean streaming) {
        if (streaming == sync.isStreamingMode()) return;
        sync.setStreamingMode(streaming);
        refreshStreamingButtons();
        refreshSyncViews();
        toast(streaming
                ? "已改為串流模式（僅進度同步）：同步只同步進度／"
                + "書籤／畫線／統計，不下載雲端書檔；書櫃照常"
                + "顯示雲端書，點開才抓那一本到暫存閱讀，"
                + "關閉後清除。本機新書照常上傳，已下載的書"
                + "不受影響"
                : "已改為書檔與進度同步：現在開始同步，把雲端書"
                + "下載到這台裝置，本機新書也會上傳");
        // Switching back to 書檔與進度同步 should bring the
        // books down without making the user hunt for the sync
        // button; switching to streaming needs no sync (nothing
        // to undo, downloaded books stay). In the reader, leave
        // sync to the usual paths.
        if (!streaming && !inReader
                && sync.getFolderUri() != null)
            runSyncUser();
        else if (!inReader)
            refreshLibraryOrSettings();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (inReader && currentBook != null && isPdfOriginal()) {
            pdfImage.post(this::renderPdfPage);
        } else if (inReader && currentBook != null && isComic()) {
            pdfImage.post(this::renderComicPage);
        }
        if (inReader && floatBtn != null)
            floatBtn.post(this::positionFloatingButton);
    }

    // ---------- helpers ----------
    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }
    private float spToPx(float sp) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                getResources().getDisplayMetrics());
    }
    private Button bigButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(16);
        b.setTextColor(Color.BLACK);
        b.setBackgroundColor(Color.WHITE);
        b.setMinHeight(dp(48));
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        return b;
    }
    /**
     * UI convention (Kang, v1.5) — do not mix these up:
     *   - Section titles: white text on a black banner (addSectionHeader).
     *   - Option buttons (one-of-many / on-off choices): NEVER inverted.
     *     Selected = "● text" + bold + thicker border; unselected =
     *     "○ text"; both stay black text on white.
     *   - Plain action buttons (close, sync, exit, zoom, font −/+, ...):
     *     no circle, unchanged white button.
     * Any future option button must go through this helper.
     */
    private void styleOptionButton(Button b, boolean selected, String text) {
        b.setText((selected ? "● " : "○ ") + text);
        b.setTextColor(Color.BLACK);
        b.setTypeface(selected ? android.graphics.Typeface.DEFAULT_BOLD
                : android.graphics.Typeface.DEFAULT);
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(4));
        bg.setStroke(dp(selected ? 2 : 1), Color.BLACK);
        b.setBackground(bg);
    }
    /**
     * Quick-panel option button (Kang alignment): same visual
     * start/end as the font-size buttons above and identical
     * column geometry across the 排版 / 簡轉繁 rows.
     * - The option background is inset 4dp horizontally / 6dp
     *   vertically, matching the Material default button
     *   background inset of the font −/+ buttons, so the bordered
     *   option area shrinks to exactly the font-button area
     *   instead of extending to the view edge.
     * - Left gravity + fixed left padding puts the ●/○ at the
     *   same x in every column and row; a tab stop at 20dp puts
     *   the label text at the same x regardless of symbol width
     *   or selected bold.
     */
    /** One line, never wrapped or clipped: clears the default
     *  button minimum width (which forced 書籤清單/書內搜尋/
     *  匯出筆記 to wrap in the quick panel on phone widths) and
     *  auto-shrinks the text to fit its cell instead. */
    private void fitSingleLine(Button b, float maxSp) {
        b.setSingleLine(true);
        b.setEllipsize(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setTextSize(maxSp);
        if (android.os.Build.VERSION.SDK_INT >= 26)
            b.setAutoSizeTextTypeUniformWithConfiguration(
                    10, Math.round(maxSp), 1,
                    TypedValue.COMPLEX_UNIT_SP);
    }

    private void styleQuickOptionButton(Button b, boolean selected,
            String text) {
        styleOptionButton(b, selected, text);
        b.setBackground(new android.graphics.drawable.InsetDrawable(
                b.getBackground(), dp(4), dp(6), dp(4), dp(6)));
        b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(10), dp(6), dp(6), dp(6));
        fitSingleLine(b, 15);
        android.text.SpannableString span =
                new android.text.SpannableString(
                        (selected ? "●" : "○") + "\t" + text);
        span.setSpan(new android.text.style.TabStopSpan.Standard(dp(20)),
                0, span.length(),
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setText(span);
    }

    private TextView label(String text, float size) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(Color.BLACK);
        t.setPadding(0, dp(7), 0, dp(2));
        return t;
    }
    /** Small ON/OFF toggle (Kang final front-light design): visual
     * track ~32x18dp, ON = black track + white knob right, OFF =
     * white track + gray knob left, small ON/OFF text beside it.
     * Padding enlarges the touch area without taking layout space
     * beyond the row height. */
    private class MiniToggle extends LinearLayout {
        private final android.widget.FrameLayout track;
        private final View knob;
        private final TextView stateText;
        private boolean on;
        MiniToggle(boolean initial) {
            super(MainActivity.this);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(6), dp(10), dp(2), dp(10));
            setClickable(true);
            setFocusable(true);
            track = new android.widget.FrameLayout(MainActivity.this);
            knob = new View(MainActivity.this);
            android.widget.FrameLayout.LayoutParams klp =
                    new android.widget.FrameLayout.LayoutParams(dp(11), dp(11));
            klp.gravity = Gravity.CENTER_VERTICAL;
            track.addView(knob, klp);
            addView(track, new LinearLayout.LayoutParams(dp(32), dp(18)));
            stateText = new TextView(MainActivity.this);
            stateText.setTextSize(12);
            stateText.setTextColor(Color.BLACK);
            stateText.setPadding(dp(5), 0, 0, 0);
            stateText.setMinWidth(dp(30));
            addView(stateText);
            setOnState(initial);
        }
        void setOnState(boolean v) {
            on = v;
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(9));
            bg.setColor(on ? Color.BLACK : Color.WHITE);
            bg.setStroke(dp(1), on ? Color.BLACK : Color.GRAY);
            track.setBackground(bg);
            android.graphics.drawable.GradientDrawable kg =
                    new android.graphics.drawable.GradientDrawable();
            kg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            kg.setColor(on ? Color.WHITE : Color.GRAY);
            knob.setBackground(kg);
            android.widget.FrameLayout.LayoutParams klp =
                    (android.widget.FrameLayout.LayoutParams) knob.getLayoutParams();
            klp.gravity = Gravity.CENTER_VERTICAL
                    | (on ? Gravity.RIGHT : Gravity.LEFT);
            klp.leftMargin = on ? 0 : dp(2);
            klp.rightMargin = on ? dp(2) : 0;
            knob.setLayoutParams(klp);
            stateText.setText(on ? "ON" : "OFF");
            setContentDescription(on ? "ON" : "OFF");
        }
    }
    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMargins(dp(2), dp(2), dp(2), dp(2));
            r.addView(v, lp);
        }
        return r;
    }
    private Button headerButton(String text) {
        Button b = bigButton(text);
        b.setTextSize(15);
        b.setMinHeight(dp(44));
        return b;
    }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private void applyOrientation() {
        int o = orientationMode == 1 ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : orientationMode == 2 ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        setRequestedOrientation(o);
    }

    private void saveSettings() {
        settings.edit()
                .putFloat("fontSp", fontSp)
                .putInt("coldLevel", coldLevel)
                .putInt("warmLevel", warmLevel)
                .putBoolean("coldOn", coldOn)
                .putBoolean("warmOn", warmOn)
                .putBoolean("lightSyncAdjust", lightSyncAdjust)
                // Legacy derived values, for downgrade compatibility.
                .putInt("brightness", FrontLightController
                        .deriveBrightnessWarmth(
                                coldOn ? coldLevel : 0,
                                warmOn ? warmLevel : 0)[0])
                .putInt("warmth", FrontLightController
                        .deriveBrightnessWarmth(
                                coldOn ? coldLevel : 0,
                                warmOn ? warmLevel : 0)[1])
                .putString("fontChoiceId", fontChoiceId)
                .putBoolean("vertical", vertical)
                .putInt("orientationMode", orientationMode)
                .putInt("tapMode", tapMode)
                .putInt("comicFit", comicFit)
                .putBoolean("comicSplitSpread", comicSplitSpread)
                .putBoolean("comicSplitRightFirst", comicSplitRightFirst)
                .putFloat("letterSpacingEm", letterSpacingEm)
                .putFloat("lineSpacing", lineSpacing)
                .putInt("marginTopDp", marginTopDp)
                .putInt("marginBottomDp", marginBottomDp)
                .putInt("marginLeftDp", marginLeftDp)
                .putInt("marginRightDp", marginRightDp)
                .putBoolean("s2tEnabled", s2tEnabled)
                .putBoolean("libraryCoverMode", libraryCoverMode)
                .putInt("libraryShelf", libraryShelf)
                .putInt("librarySort", librarySort)
                .putInt("libraryMarkFilter", libraryMarkFilter)
                .putBoolean("bookSeriesEnabled", bookSeriesEnabled)
                .putInt("autoPageSeconds", autoPageSeconds)
                .putInt("sleepMinutes", sleepMinutes)
                .putInt("dictMode", dictMode)
                .putInt("ttsRateIndexV2", ttsRateIndex)
                .putBoolean("eyeCareEnabled", eyeCareEnabled)
                .putInt("eyeStrength", eyeStrength)
                .putInt("eyeNightMode", eyeNightMode)
                .putInt("eyeNightStart", eyeNightStart)
                .putInt("eyeNightEnd", eyeNightEnd)
                .putFloat("floatBtnXFrac", floatBtnXFrac)
                .putFloat("floatBtnYFrac", floatBtnYFrac)
                .apply();
    }

    private String appVersionName() {
        try {
            String v = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            return v != null ? v : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Daily update check: background GET of GitHub's latest
     *  release for hobobkang/HabaoReader. Attempt time is
     *  recorded up front so even offline opens check at most
     *  once a day. Failure is silent (no prompt, no retry
     *  until tomorrow); a newer release only adds the home
     *  banner — never a forced dialog. */
    private void maybeCheckForUpdate() {
        if (safeMode || updateCheckRunning) return;
        long now = System.currentTimeMillis();
        long last = 0;
        try {
            last = settings.getLong("lastUpdateCheckAt", 0);
        } catch (ClassCastException ignored) { }
        if (!UpdateCheck.shouldCheck(last, now)) return;
        updateCheckRunning = true;
        settings.edit().putLong("lastUpdateCheckAt", now).apply();
        new Thread(() -> {
            java.net.HttpURLConnection conn = null;
            try {
                conn = (java.net.HttpURLConnection) new java.net.URL(
                        UpdateCheck.LATEST_RELEASE_API)
                        .openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("Accept",
                        "application/vnd.github+json");
                conn.setRequestProperty("User-Agent",
                        "HabaoReader/" + appVersionName());
                if (conn.getResponseCode() != 200) return;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(
                                conn.getInputStream(),
                                StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int n;
                    while ((n = br.read(buf)) > 0)
                        sb.append(buf, 0, n);
                }
                UpdateCheck.Release rel =
                        UpdateCheck.parseLatest(sb.toString());
                if (rel == null) return;
                boolean changed = !rel.version.equals(
                        latestKnownVersion)
                        || !rel.downloadUrl.equals(latestKnownUrl)
                        || !rel.notes.equals(latestKnownNotes);
                latestKnownVersion = rel.version;
                latestKnownUrl = rel.downloadUrl;
                latestKnownNotes = rel.notes;
                settings.edit()
                        .putString("latestKnownVersion", rel.version)
                        .putString("latestKnownUrl", rel.downloadUrl)
                        .putString("latestKnownNotes", rel.notes)
                        .apply();
                if (changed && !inReader && !inSettingsPage)
                    runOnUiThread(this::showLibrary);
            } catch (Exception ignored) {
                // Offline / GitHub unreachable: stay silent.
            } finally {
                if (conn != null) conn.disconnect();
                updateCheckRunning = false;
            }
        }).start();
    }

    /** Tapping 「有新版 X，查看更新」 first shows that
     *  version's changelog (the GitHub Release body, which
     *  publishing must fill with the version changelog),
     *  then lets the user choose 下載更新 or 稍後. */
    private void showUpdateDialog() {
        final String url = latestKnownUrl.isEmpty()
                ? UpdateCheck.RELEASES_PAGE : latestKnownUrl;
        String notes = latestKnownNotes.trim();
        if (notes.isEmpty())
            notes = "此版更新內容請見下載頁。";
        TextView body = label(notes, 15);
        body.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("有新版 " + latestKnownVersion)
                .setView(scroll)
                .setPositiveButton("下載更新", (d, w) -> {
                    try {
                        startActivity(new Intent(
                                Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        toast("無法開啟下載頁：" + url);
                    }
                })
                .setNegativeButton("稍後", null)
                .show();
    }

    /** Credit elapsed reading time since the last tick, capped
     *  at IDLE_CAP after the last page turn/tap. Settings panel
     *  open = not reading. Whole seconds are stored; the
     *  sub-second remainder carries over. */
    private void flushStats() {
        long now = System.currentTimeMillis();
        if (!inReader || currentBook == null || loading
                || statsLastTickAt == 0
                || (settingsPanel != null
                        && settingsPanel.getVisibility()
                                == View.VISIBLE)) {
            statsLastTickAt = now;
            return;
        }
        long creditUntil = Math.min(now,
                statsLastActivityAt + ReadingStats.IDLE_CAP_MS);
        long creditMs = Math.max(0, creditUntil - statsLastTickAt);
        String date = ReadingStats.dateOf(statsLastTickAt);
        statsLastTickAt = now;
        if (creditMs <= 0) return;
        statsPendingSeconds += creditMs / 1000.0;
        long whole = (long) statsPendingSeconds;
        if (whole <= 0) return;
        statsPendingSeconds -= whole;
        store.saveStats(ReadingStats.addSeconds(
                store.loadStats(), sync.getDeviceId(), date,
                currentBook.hash, currentBook.legacyId,
                currentBook.title, currentBook.format,
                currentBook.shelf, currentBook.sourceFolder,
                currentBook.comicFolder, currentBook.size,
                whole));
    }

    private int statsShelfTab = 0;   // 0 all 1 book 2 comic
    private int statsPeriodTab = 0;  // month/quarter/year

    /** Reading statistics page: today/week/total/streak/
     *  finished, last-7-days bars, month/quarter/year periods
     *  and per-book totals; 全部/書籍/漫畫 switch filters by
     *  effective shelf. Compact black-and-white. */
    private void showStats() {
        flushStats();
        final LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setPadding(dp(16), dp(16), dp(16), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.addView(root);
        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            root.removeAllViews();
            String shelf = statsShelfTab == 1
                    ? BookFormats.SHELF_BOOK
                    : statsShelfTab == 2
                            ? BookFormats.SHELF_COMIC : "";
            List<ReadingStats.Entry> list = ReadingStats
                    .filterShelf(store.loadStats(), shelf);
            String today = ReadingStats.dateOf(
                    System.currentTimeMillis());
            // Shelf switch. Fixed 48dp height + single-line
            // auto-shrink + top spacing: the tabs used to sit
            // pressed against the dialog title and clip their
            // text on phone screens (Kang screenshot).
            LinearLayout shelfRow = new LinearLayout(this);
            shelfRow.setPadding(0, dp(6), 0, dp(4));
            String[] shelfNames = {"全部", "書籍", "漫畫"};
            for (int i = 0; i < 3; i++) {
                final int idx = i;
                Button b = bigButton(shelfNames[i]);
                b.setMinHeight(dp(48));
                b.setGravity(Gravity.CENTER);
                b.setPadding(dp(6), dp(10), dp(6), dp(10));
                fitSingleLine(b, 16);
                if (statsShelfTab == i) {
                    b.setBackgroundColor(Color.BLACK);
                    b.setTextColor(Color.WHITE);
                }
                b.setOnClickListener(v -> {
                    statsShelfTab = idx;
                    rebuild[0].run();
                });
                shelfRow.addView(b, new LinearLayout.LayoutParams(
                        0, dp(48), 1f));
            }
            root.addView(shelfRow);
            int finished = 0;
            for (BookStore.Book b : store.load()) {
                if (!shelf.isEmpty() && !shelf.equals(
                        BookFormats.shelfOf(b.format, b.shelf, b.comicFolder)))
                    continue;
                if (b.percent() >= 0.995) finished++;
            }
            TextView summary = label(
                    "今日 " + ReadingStats.formatDuration(
                            ReadingStats.secondsOn(list, today))
                    + "　本週 " + ReadingStats.formatDuration(
                            ReadingStats.weekSeconds(list, today))
                    + "\n累計 " + ReadingStats.formatDuration(
                            ReadingStats.totalSeconds(list))
                    + "　連續 " + ReadingStats.streakDays(list, today)
                    + " 天　讀完 " + finished + " 本", 16);
            summary.setPadding(0, dp(10), 0, dp(6));
            root.addView(summary);
            // Last 7 days bars
            root.addView(label("近 7 天", 15));
            long[] last7 = ReadingStats.last7Days(list, today);
            long max = 1;
            for (long v : last7) max = Math.max(max, v);
            String[] dow = {"一", "二", "三", "四", "五", "六", "日"};
            for (int i = 0; i < 7; i++) {
                String date = ReadingStats.shiftDays(today, i - 6);
                LinearLayout row = new LinearLayout(this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(2), 0, dp(2));
                // Weekday from the date itself (Mon-first index).
                java.util.Calendar cal = java.util.Calendar
                        .getInstance();
                cal.clear();
                String[] pp = date.split("-");
                cal.set(Integer.parseInt(pp[0]),
                        Integer.parseInt(pp[1]) - 1,
                        Integer.parseInt(pp[2]));
                int wd = (cal.get(java.util.Calendar.DAY_OF_WEEK)
                        + 5) % 7;
                TextView dayLabel = label(
                        date.substring(5).replace("-", "/")
                                + "（" + dow[wd] + "）", 13);
                row.addView(dayLabel,
                        new LinearLayout.LayoutParams(dp(92),
                                LinearLayout.LayoutParams
                                        .WRAP_CONTENT));
                View bar = new View(this);
                bar.setBackgroundColor(Color.BLACK);
                row.addView(bar, new LinearLayout.LayoutParams(
                        0, dp(14), Math.max(0.01f, last7[i])));
                View spacer = new View(this);
                row.addView(spacer, new LinearLayout.LayoutParams(
                        0, dp(14),
                        Math.max(0.01f, max - last7[i])));
                TextView val = label(" "
                        + ReadingStats.formatDuration(last7[i]), 13);
                row.addView(val, new LinearLayout.LayoutParams(
                        dp(86), LinearLayout.LayoutParams
                                .WRAP_CONTENT));
                root.addView(row);
            }
            // Period switch: month / quarter / year
            LinearLayout periodRow = new LinearLayout(this);
            periodRow.setPadding(0, dp(10), 0, dp(4));
            String[] periodNames = {"每月", "每季", "每年"};
            for (int i = 0; i < 3; i++) {
                final int idx = i;
                Button b = bigButton(periodNames[i]);
                b.setMinHeight(dp(48));
                b.setGravity(Gravity.CENTER);
                b.setPadding(dp(6), dp(10), dp(6), dp(10));
                fitSingleLine(b, 16);
                if (statsPeriodTab == i) {
                    b.setBackgroundColor(Color.BLACK);
                    b.setTextColor(Color.WHITE);
                }
                b.setOnClickListener(v -> {
                    statsPeriodTab = idx;
                    rebuild[0].run();
                });
                periodRow.addView(b, new LinearLayout.LayoutParams(
                        0, dp(48), 1f));
            }
            root.addView(periodRow);
            for (ReadingStats.Period p : ReadingStats.periods(
                    list, statsPeriodTab, today)) {
                root.addView(label(p.label + "　"
                        + ReadingStats.formatDuration(p.seconds)
                        + "　" + p.books + " 本　" + p.days + " 天",
                        15));
            }
            // Per-book totals (top 10, Kang)
            TextView perBookTitle = label("每本閱讀時間", 15);
            perBookTitle.setPadding(0, dp(12), 0, dp(4));
            root.addView(perBookTitle);
            List<ReadingStats.Entry> perBook =
                    ReadingStats.perBook(list);
            if (perBook.isEmpty())
                root.addView(label("尚無紀錄，開始閱讀後自動計時"
                        + "（5 分鐘沒翻頁自動暫停）", 14));
            // Complete names (Kang): old stats entries only
            // stored the bare title (「Vol.04」), so resolve
            // each entry against the current library by
            // hash/legacyId and borrow its series folder
            // (and fuller title) before displaying. New
            // entries carry sourceFolder themselves, which
            // also covers books no longer in the library
            // and other devices' entries.
            java.util.Map<String, BookStore.Book> byHash =
                    new java.util.HashMap<>();
            java.util.Map<String, BookStore.Book> byLegacy =
                    new java.util.HashMap<>();
            for (BookStore.Book b : store.load()) {
                if (!b.hash.isEmpty()) byHash.put(b.hash, b);
                if (!b.legacyId.isEmpty())
                    byLegacy.put(b.legacyId, b);
            }
            for (int i = 0; i < Math.min(10, perBook.size()); i++) {
                ReadingStats.Entry e = perBook.get(i).copy();
                BookStore.Book b = !e.hash.isEmpty()
                        ? byHash.get(e.hash) : null;
                if (b == null && !e.legacyId.isEmpty())
                    b = byLegacy.get(e.legacyId);
                if (b != null) {
                    if (e.sourceFolder.isEmpty())
                        e.sourceFolder = b.sourceFolder;
                    if (b.title.length() > e.title.length())
                        e.title = b.title;
                    if (e.format.isEmpty()) e.format = b.format;
                    if (e.shelf.isEmpty()) e.shelf = b.shelf;
                    e.comicFolder |= b.comicFolder;
                }
                root.addView(label(
                        ReadingStats.displayTitle(e) + "　"
                        + ReadingStats.formatDuration(e.seconds),
                        14));
            }
            TextView note = label(
                    "5 分鐘沒翻頁自動暫停計時；統計會隨進度同步"
                    + "到其他裝置（漫畫不同步時漫畫統計仍同步）",
                    12);
            note.setPadding(0, dp(12), 0, 0);
            root.addView(note);
        };
        rebuild[0].run();
        new AlertDialog.Builder(this)
                .setTitle("閱讀統計")
                .setView(scroll)
                .setPositiveButton("關閉", null)
                .show();
    }

    /**
     * Concise changelog page (Kang): newest first, 2-4 short
     * lines per version. Content lives in assets/changelog.txt
     * so each release only appends a block at the top; README
     * release checklist requires updating it every version.
     */
    private void showChangelog() {
        String text;
        try (InputStream in = getAssets().open("changelog.txt")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = "Changelog 讀取失敗。";
        }
        // Bold the version heading lines (vX.Y on their own line).
        android.text.SpannableString span =
                new android.text.SpannableString(text);
        int pos = 0;
        while (pos < text.length()) {
            int nl = text.indexOf('\n', pos);
            if (nl < 0) nl = text.length();
            String line = text.substring(pos, nl).trim();
            if (line.matches("v\\d+\\.\\d+")) {
                span.setSpan(new android.text.style.StyleSpan(
                        android.graphics.Typeface.BOLD), pos, nl,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                span.setSpan(new android.text.style.RelativeSizeSpan(1.15f),
                        pos, nl,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            pos = nl + 1;
        }
        TextView body = new TextView(this);
        body.setText(span);
        body.setTextSize(15);
        body.setTextColor(Color.BLACK);
        body.setLineSpacing(0, 1.35f);
        body.setPadding(dp(18), dp(12), dp(18), dp(16));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("Changelog")
                .setView(scroll)
                .setPositiveButton("關閉", null)
                .show();
    }

    /**
     * License page (Kang): full text identical to the repo
     * LICENSE (non-commercial, attribution required), kept in
     * assets/license.txt so the app and GitHub stay in sync.
     * Scrollable, close button, same style as Changelog.
     */
    private void showLicense() {
        String text;
        try (InputStream in = getAssets().open("license.txt")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = "授權宣告讀取失敗。";
        }
        TextView body = new TextView(this);
        body.setText(text.trim());
        body.setTextSize(15);
        body.setTextColor(Color.BLACK);
        body.setLineSpacing(0, 1.35f);
        body.setPadding(dp(18), dp(12), dp(18), dp(16));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("授權宣告")
                .setView(scroll)
                .setPositiveButton("關閉", null)
                .show();
    }

    // ---------- library ----------
    /** Clean up system error logs (errpro_*.txt, crash-log...)
     *  imported as books before the scan exclusion existed:
     *  remove the record and tombstone it so the next sync
     *  deletes the cloud copy and other devices drop it too.
     *  The physical file in the original library is untouched. */
    private void purgeSystemLogBooks() {
        try {
            List<BookStore.Book> list = store.load();
            List<SyncCore.Tombstone> tombs = new ArrayList<>();
            long now = System.currentTimeMillis();
            list.removeIf(b -> {
                if (!SyncCore.isSystemLogRecord(b.toRecord()))
                    return false;
                tombs.add(SyncCore.Tombstone.fromRecord(
                        b.toRecord(), now));
                return true;
            });
            if (!tombs.isEmpty()) {
                store.addTombstones(tombs);
                store.save(list);
            }
        } catch (Exception ignored) {}
    }

    private void showLibrary() {
        inReader = false;
        inSettingsPage = false;
        syncStatusViews.clear();
        syncDetailViews.clear();
        syncDetailButtons.clear();
        openSyncFolderButtons.clear();
        localDirStatusViews.clear();
        localDirListViews.clear();
        duplicateStatusViews.clear();
        duplicateCheckButtons.clear();
        duplicateCleanupButtons.clear();
        autoSyncButtons.clear();
        comicNoSyncButtons.clear();
        streamingButtons.clear();
        cloudButtons.clear();
        cloudButtonNames.clear();
        manualSyncButtons.clear();
        cancelSyncButtons.clear();
        syncProgressBars.clear();
        syncFeedbackViews.clear();
        scanFeedbackViews.clear();
        closePdfRenderer();
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(Color.WHITE);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        libraryScroll = scroll;
        coverGridState = null;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(12), dp(14), dp(16));
        scroll.addView(root);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Header (v1.15): title/subtitle on the left, Kang's approved
        // icon artwork in the blank top-right corner. Icon 60dp
        // (enlarged from 48dp, Kang), top-aligned and clear of the
        // subtitle by a 12dp gap so "HabaoReader vX (Changelog)"
        // never runs under it, even on narrow screens.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.TOP);
        LinearLayout headerText = new LinearLayout(this);
        headerText.setOrientation(LinearLayout.VERTICAL);
        TextView title = label("哈寶寶閱讀器", 28);
        headerText.addView(title);
        // Version from PackageInfo, never hard-coded (v1.6 fix: the
        // library subtitle used to show a stale hard-coded version).
        // Small 更新紀錄 button right after the version (Kang):
        // opens the concise changelog page (assets/changelog.txt).
        LinearLayout subtitleRow = new LinearLayout(this);
        subtitleRow.setOrientation(LinearLayout.HORIZONTAL);
        subtitleRow.setGravity(Gravity.CENTER_VERTICAL);
        // Subtitle single line (Kang): "HabaoReader vX
        // (Changelog) (授權)"; both links are plain clickable
        // text — no underline, no button frame/background.
        // Touch area padded vertically only so the line never
        // wraps. At 320dp wide the text column is
        // 320 - 28 (root padding) - 60 (icon) - 12 (gap) = 220dp;
        // after layout the three pieces shrink together just
        // enough to fit the column (floor 10sp) instead of
        // running under the icon; wider screens keep 12.5sp.
        // Reading stats is NOT here (Kang): it lives in the
        // bottom function row as a full button.
        final TextView subtitle = label(
                "HabaoReader v" + appVersionName() + " ", 12.5f);
        subtitle.setSingleLine(true);
        subtitleRow.addView(subtitle);
        final TextView changelogLink = label("(Changelog)", 12.5f);
        changelogLink.setSingleLine(true);
        changelogLink.setPadding(dp(1), dp(10), dp(1), dp(10));
        changelogLink.setOnClickListener(v -> showChangelog());
        subtitleRow.addView(changelogLink);
        final TextView licenseLink = label(" (授權)", 12.5f);
        licenseLink.setSingleLine(true);
        licenseLink.setPadding(dp(1), dp(10), dp(1), dp(10));
        licenseLink.setOnClickListener(v -> showLicense());
        subtitleRow.addView(licenseLink);
        subtitleRow.post(() -> {
            int avail = subtitleRow.getWidth();
            if (avail <= 0) return;
            float total = subtitle.getPaint().measureText(
                    subtitle.getText().toString())
                    + changelogLink.getPaint().measureText(
                            changelogLink.getText().toString())
                    + licenseLink.getPaint().measureText(
                            licenseLink.getText().toString())
                    + dp(4);
            if (total > avail) {
                float size = Math.max(9.5f, 12.5f * avail / total);
                subtitle.setTextSize(size);
                changelogLink.setTextSize(size);
                licenseLink.setTextSize(size);
            }
        });
        headerText.addView(subtitleRow);
        header.addView(headerText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        ImageView headerIcon = new ImageView(this);
        headerIcon.setImageResource(R.drawable.habao_icon);
        headerIcon.setContentDescription("哈寶寶閱讀器圖標");
        headerIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(60), dp(60));
        iconLp.leftMargin = dp(12);
        header.addView(headerIcon, iconLp);
        root.addView(header);

        // v1.11: 開啟書籍/設定 moved to the fixed bottom bar with
        // 立即同步/關閉軟體 (Kang). Top keeps only title/version,
        // the one-line sync status (with folder name), the display
        // mode switch and the library itself.
        // One compact sync status line only (v1.10): all sync and
        // local-directory settings live on the settings page, so the
        // home screen is the library. Tap the line for details.
        TextView syncLine = label(compactSyncStatus(), 14);
        syncLine.setOnClickListener(v -> showSettingsPage());
        root.addView(syncLine);
        // New-version banner (only when GitHub's latest
        // release is actually newer than this install;
        // e.g. local 1.28 vs remote 1.27 shows nothing).
        if (UpdateCheck.isNewer(latestKnownVersion,
                appVersionName())) {
            TextView updateLine = label("有新版 "
                    + latestKnownVersion + "，查看更新", 15);
            updateLine.setTypeface(
                    android.graphics.Typeface.DEFAULT_BOLD);
            updateLine.setPadding(0, dp(10), 0, dp(10));
            updateLine.setOnClickListener(
                    v -> showUpdateDialog());
            root.addView(updateLine);
        }

        // Bookshelf tabs (Kang): 全部/書籍/漫畫, selected inverted
        // (black bg, white text), counts shown, choice persisted.
        // Manual long-press reclassification beats the automatic
        // format rule (BookFormats.shelfOf).
        List<BookStore.Book> allBooks = store.load();
        int bookCount = 0, comicCount = 0;
        for (BookStore.Book b : allBooks) {
            if (BookFormats.SHELF_COMIC.equals(
                    BookFormats.shelfOf(b.format, b.shelf, b.comicFolder)))
                comicCount++;
            else bookCount++;
        }
        String[] shelfNames = {"全部 " + allBooks.size(),
                "📚 書籍 " + bookCount, "🖼 漫畫 " + comicCount};
        Button[] shelfBtns = new Button[3];
        for (int i = 0; i < 3; i++) {
            final int shelfIdx = i;
            Button sb = bigButton(shelfNames[i]);
            // 書籍 139 must stay one line on phone widths
            // (emoji + label + count wrapped before).
            fitSingleLine(sb, 16);
            boolean selected = libraryShelf == i;
            sb.setBackgroundColor(selected ? Color.BLACK : Color.WHITE);
            sb.setTextColor(selected ? Color.WHITE : Color.BLACK);
            sb.setTypeface(selected
                    ? android.graphics.Typeface.DEFAULT_BOLD
                    : android.graphics.Typeface.DEFAULT);
            sb.setOnClickListener(v -> {
                if (libraryShelf == shelfIdx) return;
                libraryShelf = shelfIdx;
                librarySeriesKey = null;
                saveSettings();
                showLibrary();
            });
            shelfBtns[i] = sb;
        }
        root.addView(row(shelfBtns[0], shelfBtns[1], shelfBtns[2]));
        // Library search (600+ books): type a title / series
        // name, tap 搜尋; 清除 restores the full shelf. Applies
        // inside the current shelf tab.
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText searchInput = new EditText(this);
        searchInput.setHint("搜尋書名／系列名…");
        searchInput.setText(libraryQuery);
        searchInput.setSingleLine(true);
        searchInput.setTextSize(16);
        searchInput.setMinHeight(dp(48));
        searchInput.setImeOptions(
                android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        Runnable doLibrarySearch = () -> {
            libraryQuery = searchInput.getText().toString().trim();
            librarySeriesKey = null;
            showLibrary();
        };
        searchInput.setOnEditorActionListener((v, actionId, ev) -> {
            doLibrarySearch.run();
            return true;
        });
        Button searchBtn = bigButton("搜尋");
        searchBtn.setOnClickListener(v -> doLibrarySearch.run());
        Button clearSearchBtn = bigButton("清除");
        clearSearchBtn.setOnClickListener(v -> {
            libraryQuery = "";
            showLibrary();
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        searchRow.addView(searchBtn, new LinearLayout.LayoutParams(
                dp(84), LinearLayout.LayoutParams.WRAP_CONTENT));
        searchRow.addView(clearSearchBtn, new LinearLayout.LayoutParams(
                dp(84), LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(searchRow);
        if (!libraryQuery.isEmpty())
            root.addView(label("搜尋「" + libraryQuery
                    + "」的結果（點清除看全部）", 14));

        // Inside a series (second level) the heading names
        // the shelf; the series name itself is shown above
        // its books by the shelf builders.
        boolean inSeriesLevel = librarySeriesKey != null
                && (libraryShelf == 2 || bookSeriesEnabled);
        root.addView(label(inSeriesLevel
                ? (libraryShelf == 2 ? "漫畫"
                        : libraryShelf == 1 ? "書籍" : "全部")
                : LibrarySort.NAMES[librarySort], 20));
        // Display mode switch (v1.10): option buttons, ○/● convention.
        Button textModeBtn = bigButton("");
        Button coverModeBtn = bigButton("");
        styleOptionButton(textModeBtn, !libraryCoverMode, "純文字檢視");
        styleOptionButton(coverModeBtn, libraryCoverMode, "封面檢視");
        textModeBtn.setOnClickListener(v -> {
            if (!libraryCoverMode) return;
            libraryCoverMode = false;
            saveSettings();
            showLibrary();
        });
        coverModeBtn.setOnClickListener(v -> {
            if (libraryCoverMode) return;
            libraryCoverMode = true;
            saveSettings();
            showLibrary();
        });
        fitSingleLine(textModeBtn, 16);
        fitSingleLine(coverModeBtn, 16);
        root.addView(row(textModeBtn, coverModeBtn));
        // Sort dropdown (Kang): label + current choice on one
        // roomy button; tapping opens the four choices. The old
        // label + four option buttons on one row clipped text
        // (最近閱讀/加入時間) on phone-width screens. Choice is
        // persisted and shared by all shelves. Hidden inside
        // a series, which stays in episode/natural order.
        if (!inSeriesLevel) {
            Button sortBtn = bigButton("排序方式："
                    + LibrarySort.NAMES[librarySort] + "  ▾");
            sortBtn.setGravity(Gravity.LEFT
                    | Gravity.CENTER_VERTICAL);
            sortBtn.setPadding(dp(12), dp(4), dp(12), dp(4));
            sortBtn.setMinHeight(dp(44));
            fitSingleLine(sortBtn, 15);
            sortBtn.setOnClickListener(v ->
                    new AlertDialog.Builder(this)
                            .setTitle("排序方式")
                            .setSingleChoiceItems(LibrarySort.NAMES,
                                    librarySort, (d, which) -> {
                                        d.dismiss();
                                        if (librarySort == which)
                                            return;
                                        librarySort = which;
                                        saveSettings();
                                        showLibrary();
                                    })
                            .setNegativeButton("取消", null)
                            .show());
            LinearLayout.LayoutParams sortLp =
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
            sortLp.setMargins(dp(2), dp(2), dp(2), dp(2));
            root.addView(sortBtn, sortLp);
        }
        // Mark filter (v2.2): 全部/收藏/已讀完/未讀完 inside
        // the current shelf tab.
        {
            String[] markNames = {"全部", "★收藏", "已讀完",
                    "未讀完"};
            int[] markCounts = new int[4];
            for (BookStore.Book b : allBooks) {
                String sh = BookFormats.shelfOf(b.format,
                        b.shelf, b.comicFolder);
                if (libraryShelf == 1
                        && !BookFormats.SHELF_BOOK.equals(sh))
                    continue;
                if (libraryShelf == 2
                        && !BookFormats.SHELF_COMIC.equals(sh))
                    continue;
                markCounts[0]++;
                if (b.favorite) markCounts[1]++;
                if (b.finished) markCounts[2]++;
                else markCounts[3]++;
            }
            Button[] markBtns = new Button[4];
            for (int i = 0; i < 4; i++) {
                final int idx = i;
                Button mb = bigButton("");
                mb.setTextSize(14);
                mb.setMinHeight(dp(44));
                styleOptionButton(mb, libraryMarkFilter == i,
                        markNames[i] + " " + markCounts[i]);
                fitSingleLine(mb, 14);
                mb.setOnClickListener(v -> {
                    if (libraryMarkFilter == idx) return;
                    libraryMarkFilter = idx;
                    librarySeriesKey = null;
                    saveSettings();
                    showLibrary();
                });
                markBtns[i] = mb;
            }
            root.addView(row(markBtns[0], markBtns[1],
                    markBtns[2], markBtns[3]));
        }
        List<BookStore.Book> books = new ArrayList<>();
        for (BookStore.Book b : allBooks) {
            String shelf = BookFormats.shelfOf(b.format, b.shelf, b.comicFolder);
            if ((libraryShelf == 0
                    || (libraryShelf == 1
                    && BookFormats.SHELF_BOOK.equals(shelf))
                    || (libraryShelf == 2
                    && BookFormats.SHELF_COMIC.equals(shelf)))
                    && ReaderExtras.libraryMatches(b.title,
                            b.sourceFolder, libraryQuery)
                    && markFilterMatches(b))
                books.add(b);
        }
        LibrarySort.sortBooks(books, librarySort);
        libraryVisibleBooks = books;
        librarySelectedCount = 0;
        for (BookStore.Book b : allBooks)
            if (isBookSelected(b)) librarySelectedCount++;
        if (books.isEmpty()) {
            root.addView(label(allBooks.isEmpty()
                    ? "尚無書籍。點下方「開啟書籍」選一本書（EPUB/PDF/TXT/MOBI/FB2/DOCX/漫畫壓縮檔等）。"
                    : !libraryQuery.isEmpty()
                            ? "找不到符合「" + libraryQuery
                                    + "」的書，點上方「清除」看全部。"
                            : libraryMarkFilter == 1
                                    ? "這個書櫃還沒有收藏的書。長按書籍進入多選可標記收藏。"
                                    : libraryMarkFilter == 2
                                    ? "這個書櫃還沒有標記已讀完的書。長按書籍進入多選可標記。"
                                    : "這個書櫃目前沒有書。", 16));
        } else if (libraryShelf == 2) {
            buildComicShelf(root, books);
        } else if (bookSeriesEnabled) {
            // 書籍櫃, and 全部 (books as folder series, comics
            // keep their own series grouping — never merged
            // into a book series or shown twice).
            buildBookShelf(root, books, libraryShelf == 0);
        } else {
            buildLibraryItems(root, bookItems(books));
        }
        root.addView(label(librarySelectMode
                ? "多選模式：點按勾選／取消，系列整組勾選；下方可全選、移櫃或刪除所選。"
                : "小提示：閱讀時點按翻頁（區域可在設定調整）、點中央開設定，音量鍵也可翻頁。長按書籍或系列進入多選，可標記收藏／已讀完、批次刪除或移到書籍櫃／漫畫櫃（同步後其他裝置一併更新）。", 14));
        // Fixed bottom bar (v1.11, stats added Kang): five
        // actions in two rows — 開啟書籍/閱讀統計/設定 above,
        // 立即同步/關閉軟體 below — always reachable however
        // long the book list is. Buttons are single-line
        // auto-shrink so three-across never clips on narrow
        // phone/e-ink screens.
        // The library scroll area above simply shrinks by one row.
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(Color.WHITE);
        bottomBar.setPadding(dp(12), dp(6), dp(12), dp(10));
        if (librarySelectMode) {
            buildSelectBottomBar(bottomBar);
            LinearLayout feedbackStrip = new LinearLayout(this);
            feedbackStrip.setOrientation(LinearLayout.VERTICAL);
            feedbackStrip.setBackgroundColor(Color.WHITE);
            feedbackStrip.setPadding(dp(12), 0, dp(12), dp(2));
            addSyncFeedbackStrip(feedbackStrip);
            outer.addView(feedbackStrip, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            outer.addView(bottomBar, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            setContentView(outer);
            restoreLibraryScroll(scroll);
            scanAfterLibraryShown();
            return;
        }
        Button openBtn = headerButton("開啟書籍");
        openBtn.setOnClickListener(v -> pickBook());
        Button statsBtn = headerButton("閱讀統計");
        statsBtn.setOnClickListener(v -> showStats());
        Button settingsBtn = headerButton("設定");
        settingsBtn.setOnClickListener(v -> showSettingsPage());
        Button syncBtn = headerButton("立即同步");
        syncBtn.setOnClickListener(v -> runSyncUser());
        registerManualSyncButton(syncBtn);
        Button exitBtn = headerButton("關閉軟體");
        exitBtn.setOnClickListener(v -> exitApp());
        fitSingleLine(openBtn, 15);
        fitSingleLine(statsBtn, 15);
        fitSingleLine(settingsBtn, 15);
        fitSingleLine(syncBtn, 15);
        fitSingleLine(exitBtn, 15);
        LinearLayout bottomRow1 = new LinearLayout(this);
        bottomRow1.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow1.addView(openBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        statsLp.leftMargin = dp(8);
        bottomRow1.addView(statsBtn, statsLp);
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        settingsLp.leftMargin = dp(8);
        bottomRow1.addView(settingsBtn, settingsLp);
        LinearLayout bottomRow2 = new LinearLayout(this);
        bottomRow2.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow2.addView(syncBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        exitLp.leftMargin = dp(8);
        bottomRow2.addView(exitBtn, exitLp);
        bottomBar.addView(bottomRow1);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(6);
        bottomBar.addView(bottomRow2, row2Lp);
        // Sync feedback strip above the fixed bottom bar: visible while a
        // manual sync runs and after it finishes, wherever the list is
        // scrolled to.
        LinearLayout feedbackStrip = new LinearLayout(this);
        feedbackStrip.setOrientation(LinearLayout.VERTICAL);
        feedbackStrip.setBackgroundColor(Color.WHITE);
        feedbackStrip.setPadding(dp(12), 0, dp(12), dp(2));
        addSyncFeedbackStrip(feedbackStrip);
        outer.addView(feedbackStrip, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        outer.addView(bottomBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        setContentView(outer);
        restoreLibraryScroll(scroll);
        scanAfterLibraryShown();
    }

    private void restoreLibraryScroll(ScrollView scroll) {
        if (pendingLibraryScrollY < 0) return;
        final int y = pendingLibraryScrollY;
        pendingLibraryScrollY = -1;
        scroll.post(() -> scroll.scrollTo(0, y));
    }

    /** Rebuild the library keeping the scroll position (multi-
     *  select toggles must not jump back to the top). */
    private void refreshLibraryPreservingScroll() {
        if (libraryScroll != null)
            pendingLibraryScrollY = libraryScroll.getScrollY();
        showLibrary();
    }

    /** One library cell/row (book, series, or episode). */
    private static class LibraryItem {
        BookStore.Book coverBook;
        /** Books this item represents (1, or a whole series). */
        List<BookStore.Book> books = new ArrayList<>();
        String title;
        String meta;
        Runnable click;
        View.OnLongClickListener longClick;
    }

    private List<LibraryItem> bookItems(List<BookStore.Book> books) {
        SimpleDateFormat fmt = new SimpleDateFormat(
                "MM/dd HH:mm", Locale.TAIWAN);
        List<LibraryItem> items = new ArrayList<>();
        for (BookStore.Book b : books) {
            LibraryItem it = new LibraryItem();
            it.coverBook = b;
            it.books.add(b);
            it.title = b.title;
            String pct = String.format(Locale.TAIWAN, "%.0f%%",
                    b.percent() * 100);
            it.meta = BookFormats.label(b.format) + "・進度 " + pct
                    + (b.updatedAt > 0
                    ? "・" + fmt.format(new Date(b.updatedAt)) : "")
                    + SyncCore.cloudShelfSuffix(!b.uri.isEmpty(),
                            sync.isStreamingMode())
                    + marksSuffix(b);
            it.click = () -> openLibraryBook(b);
            it.longClick = v -> enterSelectMode(it);
            items.add(it);
        }
        return items;
    }

    private void buildLibraryItems(LinearLayout root,
                                   List<LibraryItem> items) {
        if (libraryCoverMode) {
            buildCoverGrid(root, items);
            return;
        }
        for (LibraryItem it : items) {
            boolean selected = librarySelectMode
                    && itemAllSelected(it);
            String text = (librarySelectMode
                    ? (selected ? "☑ " : "☐ ") : "")
                    + it.title + "\n" + it.meta;
            Button btn = bigButton(text);
            btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            if (selected) {
                btn.setTypeface(
                        android.graphics.Typeface.DEFAULT_BOLD);
                btn.setBackgroundColor(Color.rgb(217, 217, 217));
            }
            btn.setOnClickListener(v -> libraryItemClick(it));
            btn.setOnLongClickListener(
                    v -> libraryItemLongClick(it));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(4), 0, dp(4));
            root.addView(btn, lp);
        }
    }

    /** One series cell/row: tap enters the series, long-press
     *  multi-selects the whole series (existing behaviour). */
    private LibraryItem seriesItem(ComicSeries.Series s,
                                   BookStore.Book cover,
                                   String meta) {
        LibraryItem it = new LibraryItem();
        it.coverBook = cover;
        it.books.addAll(s.books);
        it.title = s.name;
        it.meta = meta;
        final String key = s.key;
        it.click = () -> {
            librarySeriesKey = key;
            showLibrary();
        };
        it.longClick = v -> enterSelectMode(it);
        return it;
    }

    /** Second level shared by comic and book series: back
     *  button, series name + count, then its books in series
     *  order. Returns true when a series is being browsed. */
    private boolean buildSeriesLevel(LinearLayout root,
            List<ComicSeries.Series> series) {
        if (librarySeriesKey == null) return false;
        ComicSeries.Series current = null;
        for (ComicSeries.Series s : series)
            if (s.key.equals(librarySeriesKey)) current = s;
        if (current == null) {
            // Series gone (deleted / filtered out): fall back
            // to the first level instead of a dead end.
            librarySeriesKey = null;
            return false;
        }
        Button back = bigButton("← 返回系列列表");
        back.setOnClickListener(v -> {
            librarySeriesKey = null;
            showLibrary();
        });
        root.addView(back);
        root.addView(label(current.name + "（共"
                + current.books.size()
                + (current.key.startsWith("book:") ? "本" : "集")
                + "）", 18));
        libraryVisibleBooks = current.books;
        buildLibraryItems(root, bookItems(current.books));
        return true;
    }

    /** Comic shelf, two levels (Kang): series first (grouped by
     *  ComicSeries, cover = first episode, 共N集), tap a series
     *  for its episodes in episode order; single-book series
     *  open directly. Long-press a series/episode to
     *  reclassify. Text/cover modes apply to both levels. */
    private void buildComicShelf(LinearLayout root,
                                 List<BookStore.Book> books) {
        List<ComicSeries.Series> series = ComicSeries.group(books);
        for (ComicSeries.Series s : series)
            s.key = "comic:" + s.key;
        // Series level follows the shelf sort; episodes inside
        // each series stay in episode order (group()).
        LibrarySort.sortSeries(series, librarySort);
        if (buildSeriesLevel(root, series)) return;
        List<LibraryItem> items = new ArrayList<>();
        for (ComicSeries.Series s : series) {
            if (s.books.size() == 1) {
                items.addAll(bookItems(s.books));
                continue;
            }
            items.add(seriesItem(s, s.coverBook(),
                    "共" + s.books.size() + "集"
                        + seriesMarksSuffix(s.books)));
        }
        buildLibraryItems(root, items);
    }

    /** Book shelf / 全部 with book series on (Kang): books
     *  from the same folder merge into one series cell
     *  (BookSeries, cover = most recently read book, 共N本),
     *  tap for the books in natural/episode order; a lone
     *  book shows as itself. On 全部, comics keep their own
     *  ComicSeries grouping beside the book series — a book
     *  and a comic are never merged into one series, and
     *  nothing is shown twice. Search already filtered the
     *  book list, so a series with one match shows that
     *  book directly. */
    private void buildBookShelf(LinearLayout root,
                                List<BookStore.Book> books,
                                boolean includeComics) {
        List<BookStore.Book> bookShelf = new ArrayList<>();
        List<BookStore.Book> comicShelf = new ArrayList<>();
        for (BookStore.Book b : books) {
            if (includeComics && BookFormats.SHELF_COMIC.equals(
                    BookFormats.shelfOf(b.format, b.shelf,
                            b.comicFolder)))
                comicShelf.add(b);
            else bookShelf.add(b);
        }
        List<ComicSeries.Series> series =
                new ArrayList<>(BookSeries.group(bookShelf));
        if (includeComics) {
            for (ComicSeries.Series s
                    : ComicSeries.group(comicShelf)) {
                s.key = "comic:" + s.key;
                series.add(s);
            }
        }
        // One sort across series and singles alike; inside a
        // series the order stays episode/natural (group()).
        LibrarySort.sortSeries(series, librarySort);
        if (buildSeriesLevel(root, series)) return;
        List<LibraryItem> items = new ArrayList<>();
        for (ComicSeries.Series s : series) {
            if (s.books.size() == 1) {
                items.addAll(bookItems(s.books));
                continue;
            }
            if (s.key.startsWith("book:")) {
                String meta = "共" + s.books.size() + "本"
                        + seriesMarksSuffix(s.books);
                BookStore.Book recent = BookSeries.recentBook(s);
                if (recent != null)
                    meta += "・最近一本 " + String.format(
                            Locale.TAIWAN, "%.0f%%",
                            recent.percent() * 100);
                items.add(seriesItem(s,
                        BookSeries.coverBook(s), meta));
            } else {
                items.add(seriesItem(s, s.coverBook(),
                        "共" + s.books.size() + "集"
                        + seriesMarksSuffix(s.books)));
            }
        }
        buildLibraryItems(root, items);
    }

    private void openLibraryBook(BookStore.Book b) {
        if (b.uri.isEmpty()) {
            downloadUndownloadedBook(b);
            return;
        }
        if (openCheckRunning) return;
        openCheckRunning = true;
        // Verify the recorded SAF document still exists before
        // entering the reader: a moved/renamed file or folder
        // (Kang's JOJO冒險野郎 record vs actual Comics/JOJO)
        // otherwise dies inside the reader with the provider's
        // English FileNotFound stack. A stale uri triggers a
        // rescan of the added paths to relocate the book by
        // hash, else file name, and update the record.
        new Thread(() -> {
            boolean readable = sync.isBookUriReadable(b.uri);
            boolean relocated = false;
            if (!readable) {
                runOnUiThread(() -> toast(
                        "檔案位置已變更，重新掃描找回中…"));
                relocated = sync.relocateStaleBook(b);
                if (relocated)
                    readable = sync.isBookUriReadable(b.uri);
            }
            final boolean ok = readable;
            final boolean moved = relocated;
            runOnUiThread(() -> {
                openCheckRunning = false;
                if (ok) {
                    if (moved) toast("已找回《" + b.title
                            + "》，位置已更新");
                    ensureHashThenOpen(b);
                } else {
                    new AlertDialog.Builder(this)
                            .setTitle("開啟失敗")
                            .setMessage(LocalDirs
                                    .missingBookMessage(b.title))
                            .setPositiveButton("去設定",
                                    (d, w) -> showSettingsPage())
                            .setNegativeButton("知道了", null)
                            .show();
                }
            });
        }).start();
    }


    /** Tap on a 未下載 (cloud-only) book = explicit download
     *  intent for THIS book. Comic-shelf books under
     *  漫畫完全不同步 are never downloaded by a normal sync, so
     *  say so and offer a one-book download instead of running
     *  a sync that reports 同步完成 while nothing arrives
     *  (Kang: MOBI in the book shelf stayed 未下載 — that one
     *  was not a comic misjudgement, MOBI defaults to the book
     *  shelf; the silent causes are a cloud record without a
     *  book file or a proven-bad cloud file skipped by sync).
     *  After syncing, verify this book really landed; if not,
     *  show the specific reason, never plain success. */
    private void downloadUndownloadedBook(BookStore.Book b) {
        if (sync.getFolderUri() == null) {
            runSyncUser();
            return;
        }
        int action = SyncCore.streamingOpenAction(false,
                sync.isStreamingMode(), b.format,
                sync.isComicNoSync(),
                SyncCore.isComicShelf(b.toRecord()));
        if (action == SyncCore.OPEN_SINGLE_DOWNLOAD_PROMPT) {
            new AlertDialog.Builder(this)
                    .setTitle("尚未下載")
                    .setMessage("《" + b.title + "》在漫畫櫃，"
                            + "而漫畫設定為「不同步」，"
                            + "一般同步不會下載它"
                            + (sync.isStreamingMode()
                            ? "，串流模式也不會抓它" : "")
                            + "。\n\n"
                            + "可以只下載這一本（不影響其他漫畫，"
                            + "也不會把進度寫回雲端）。")
                    .setPositiveButton("單本下載",
                            (d, w) -> downloadSingleExplicit(b, false))
                    .setNegativeButton("稍後", null)
                    .show();
            return;
        }
        if (action == SyncCore.OPEN_STREAM_UNSUPPORTED) {
            new AlertDialog.Builder(this)
                    .setTitle("串流模式不支援這個格式")
                    .setMessage("《" + b.title + "》"
                            + SyncCore.streamingUnsupportedReason(
                                    b.format)
                            + "\n\n單本下載後這本書會留在本機，"
                            + "其他雲端書仍維持串流模式。")
                    .setPositiveButton("單本下載",
                            (d, w) -> downloadSingleExplicit(b, false))
                    .setNegativeButton("稍後", null)
                    .show();
            return;
        }
        if (action == SyncCore.OPEN_FETCH_STREAM) {
            fetchStreamingExplicit(b, false);
            return;
        }
        toast("開始同步，下載這本書…");
        runManualSync(() -> {
            refreshLibraryOrSettings();
            BookStore.Book stored = findStoredBook(b);
            if (stored != null && !stored.uri.isEmpty()) {
                openLibraryBook(stored);
            } else {
                showDownloadFailure(b, lastSyncResult);
            }
        });
    }

    private BookStore.Book findStoredBook(BookStore.Book b) {
        for (BookStore.Book x : store.load())
            if (SyncCore.sameBook(x.toRecord(), b.toRecord()))
                return x;
        return null;
    }

    /** 明說未下載原因；雲端檔損壞時提供強制重新下載。 */
    private void showDownloadFailure(BookStore.Book b,
                                     SyncManager.Result result) {
        String reason = null;
        if (result != null)
            for (String f : result.downloadFailures)
                if (f.startsWith("《" + b.title + "》")) {
                    reason = f;
                    break;
                }
        if (reason == null)
            reason = "《" + b.title + "》同步後仍未下載，"
                    + "原因未明（詳情見設定同步區），請再試一次";
        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
                .setTitle("尚未下載")
                .setMessage(reason)
                .setNegativeButton("知道了", null);
        if (reason.contains("雲端檔損壞"))
            dlg.setPositiveButton("強制重新下載",
                    (d, w) -> downloadSingleExplicit(b, true));
        dlg.show();
    }

    private void downloadSingleExplicit(BookStore.Book b, boolean force) {
        if (manualSyncRunning) {
            SyncOperation.Info info = currentSyncHandle == null
                    ? null : currentSyncHandle.info();
            toast("同步仍在進行（"
                    + (info == null ? "處理中" : info.step)
                    + "），請等它結束或按「取消同步」後再下載這本書");
            return;
        }
        startSyncOperation("單本下載",
                (handle, progress) -> sync.downloadSingleBook(
                        handle, b, force, progress),
                result -> {
                    refreshLibraryOrSettings();
                    BookStore.Book stored = findStoredBook(b);
                    if (result.ok && stored != null
                            && !stored.uri.isEmpty()) {
                        openLibraryBook(stored);
                    } else if (!result.ok && !result.cancelled) {
                        // User cancel: no failure dialog. Timeout /
                        // busy / corrupt: show the exact reason.
                        showDownloadFailure(b, result);
                    }
                });
    }

    /** 串流模式 tap: fetch just this book to cache, then open
     *  it from there. The stored record keeps no uri; progress
     *  saves during reading strip the cache uri (BookStore),
     *  and closing the book deletes the cache copy. */
    private void fetchStreamingExplicit(BookStore.Book b,
                                        boolean force) {
        if (manualSyncRunning) {
            SyncOperation.Info info = currentSyncHandle == null
                    ? null : currentSyncHandle.info();
            toast("同步仍在進行（"
                    + (info == null ? "處理中" : info.step)
                    + "），請等它結束或按「取消同步」後再點這本書");
            return;
        }
        toast("抓取《" + b.title + "》到暫存…");
        startSyncOperation("串流抓取",
                (handle, progress) -> sync.fetchStreamingBook(
                        handle, b, force, progress),
                result -> {
                    if (result.ok
                            && !result.streamingCacheUri.isEmpty()) {
                        BookStore.Book stored = findStoredBook(b);
                        openStreamingBook(
                                stored != null ? stored : b,
                                result.streamingCacheUri,
                                result.streamingHash);
                    } else if (!result.ok && !result.cancelled) {
                        showStreamingFailure(b, result);
                    }
                });
    }

    /** 明說串流抓取失敗原因；雲端檔損壞時提供強制重新抓取，
     *  其他失敗可改單本下載（書會留在本機）。 */
    private void showStreamingFailure(BookStore.Book b,
            SyncManager.Result result) {
        String reason = null;
        if (result != null)
            for (String f : result.downloadFailures)
                if (f.startsWith("《" + b.title + "》")) {
                    reason = f;
                    break;
                }
        if (reason == null)
            reason = "《" + b.title + "》抓取失敗，"
                    + "原因未明（詳情見設定同步區），請再試一次";
        AlertDialog.Builder dlg = new AlertDialog.Builder(this)
                .setTitle("無法串流開啟")
                .setMessage(reason)
                .setNegativeButton("知道了", null);
        if (reason.contains("雲端檔損壞"))
            dlg.setPositiveButton("強制重新抓取",
                    (d, w) -> fetchStreamingExplicit(b, true));
        else if (!reason.contains("沒有書檔"))
            dlg.setPositiveButton("改單本下載",
                    (d, w) -> downloadSingleExplicit(b, false));
        dlg.show();
    }

    /** Open a fetched streaming book: reading copy with the
     *  cache uri, session fields set so close/switch/exit
     *  deletes the cache copy. The stored record is untouched
     *  (still a cloud book with no local file). */
    private void openStreamingBook(BookStore.Book stored,
            String cacheUri, String hash) {
        BookStore.Book reading = BookStore.Book.fromRecord(
                stored.toRecord(), cacheUri);
        reading.addedAt = stored.addedAt;
        if (!hash.isEmpty() && reading.hash.isEmpty()) {
            SyncCore.Record r = reading.toRecord();
            SyncCore.applyHash(r, hash);
            reading.applyRecord(r);
            reading.uri = cacheUri;
        }
        // Previous streamed book (next-episode flow): its
        // cache file was already replaced by this fetch, but
        // its extraction caches and session still need the
        // normal close-out before the new session starts.
        if (streamingSessionBook != null) {
            flushStats();
            saveProgress();
            String keep = null;
            try {
                keep = new File(Uri.parse(cacheUri).getPath())
                        .getName();
            } catch (Exception ignored) {}
            clearStreamingSession(keep);
        }
        streamingSessionBook = reading;
        try {
            streamingCacheFile = new File(
                    Uri.parse(cacheUri).getPath());
        } catch (Exception e) {
            streamingCacheFile = null;
        }
        openBook(reading);
    }

    /** Delete the streaming session's cache copy and its
     *  extraction caches (extracted text / comic pages / PDF
     *  figures — regenerable, and keeping them would defeat
     *  the space saving). Caller must have saved progress
     *  first and must not be about to keep reading this book.
     *  Safe to call when no session is active. */
    private void clearStreamingSession() {
        clearStreamingSession(null);
    }

    /** keepCacheName: a just-fetched next book's cache file
     *  that must survive clearing the previous session. */
    private void clearStreamingSession(String keepCacheName) {
        BookStore.Book book = streamingSessionBook;
        File cache = streamingCacheFile;
        streamingSessionBook = null;
        streamingCacheFile = null;
        if (book == null && cache == null) return;
        closePdfRenderer();
        if (cache != null
                && !cache.getName().equals(keepCacheName))
            cache.delete();
        sync.clearStreamingCache(keepCacheName);
        if (book != null) clearExtractionCaches(book);
    }

    /** Regenerable per-book extraction caches in the cache
     *  dir. The TOC cache is tiny and kept (reopening the
     *  same streamed book then skips TOC parsing). */
    private void clearExtractionCaches(BookStore.Book book) {
        deleteRecursive(comicCacheDir(book));
        deleteRecursive(pdfImageDir(book));
        for (String suffix : new String[]{"-epub.txt",
                "-text-v1.txt"})
            new File(getCacheDir(), book.id + suffix).delete();
        clearPdfCaches(book);
    }

    /** Startup sweep: extraction caches of cloud-only books
     *  are streaming leftovers (or from a since-removed local
     *  copy); they are regenerable and only waste space.
     *  Background thread only. */
    private void clearStaleStreamingExtractionCaches() {
        try {
            for (BookStore.Book b : store.load()) {
                // A book opened meanwhile owns its caches now.
                if (streamingSessionBook != null) return;
                if (b.uri.isEmpty()) clearExtractionCaches(b);
            }
        } catch (Exception ignored) {}
    }

    // ---------- library multi-select (Kang) ----------
    // Long-press a book or a whole series to enter; tap toggles
    // the tick (series = all its episodes); the fixed bottom
    // bar shows 已選 N 本 with 全選 / 取消 / 移櫃 / 刪除所選.
    // Batch delete writes one tombstone per book, so the next
    // sync deletes the cloud files + progress and other
    // devices remove them too (same semantics as the old
    // single-book long-press delete). Original-library files
    // are never deleted; manual re-open revives a book.

    private boolean markFilterMatches(BookStore.Book b) {
        switch (libraryMarkFilter) {
            case 1: return b.favorite;
            case 2: return b.finished;
            case 3: return !b.finished;
            default: return true;
        }
    }

    private static String marksSuffix(BookStore.Book b) {
        String s = "";
        if (b.favorite) s += "・★收藏";
        if (b.finished) s += "・已讀完";
        return s;
    }

    private static String seriesMarksSuffix(
            List<BookStore.Book> books) {
        int fav = 0, fin = 0;
        for (BookStore.Book b : books) {
            if (b.favorite) fav++;
            if (b.finished) fin++;
        }
        String s = "";
        if (fav > 0) s += "・★收藏 " + fav + " 本";
        if (fin > 0) s += "・已讀完 " + fin + " 本";
        return s;
    }

    /** Set/clear 讀完 or 收藏 on books (null = leave that
     *  flag). Stamps marksUpdatedAt so the change wins the
     *  sync merge; progress is untouched. */
    private void setBookMarks(List<BookStore.Book> targets,
            Boolean finished, Boolean favorite) {
        if (targets.isEmpty()) {
            toast("尚未勾選任何書");
            return;
        }
        List<BookStore.Book> list = store.load();
        long now = System.currentTimeMillis();
        int changed = 0;
        for (BookStore.Book x : list) {
            for (BookStore.Book b : targets) {
                if (SyncCore.sameBook(b.toRecord(),
                        x.toRecord())) {
                    if (finished != null) x.finished = finished;
                    if (favorite != null) x.favorite = favorite;
                    x.marksUpdatedAt = now;
                    changed++;
                    break;
                }
            }
        }
        store.save(list);
        if (currentBook != null) {
            for (BookStore.Book x : list)
                if (SyncCore.sameBook(currentBook.toRecord(),
                        x.toRecord())) {
                    currentBook.finished = x.finished;
                    currentBook.favorite = x.favorite;
                    currentBook.marksUpdatedAt =
                            x.marksUpdatedAt;
                    break;
                }
        }
        boolean allExcludedComics = sync.isComicNoSync()
                && !targets.isEmpty();
        if (allExcludedComics)
            for (BookStore.Book b : targets)
                if (!SyncCore.isComicShelf(b.toRecord()))
                    allExcludedComics = false;
        toast("已更新 " + changed + " 本的標記"
                + (allExcludedComics
                        ? "（漫畫不同步，標記只留在這台）"
                        : sync.getFolderUri() != null
                                ? "，同步後其他裝置一併更新"
                                : ""));
        if (!allExcludedComics
                && sync.getFolderUri() != null)
            runSync(() -> {
                if (!inReader) refreshLibraryOrSettings();
            });
    }

    private List<String> selectionKeys(BookStore.Book b) {
        List<String> keys = new ArrayList<>();
        if (!b.hash.isEmpty()) keys.add("h:" + b.hash);
        if (!b.id.isEmpty()) keys.add("i:" + b.id);
        String legacy = !b.legacyId.isEmpty() ? b.legacyId
                : BookStore.makeId(b.title, b.size);
        keys.add("l:" + legacy);
        return keys;
    }

    private boolean isBookSelected(BookStore.Book b) {
        for (String k : selectionKeys(b))
            if (selectedBookKeys.contains(k)) return true;
        return false;
    }

    private void setBookSelected(BookStore.Book b, boolean on) {
        if (on) selectedBookKeys.addAll(selectionKeys(b));
        else selectedBookKeys.removeAll(selectionKeys(b));
    }

    private boolean itemAllSelected(LibraryItem it) {
        if (it.books.isEmpty()) return false;
        for (BookStore.Book b : it.books)
            if (!isBookSelected(b)) return false;
        return true;
    }

    private void libraryItemClick(LibraryItem it) {
        if (!librarySelectMode) {
            it.click.run();
            return;
        }
        boolean on = !itemAllSelected(it);
        for (BookStore.Book b : it.books) setBookSelected(b, on);
        refreshLibraryPreservingScroll();
    }

    private boolean libraryItemLongClick(LibraryItem it) {
        if (librarySelectMode) {
            libraryItemClick(it);
            return true;
        }
        return enterSelectMode(it);
    }

    private boolean enterSelectMode(LibraryItem it) {
        librarySelectMode = true;
        for (BookStore.Book b : it.books) setBookSelected(b, true);
        refreshLibraryPreservingScroll();
        return true;
    }

    private void exitSelectMode() {
        librarySelectMode = false;
        selectedBookKeys.clear();
        refreshLibraryPreservingScroll();
    }

    private List<BookStore.Book> selectedBooks() {
        List<BookStore.Book> out = new ArrayList<>();
        for (BookStore.Book b : store.load())
            if (isBookSelected(b)) out.add(b);
        return out;
    }

    private void buildSelectBottomBar(LinearLayout bar) {
        boolean allVisible = !libraryVisibleBooks.isEmpty();
        for (BookStore.Book b : libraryVisibleBooks)
            if (!isBookSelected(b)) { allVisible = false; break; }
        Button countBtn = headerButton(
                "已選 " + librarySelectedCount + " 本");
        countBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        countBtn.setEnabled(false);
        countBtn.setTextColor(Color.BLACK);
        Button allBtn = headerButton(allVisible ? "取消全選" : "全選");
        final boolean selectAll = !allVisible;
        allBtn.setOnClickListener(v -> {
            for (BookStore.Book b : libraryVisibleBooks)
                setBookSelected(b, selectAll);
            refreshLibraryPreservingScroll();
        });
        bar.addView(row(countBtn, allBtn));
        Button toBookBtn = headerButton("移到書籍櫃");
        toBookBtn.setOnClickListener(v ->
                moveSelectedToShelf(BookFormats.SHELF_BOOK));
        Button toComicBtn = headerButton("移到漫畫櫃");
        toComicBtn.setOnClickListener(v ->
                moveSelectedToShelf(BookFormats.SHELF_COMIC));
        LinearLayout moveRow = row(toBookBtn, toComicBtn);
        LinearLayout.LayoutParams moveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        moveLp.topMargin = dp(6);
        bar.addView(moveRow, moveLp);
        // Mark selected books 收藏 / 已讀完 (v2.2); tapping
        // again clears when every selected book has the mark.
        List<BookStore.Book> selForMarks = selectedBooks();
        boolean allFav = !selForMarks.isEmpty();
        boolean allFin = !selForMarks.isEmpty();
        for (BookStore.Book b : selForMarks) {
            if (!b.favorite) allFav = false;
            if (!b.finished) allFin = false;
        }
        Button favBtn = headerButton(
                allFav ? "取消收藏" : "標記收藏");
        final boolean toFav = !allFav;
        favBtn.setOnClickListener(v -> {
            setBookMarks(selectedBooks(), null, toFav);
            refreshLibraryPreservingScroll();
        });
        Button finBtn = headerButton(
                allFin ? "取消已讀完" : "標記已讀完");
        final boolean toFin = !allFin;
        finBtn.setOnClickListener(v -> {
            setBookMarks(selectedBooks(), toFin, null);
            refreshLibraryPreservingScroll();
        });
        LinearLayout marksRow = row(favBtn, finBtn);
        LinearLayout.LayoutParams marksLp =
                new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        marksLp.topMargin = dp(6);
        bar.addView(marksRow, marksLp);
        Button cancelBtn = headerButton("取消");
        cancelBtn.setOnClickListener(v -> exitSelectMode());
        Button deleteBtn = headerButton(
                "刪除所選（" + librarySelectedCount + "）");
        deleteBtn.setBackgroundColor(Color.BLACK);
        deleteBtn.setTextColor(Color.WHITE);
        deleteBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        deleteBtn.setOnClickListener(v -> confirmDeleteSelected());
        LinearLayout actionRow = row(cancelBtn, deleteBtn);
        LinearLayout.LayoutParams actionLp =
                new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = dp(6);
        bar.addView(actionRow, actionLp);
    }

    private void moveSelectedToShelf(String shelf) {
        List<BookStore.Book> selected = selectedBooks();
        if (selected.isEmpty()) {
            toast("尚未勾選任何書");
            return;
        }
        List<BookStore.Book> list = store.load();
        long now = System.currentTimeMillis();
        int moved = 0;
        for (BookStore.Book x : list) {
            for (BookStore.Book b : selected) {
                if (SyncCore.sameBook(b.toRecord(), x.toRecord())) {
                    x.shelf = shelf;
                    x.shelfUpdatedAt = now;
                    moved++;
                    break;
                }
            }
        }
        store.save(list);
        librarySelectMode = false;
        selectedBookKeys.clear();
        toast("已將 " + moved + " 本移到"
                + (BookFormats.SHELF_COMIC.equals(shelf)
                ? "漫畫櫃" : "書籍櫃")
                + (sync.isComicNoSync()
                        && BookFormats.SHELF_COMIC.equals(shelf)
                        ? "（漫畫設定為不同步，不會同步到其他裝置）"
                        : "，同步後其他裝置一併更新"));
        showLibrary();
        if (sync.getFolderUri() != null)
            runSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
    }

    private void confirmDeleteSelected() {
        List<BookStore.Book> selected = selectedBooks();
        if (selected.isEmpty()) {
            toast("尚未勾選任何書");
            return;
        }
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(5, selected.size()); i++)
            names.append("・《").append(selected.get(i).title)
                    .append("》\n");
        if (selected.size() > 5)
            names.append("…等共 ").append(selected.size())
                    .append(" 本\n");
        boolean comicNoSync = sync.isComicNoSync();
        boolean anyComic = false, anyBook = false;
        for (BookStore.Book b : selected) {
            if (BookFormats.SHELF_COMIC.equals(
                    BookFormats.shelfOf(b.format, b.shelf, b.comicFolder)))
                anyComic = true;
            else anyBook = true;
        }
        String deleteSyncNote = comicNoSync && anyComic && !anyBook
                ? "・漫畫設定為不同步：這次刪除不會傳到雲端"
                + "或其他裝置，雲端舊漫畫保留\n"
                : comicNoSync && anyComic
                ? "・書籍櫃的書同步時雲端一併刪除；漫畫完全"
                + "不同步開啟中，漫畫的刪除不會傳到雲端\n"
                : "・按下同步時，雲端空間的書檔與進度一併刪除\n"
                + "・其他裝置同步後也會移除這些書\n";
        new AlertDialog.Builder(this)
                .setTitle("刪除所選 " + selected.size() + " 本？")
                .setMessage(names
                        + "\n刪除後：\n"
                        + "・這台裝置的書庫與閱讀進度移除\n"
                        + deleteSyncNote + "\n"
                        + "原始書庫目錄裡的實體檔案不會被刪除，"
                        + "但不會再自動掃描進書庫；"
                        + "之後手動重新開啟可以恢復。")
                .setPositiveButton("刪除",
                        (d, w) -> deleteSelectedConfirmed(selected))
                .setNegativeButton("取消", null)
                .show();
    }

    private void deleteSelectedConfirmed(
            List<BookStore.Book> selected) {
        toast("刪除中…");
        new Thread(() -> {
            // Fill in content hashes first so each tombstone
            // identifies its book on every device.
            for (BookStore.Book b : selected) {
                if (!b.hash.isEmpty() || b.uri.isEmpty()) continue;
                try (InputStream is = openBookStream(b.uri)) {
                    String hash = SyncCore.sha256Hex(is);
                    SyncCore.Record r = b.toRecord();
                    SyncCore.applyHash(r, hash);
                    String uri = b.uri;
                    String folder = b.sourceFolder;
                    b.applyRecord(r);
                    b.uri = uri;
                    if (b.sourceFolder.isEmpty())
                        b.sourceFolder = folder;
                } catch (Exception ignored) {}
            }
            runOnUiThread(() -> applyBatchDeletion(selected));
        }).start();
    }

    private void applyBatchDeletion(List<BookStore.Book> selected) {
        long now = System.currentTimeMillis();
        List<SyncCore.Tombstone> tombs = new ArrayList<>();
        for (BookStore.Book b : selected)
            tombs.add(SyncCore.Tombstone.fromRecord(b.toRecord(), now));
        store.addTombstones(tombs);
        List<BookStore.Book> list = store.load();
        list.removeIf(x -> {
            for (BookStore.Book b : selected)
                if (SyncCore.sameBook(b.toRecord(), x.toRecord()))
                    return true;
            return false;
        });
        store.save(list);
        librarySelectMode = false;
        selectedBookKeys.clear();
        librarySeriesKey = null;
        toast(sync.isComicNoSync()
                ? "已刪除 " + selected.size()
                + " 本（漫畫設定為不同步，漫畫的刪除"
                + "不會傳到雲端或其他裝置）"
                : "已刪除 " + selected.size()
                + " 本；按下同步後雲端書檔與進度一併刪除，"
                + "其他裝置同步後也會移除");
        showLibrary();
    }

    // ---------- library cover view (v1.10) ----------
    // Grid of cover thumbnails + title (max 2 lines) + meta.
    // Thumbnails are cached in app-internal storage keyed by content
    // hash (CoverExtractor.cacheKey) — never written into the
    // read-only original library directory. Books without an
    // embedded cover get a drawn text cover.

    /** State of one cover-grid build (ShelfGridBatch). Rows
     *  are containers added up front at placeholder height,
     *  so the shelf's total height, scrollbar and a restored
     *  scroll position are right from the first frame; only
     *  visible rows plus one preloaded screen get real cells
     *  (and queued covers), scrolling builds the rest on
     *  demand. A shelf rebuild replaces the state, and stale
     *  posted slices check identity and do nothing. */
    private class CoverGridState {
        List<LibraryItem> items;
        LinearLayout grid;
        final List<LinearLayout> rows = new ArrayList<>();
        boolean[] built;
        int cols;
        int rowHeightPx;
        ShelfGridBatch.Profile profile;
        int batchCells;
        boolean ensureScheduled;
    }

    private void buildCoverGrid(LinearLayout root,
                                List<LibraryItem> items) {
        coverGeneration++; // stale queued covers skip instantly
        android.util.DisplayMetrics metrics =
                getResources().getDisplayMetrics();
        float widthDp = metrics.widthPixels / metrics.density;
        int cols = Math.max(2, Math.min(6, (int) (widthDp / 140)));
        // Device profile by make/model only (Pubook/Boox
        // e-ink small batches, tablet big batches, anything
        // else middle + measured fine-tuning). Refresh rate
        // is not a signal: ordinary 60 Hz phones/tablets must
        // not be treated as e-ink (Kang).
        ShelfGridBatch.Profile profile = ShelfGridBatch.profileFor(
                android.os.Build.MANUFACTURER,
                android.os.Build.BRAND,
                android.os.Build.MODEL,
                android.os.Build.DEVICE,
                android.os.Build.PRODUCT,
                getResources().getConfiguration()
                        .smallestScreenWidthDp);
        CoverGridState state = new CoverGridState();
        state.items = items;
        state.cols = cols;
        state.profile = profile;
        state.batchCells = profile.batchCells;
        float fontScale = metrics.density > 0
                ? metrics.scaledDensity / metrics.density : 1f;
        state.rowHeightPx = dp(ShelfGridBatch.estRowHeightDp(
                librarySelectMode, fontScale));
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        state.grid = grid;
        root.addView(grid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        int totalRows = ShelfGridBatch.totalRows(
                items.size(), cols);
        state.built = new boolean[totalRows];
        for (int r = 0; r < totalRows; r++) {
            LinearLayout gridRow = new LinearLayout(this);
            gridRow.setOrientation(LinearLayout.HORIZONTAL);
            grid.addView(gridRow, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    state.rowHeightPx));
            state.rows.add(gridRow);
        }
        coverGridState = state;
        // First frame: visible rows + preloaded screen,
        // capped per profile so entering a several-hundred-
        // book shelf stays fast on e-ink; posted slices and
        // scrolling build the rest. Display height overstates
        // the viewport (header/bottom bar), which only adds
        // a little extra preload, still under the cap.
        int visibleEst = ShelfGridBatch.visibleRows(
                metrics.heightPixels, state.rowHeightPx);
        int initRows = ShelfGridBatch.initialRows(visibleEst,
                visibleEst * profile.preloadScreens, cols,
                profile.kind, items.size());
        long t0 = System.nanoTime();
        int initCells = 0;
        for (int r = 0; r < initRows; r++) {
            buildCoverRow(state, r);
            initCells += ShelfGridBatch.cellsInRow(
                    r, items.size(), cols);
        }
        if (initCells > 0) {
            // Seed the adaptive batch size from how long the
            // first build actually took on this device.
            long elapsedMs = (System.nanoTime() - t0)
                    / 1000000L;
            long perBatchMs = elapsedMs * state.batchCells
                    / initCells;
            state.batchCells = ShelfGridBatch.adjustBatchCells(
                    state.batchCells, perBatchMs, profile);
        }
        if (libraryScroll != null)
            libraryScroll.setOnScrollChangeListener(
                    (v, sx, sy, osx, osy) ->
                            scheduleCoverRows(state));
        // After layout (and any scroll restore): fill the
        // visible + preload range wherever it landed. This
        // also covers a deep restored position (multi-select
        // toggle), whose rows are built on demand instead of
        // rebuilding every cell above them.
        grid.post(() -> scheduleCoverRows(state));
    }

    /** Queue one ensure pass on the next frame; scroll
     *  events during a fling coalesce into a single pass. */
    private void scheduleCoverRows(CoverGridState state) {
        if (state != coverGridState || state.ensureScheduled)
            return;
        state.ensureScheduled = true;
        state.grid.post(() -> {
            state.ensureScheduled = false;
            ensureCoverRows(state);
        });
    }

    /** Build the missing rows in the visible + preload
     *  range, at most one batch slice; if more are missing
     *  (fast fling, jump to the bottom), the next slice is
     *  posted so titles appear progressively without a long
     *  frame. Rows outside the range stay placeholders and
     *  their covers are never queued. */
    private void ensureCoverRows(CoverGridState state) {
        if (state != coverGridState || libraryScroll == null
                || !state.grid.isAttachedToWindow())
            return;
        int viewportH = libraryScroll.getHeight();
        if (viewportH <= 0) return;
        int gridTop = state.grid.getTop();
        if (state.grid.getParent() instanceof View)
            gridTop += ((View) state.grid.getParent()).getTop();
        int totalRows = state.rows.size();
        int[] visible = ShelfGridBatch.visibleRowRange(
                libraryScroll.getScrollY(), viewportH, gridTop,
                state.rowHeightPx, totalRows);
        if (visible[1] < visible[0]) return;
        int preloadRows = ShelfGridBatch.visibleRows(
                viewportH, state.rowHeightPx)
                * state.profile.preloadScreens;
        int[] range = ShelfGridBatch.buildRange(
                visible[0], visible[1], preloadRows, totalRows);
        // Priority: visible rows first, then the preload
        // below, then the preload above.
        List<Integer> missing = new ArrayList<>();
        for (int r = visible[0]; r <= range[1]; r++)
            if (!state.built[r]) missing.add(r);
        for (int r = range[0]; r < visible[0]; r++)
            if (!state.built[r]) missing.add(r);
        if (missing.isEmpty()) return;
        long t0 = System.nanoTime();
        int builtCells = 0;
        int done = 0;
        for (int r : missing) {
            int cells = ShelfGridBatch.cellsInRow(
                    r, state.items.size(), state.cols);
            // Always build at least one row per slice, even
            // if a row alone exceeds the batch budget.
            if (builtCells > 0
                    && builtCells + cells > state.batchCells)
                break;
            buildCoverRow(state, r);
            builtCells += cells;
            done++;
        }
        long elapsedMs = (System.nanoTime() - t0) / 1000000L;
        state.batchCells = ShelfGridBatch.adjustBatchCells(
                state.batchCells, elapsedMs, state.profile);
        // More missing in range: next slice next frame. Range
        // done: one re-check, because built rows' real
        // heights may have shifted the range by a row; that
        // pass either builds the extra row or finds nothing
        // and stops, so this cannot loop.
        if (done < missing.size() || builtCells > 0)
            scheduleCoverRows(state);
    }

    /** Fill one placeholder row with its cells (exactly the
     *  cells the old build-everything grid made, in the same
     *  order, each capturing its own item for tap/long-press)
     *  and let the row take its real height. */
    private void buildCoverRow(CoverGridState state, int row) {
        if (state.built[row]) return;
        state.built[row] = true;
        LinearLayout gridRow = state.rows.get(row);
        int start = row * state.cols;
        int end = Math.min(state.items.size(),
                start + state.cols);
        for (int i = start; i < end; i++) {
            LinearLayout.LayoutParams lp =
                    new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams
                                    .WRAP_CONTENT, 1f);
            lp.setMargins(dp(2), dp(2), dp(2), dp(2));
            gridRow.addView(
                    buildCoverCell(state.items.get(i)), lp);
        }
        for (int i = end - start; i < state.cols; i++) {
            View spacer = new View(this);
            gridRow.addView(spacer, new LinearLayout.LayoutParams(
                    0, 1, 1f));
        }
        LinearLayout.LayoutParams rowLp =
                (LinearLayout.LayoutParams)
                        gridRow.getLayoutParams();
        rowLp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
        gridRow.setLayoutParams(rowLp);
    }

    private LinearLayout buildCoverCell(LibraryItem item) {
        BookStore.Book b = item.coverBook;
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(dp(4), dp(4), dp(4), dp(4));
        boolean selected = librarySelectMode
                && itemAllSelected(item);
        if (selected)
            cell.setBackgroundColor(Color.rgb(217, 217, 217));
        if (librarySelectMode) {
            TextView check = label(selected ? "☑" : "☐", 18);
            check.setGravity(Gravity.START);
            if (selected) check.setTypeface(
                    android.graphics.Typeface.DEFAULT_BOLD);
            cell.addView(check);
        }
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // Some tablets render RGB_565 bitmaps blank under
        // hardware acceleration; software layer fixes it
        // without giving up the halved cover memory.
        cover.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        android.graphics.drawable.GradientDrawable border =
                new android.graphics.drawable.GradientDrawable();
        border.setColor(Color.WHITE);
        border.setStroke(dp(1), Color.BLACK);
        cover.setBackground(border);
        cover.setContentDescription(item.title);
        cell.addView(cover, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(180)));
        // Title/meta are the placeholder while the cover
        // loads: the book is identifiable (and tappable)
        // before its cover arrives.
        TextView title = label(item.title, 14);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER);
        cell.addView(title);
        TextView meta = label(item.meta, 13);
        meta.setGravity(Gravity.CENTER);
        cell.addView(meta);
        cell.setOnClickListener(v -> libraryItemClick(item));
        cell.setOnLongClickListener(
                v -> libraryItemLongClick(item));
        loadCoverAsync(b, cover);
        return cell;
    }

    private File coverCacheDir() {
        File dir = new File(getFilesDir(), "covers");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void loadCoverAsync(BookStore.Book b, ImageView view) {
        String key = CoverExtractor.cacheKey(b.hash, b.title, b.size,
                b.format);
        view.setTag(key);
        // Shared placeholder first: generating a unique text-cover
        // bitmap per cell (300x420 ARGB = ~0.5 MB each) for a
        // several-hundred-book shelf retains hundreds of MB in
        // the ImageViews and OOM-crashes e-ink devices. The drawn
        // text cover is only made when a book has no real cover.
        if (coverPlaceholder == null) {
            coverPlaceholder = Bitmap.createBitmap(180, 252,
                    Bitmap.Config.RGB_565);
            coverPlaceholder.eraseColor(Color.WHITE);
            android.graphics.Canvas pc =
                    new android.graphics.Canvas(coverPlaceholder);
            android.graphics.Paint pp = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            pp.setColor(Color.rgb(128, 128, 128));
            pp.setStyle(android.graphics.Paint.Style.STROKE);
            pp.setStrokeWidth(3);
            pc.drawRect(5, 5, 175, 247, pp);
            pp.setStyle(android.graphics.Paint.Style.FILL);
            pp.setTextAlign(android.graphics.Paint.Align.CENTER);
            pp.setTextSize(28);
            pc.drawText("載入中", 90, 135, pp);
        }
        view.setImageBitmap(coverPlaceholder);
        if (safeMode) return; // safe startup: no cover loading
        if (b.uri.isEmpty()) {
            // Cloud-only book (未下載 / 串流模式雲端書): never
            // fetch the book just for a cover. An already-cached
            // cover thumbnail (from when it was downloaded) may
            // be shown; otherwise the text placeholder stands.
            File cachedCover = new File(coverCacheDir(),
                    key + ".jpg");
            if (!cachedCover.isFile()) {
                view.setImageBitmap(textCoverBitmap(b));
                return;
            }
            final int gen0 = coverGeneration;
            coverExecutor.execute(() -> {
                if (gen0 != coverGeneration) return;
                if (!key.equals(view.getTag())) return;
                Bitmap bmp = null;
                try {
                    bmp = decodeSampled(cachedCover, 240);
                } catch (OutOfMemoryError oom) {
                    bmp = null;
                }
                final Bitmap result = bmp != null ? bmp
                        : textCoverBitmap(b);
                runOnUiThread(() -> {
                    if (gen0 == coverGeneration
                            && key.equals(view.getTag()))
                        view.setImageBitmap(result);
                });
            });
            return;
        }
        final int gen = coverGeneration;
        coverExecutor.execute(() -> {
            // Shelf rebuilt since queueing: skip stale work.
            // (Tag check alone never fires: old views keep tag.)
            if (gen != coverGeneration) return;
            if (!key.equals(view.getTag())) return;
            Bitmap bmp;
            try {
                bmp = coverBitmap(b, key);
            } catch (OutOfMemoryError oom) {
                bmp = null; // degrade to text cover, keep running
            }
            final Bitmap result = bmp != null ? bmp
                    : textCoverBitmap(b);
            runOnUiThread(() -> {
                if (gen == coverGeneration
                        && key.equals(view.getTag()))
                    view.setImageBitmap(result);
            });
        });
    }

    /** Cached or freshly extracted cover thumbnail; null = keep the
     *  text cover. Background thread only. */
    private Bitmap coverBitmap(BookStore.Book b, String key) {
        return coverBitmap(b, key, 240);
    }

    /** Cover at up to maxWidth. The shelf thumbnail cache is only
     *  read/written at thumbnail size; the full-screen cover page
     *  (v2.1) extracts fresh so it is not a blurry thumbnail and
     *  does not bloat the shelf cache. */
    private Bitmap coverBitmap(BookStore.Book b, String key,
                               int maxWidth) {
        try {
            File cache = new File(coverCacheDir(), key + ".jpg");
            // ".none-v2": the old marker was also written when
            // extraction OOM-failed on image EPUBs, poisoning
            // real covers forever (Kang 龍狼傳 text cover).
            File none = new File(coverCacheDir(), key + ".none-v2");
            if (maxWidth <= 240 && cache.isFile()) {
                Bitmap bmp = decodeSampled(cache, 240);
                if (bmp != null) return bmp;
            }
            if (none.isFile()) return null;
            byte[] bytes = null;
            Bitmap rendered = null;
            if ("pdf".equals(b.format)) {
                rendered = renderPdfCover(b, maxWidth <= 240 ? 360 : 1080);
            } else if (BookFormats.isComic(b.format)) {
                bytes = comicCoverBytes(b);
            } else if (isMobiFormat(b.format)) {
                // Comic MOBIs can be hundreds of MB; read only the
                // cover record (v1.29 OOM fix).
                try (ParcelFileDescriptor fd = openBookFd(b.uri)) {
                    bytes = MobiBook.coverBytes(bookChannel(fd));
                }
            } else if ("epub".equals(b.format)) {
                // Image EPUBs likewise: read only the cover entry
                // via the ZIP directory, never the whole book
                // (Kang 龍狼傳 cover stuck on 載入中).
                try (ParcelFileDescriptor fd = openBookFd(b.uri)) {
                    bytes = EpubBook.coverBytes(bookChannel(fd));
                }
            } else {
                try (InputStream is = openBookStream(b.uri)) {
                    bytes = CoverExtractor.extract(b.format, is);
                }
            }
            Bitmap bmp = rendered != null ? rendered
                    : bytes != null ? decodeSampled(bytes, maxWidth) : null;
            if (bmp == null) {
                // File was readable but has no usable cover: remember
                // so the library does not re-extract every visit.
                try { none.createNewFile(); } catch (Exception ignored) {}
                return null;
            }
            if (maxWidth <= 240) {
                try (OutputStream os = new BufferedOutputStream(
                        new FileOutputStream(cache))) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, os);
                } catch (Exception ignored) {}
            }
            return bmp;
        } catch (Exception e) {
            return null; // unreadable file etc.: text cover, no crash
        }
    }

    private Bitmap renderPdfCover(BookStore.Book b, int width) {
        ParcelFileDescriptor fd = null;
        PdfRenderer renderer = null;
        try {
            fd = openBookFd(b.uri);
            if (fd == null) return null;
            renderer = new PdfRenderer(fd);
            if (renderer.getPageCount() == 0) return null;
            PdfRenderer.Page page = renderer.openPage(0);
            try {
                int w = width;
                int h = Math.max(1, (int) (w * (float) page.getHeight()
                        / Math.max(1, page.getWidth())));
                Bitmap bmp = Bitmap.createBitmap(w, h,
                        Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null,
                        PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bmp;
            } finally {
                page.close();
            }
        } catch (Exception e) {
            return null;
        } finally {
            try { if (renderer != null) renderer.close(); }
            catch (Exception ignored) {}
            try { if (fd != null) fd.close(); }
            catch (Exception ignored) {}
        }
    }

    private byte[] comicCoverBytes(BookStore.Book b) throws Exception {
        Uri u = Uri.parse(b.uri);
        if ("file".equals(u.getScheme()))
            return ComicArchive.firstPageBytes(b.format,
                    new File(u.getPath()));
        File temp = new File(getCacheDir(),
                "cover-src-" + System.nanoTime() + "." + b.format);
        try {
            try (InputStream is = openBookStream(b.uri);
                 OutputStream os = new BufferedOutputStream(
                         new FileOutputStream(temp))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            return ComicArchive.firstPageBytes(b.format, temp);
        } finally {
            temp.delete();
        }
    }

    // Cover thumbnails decode as RGB_565 at cell size: every
    // visible cell retains its bitmap, so ARGB_8888 full-size
    // covers are an OOM risk on large shelves. On OOM, retry
    // once at double sampling instead of crashing.
    private Bitmap decodeSampled(File file, int maxWidth) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        if (bounds.outWidth <= 0) return null;
        int sample = sampleSize(bounds.outWidth, maxWidth);
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                BitmapFactory.Options opts =
                        new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeFile(file.getPath(), opts);
            } catch (OutOfMemoryError oom) {
                sample *= 2;
            }
        }
        return null;
    }

    private Bitmap decodeSampled(byte[] bytes, int maxWidth) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0) return null;
        int sample = sampleSize(bounds.outWidth, maxWidth);
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                BitmapFactory.Options opts =
                        new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeByteArray(bytes, 0,
                        bytes.length, opts);
            } catch (OutOfMemoryError oom) {
                sample *= 2;
            }
        }
        return null;
    }

    private static int sampleSize(int width, int maxWidth) {
        int sample = 1;
        while (width / (sample * 2) >= maxWidth) sample *= 2;
        return sample;
    }

    /** Drawn cover for books without an embedded one: white page,
     *  double black border, centred wrapped title, format at foot. */
    private Bitmap textCoverBitmap(BookStore.Book b) {
        // Cell-size RGB_565: retained per visible cell, so keep
        // it small (180x252x2 = ~90 KB, was ~500 KB ARGB).
        int w = 180, h = 252;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        bmp.eraseColor(Color.WHITE);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);
        paint.setStyle(android.graphics.Paint.Style.STROKE);
        paint.setStrokeWidth(3);
        c.drawRect(5, 5, w - 5, h - 5, paint);
        paint.setStrokeWidth(1f);
        c.drawRect(12, 12, w - 12, h - 12, paint);
        paint.setStyle(android.graphics.Paint.Style.FILL);
        paint.setTextAlign(android.graphics.Paint.Align.CENTER);
        paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        paint.setTextSize(19);
        String title = b.title == null || b.title.isEmpty()
                ? "未命名書籍" : b.title;
        List<String> lines = wrapCoverTitle(paint, title, w - 40);
        float lineHeight = 25;
        float y = h / 2f - (lines.size() - 1) * lineHeight / 2f + 10;
        for (String line : lines) {
            c.drawText(line, w / 2f, y, paint);
            y += lineHeight;
        }
        paint.setTypeface(android.graphics.Typeface.DEFAULT);
        paint.setTextSize(13);
        c.drawText(BookFormats.label(b.format), w / 2f, h - 26, paint);
        return bmp;
    }

    private List<String> wrapCoverTitle(android.graphics.Paint paint,
                                        String title, float maxWidth) {
        List<String> lines = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < title.length(); i++) {
            char ch = title.charAt(i);
            if (paint.measureText(cur.toString() + ch) > maxWidth
                    && cur.length() > 0) {
                lines.add(cur.toString());
                cur = new StringBuilder();
                if (lines.size() == 6) break;
            }
            cur.append(ch);
        }
        if (cur.length() > 0 && lines.size() < 7)
            lines.add(cur.toString());
        if (lines.isEmpty()) lines.add(title);
        return lines;
    }

    /** Full-screen settings from the library (v1.10). Reuses the
     *  reader settings panel builder so both entry points show the
     *  identical sections (sync last) and share state. */
    private void showSettingsPage() {
        inReader = false;
        inSettingsPage = true;
        syncStatusViews.clear();
        syncDetailViews.clear();
        syncDetailButtons.clear();
        openSyncFolderButtons.clear();
        localDirStatusViews.clear();
        localDirListViews.clear();
        duplicateStatusViews.clear();
        duplicateCheckButtons.clear();
        duplicateCleanupButtons.clear();
        autoSyncButtons.clear();
        comicNoSyncButtons.clear();
        streamingButtons.clear();
        cloudButtons.clear();
        cloudButtonNames.clear();
        manualSyncButtons.clear();
        cancelSyncButtons.clear();
        syncProgressBars.clear();
        syncFeedbackViews.clear();
        scanFeedbackViews.clear();
        settingsPanel = buildSettingsPanel(true);
        settingsPanel.setVisibility(View.VISIBLE);
        setContentView(settingsPanel);
    }

    /** After sync/scan/settings changes: refresh whichever of the
     *  library home / settings page is currently showing. */
    private void refreshLibraryOrSettings() {
        if (inReader) return;
        if (inSettingsPage) {
            refreshSyncViews();
            refreshLocalDirViews();
        } else {
            showLibrary();
        }
    }

    /** One-line sync status for the library home (v1.10). Full
     *  diagnostics live in the settings page sync section. */
    private String compactSyncStatus() {
        if (manualSyncRunning) {
            SyncOperation.Info info = currentSyncHandle == null
                    ? null : currentSyncHandle.info();
            if (info == null) return "同步中…（點此看詳情）";
            return syncRunningText(info) + "（點此看詳情）";
        }
        if (sync.getFolderUri() == null)
            return "尚未設定雲端同步（點此或「設定」去設定）";
        String status = sync.getLastStatus();
        // v1.11: always show WHICH folder this device syncs to.
        // Kang's devices once picked HabaoSync vs HabaoSync1 (and
        // earlier two different "Test" folders) and progress silently
        // never met; the folder name must be visible at a glance.
        String folder = sync.getFolderDisplayName(sync.getFolderUri());
        String folderPart = folder == null || folder.isEmpty()
                ? "" : "同步資料夾：" + folder + "・";
        long last = sync.getLastSyncTime();
        String when = last > 0 ? new SimpleDateFormat("MM/dd HH:mm",
                Locale.TAIWAN).format(new Date(last)) : "";
        if (status != null && status.startsWith("同步已取消"))
            return folderPart + "同步已取消（點此看詳情）";
        if (status != null && status.startsWith("同步失敗"))
            return folderPart + "同步失敗（點此看詳情）";
        if (status != null && status.startsWith("同步未完全成功"))
            return folderPart + "同步未完全成功" + (when.isEmpty() ? "" : "・" + when)
                    + "（點此看詳情）";
        if (!when.isEmpty()) return folderPart + "上次同步 " + when + "（點此看詳情）";
        return folderPart + "雲端同步已設定（點此看詳情）";
    }

    /** Scan all read-only original-library paths in the
     *  background, showing 「掃描中…已找到 N 本」 progress and
     *  refreshing the shelf per saved batch (large comics hash
     *  slowly; the shelf must not look frozen until the end). */
    private void scanOriginalDirAsync() {
        scanOriginalDirAsync(Collections.emptySet(), false, false);
    }

    private void scanAfterLibraryShown() {
        if (safeMode) return; // safe startup: no auto scan
        if (suppressLibraryScanOnce) {
            suppressLibraryScanOnce = false;
            return;
        }
        scanOriginalDirAsync();
    }

    private void scanOriginalDirAsync(Set<String> reviveUris,
                                      boolean syncAfter,
                                      boolean explicit) {
        if (sync.getOriginalPaths().isEmpty()) {
            if (syncAfter && sync.getFolderUri() != null)
                runManualSync(() -> {
                    if (!inReader) refreshLibraryOrSettings();
                });
            return;
        }
        if (localScanRunning) {
            // Ordinary re-entry (the library rebuilds on every
            // batch refresh and asks to scan again) must not queue
            // a redundant full rescan; only a genuinely new
            // request — a path just added, or sync afterwards —
            // is queued, never dropped.
            if (reviveUris.isEmpty() && !syncAfter && !explicit) return;
            if (pendingScanReviveUris == null)
                pendingScanReviveUris = new HashSet<>();
            pendingScanReviveUris.addAll(reviveUris);
            pendingScanSyncAfter |= syncAfter;
            pendingScanExplicit |= explicit;
            if (explicit && !scanPromptShown) {
                scanPromptShown = true;
                setScanFeedback(LocalDirs.scanProgressText(
                        scanFound, scanProcessed, scanChanged));
            }
            return;
        }
        localScanRunning = true;
        scanStartedAt = System.currentTimeMillis();
        scanLastActivityAt = scanStartedAt;
        scanFound = 0;
        scanProcessed = 0;
        scanChanged = 0;
        scanPromptShown = explicit;
        final int generation = ++scanGeneration;
        if (explicit)
            setScanFeedback(LocalDirs.scanProgressText(0, 0, 0));
        // Scan watchdog: name the stuck step, and stop waiting
        // in the UI if the provider ignores cancellation past
        // the 60s inactivity timeout + grace (SyncManager's own
        // watchdog cancels the scan; this is the UI backstop).
        Runnable scanWatchdog = new Runnable() {
            @Override public void run() {
                if (!localScanRunning || generation != scanGeneration)
                    return;
                SyncOperation.Info info = sync.currentScanInfo();
                if (info != null
                        && info.lastActivityAt > scanLastActivityAt)
                    scanLastActivityAt = info.lastActivityAt;
                long silentSec = (System.currentTimeMillis()
                        - scanLastActivityAt) / 1000L;
                String step = info == null ? "掃描原始書庫"
                        : info.step;
                if (silentSec >= 65) {
                    localScanRunning = false;
                    int forced = ++scanGeneration;
                    pendingScanReviveUris = null;
                    pendingScanSyncAfter = false;
                    pendingScanExplicit = false;
                    scanPromptShown = true;
                    setScanFeedback("掃描失敗：逾時，卡在「" + step
                            + "」，已停止等待。已掃到的書已保留，"
                            + "請稍後重新掃描；若一直如此，"
                            + "請關閉重開軟體");
                    scheduleScanFeedbackClear(forced);
                    if (sync.getFolderUri() == null)
                        markStartupStable();
                    return;
                }
                if (!scanPromptShown && silentSec >= 1)
                    scanPromptShown = true;
                if (scanPromptShown && silentSec >= 15) {
                    String text = "掃描中…（" + step + "；已 "
                            + silentSec + " 秒無進展，60 秒將停止）";
                    if (!text.equals(scanFeedbackText))
                        setScanFeedback(text);
                }
                scanClearHandler.postDelayed(this, 1000L);
            }
        };
        scanClearHandler.postDelayed(scanWatchdog, 1000L);
        new Thread(() -> {
            int changedScan;
            try {
            changedScan = sync.scanOriginalDir(reviveUris,
                    (found, processed, changedSoFar, batchSaved) ->
                            runOnUiThread(() -> {
                if (generation != scanGeneration
                        || !localScanRunning) return;
                scanLastActivityAt = System.currentTimeMillis();
                scanFound = found;
                scanProcessed = processed;
                scanChanged = changedSoFar;
                if (!scanPromptShown
                        && System.currentTimeMillis() - scanStartedAt
                        >= 800L)
                    scanPromptShown = true;
                if (scanPromptShown)
                    setScanFeedback(LocalDirs.scanProgressText(
                            found, processed, changedSoFar));
                // Batch saved: show the new books, keeping the
                // scroll position; settings just updates the
                // prompt (rebuilding would lose its scroll).
                // Throttled: rebuilding a several-hundred-book
                // shelf (and re-queueing every cover) on every
                // 8-book batch is an OOM/jank risk on e-ink;
                // the completion refresh below shows the rest.
                long nowMs = System.currentTimeMillis();
                if (batchSaved && !inReader && !inSettingsPage
                        && nowMs - lastScanBatchRefreshAt >= 3000L) {
                    lastScanBatchRefreshAt = nowMs;
                    suppressLibraryScanOnce = true;
                    refreshLibraryPreservingScroll();
                }
            }));
            } catch (Exception e) {
                // A scan failure must reset the running flag and
                // report, not kill the thread silently and wedge
                // every later scan. (Errors still propagate to
                // the crash handler.)
                changedScan = -1;
            }
            final int changedResult = changedScan;
            runOnUiThread(() -> {
                int changed = changedResult;
                if (generation != scanGeneration) return;
                localScanRunning = false;
                if (sync.getFolderUri() == null)
                    markStartupStable();
                if (changed < 0) {
                    String reason = sync.getLastScanFailure();
                    scanPromptShown = true;
                    setScanFeedback(reason != null && !reason.isEmpty()
                            ? reason
                            : "掃描失敗：原始書庫路徑無法存取"
                                    + "，請重新選擇");
                    scheduleScanFeedbackClear(generation);
                    if (reason == null || reason.isEmpty())
                        toast("原始書庫路徑無法存取，請重新選擇（下載與同步目錄不受影響）");
                } else {
                    if (scanPromptShown) {
                        setScanFeedback("掃描完成：找到 " + scanFound
                                + " 本，新增／更新 " + changed + " 本");
                        scheduleScanFeedbackClear(generation);
                    }
                    if (changed > 0 && !inReader) {
                        if (inSettingsPage) refreshLocalDirViews();
                        else {
                            suppressLibraryScanOnce = true;
                            refreshLibraryPreservingScroll();
                        }
                    }
                }
                // A path added mid-scan scans first; syncing
                // afterwards then uploads its books too.
                if (pendingScanReviveUris != null) {
                    Set<String> revive = pendingScanReviveUris;
                    boolean after = pendingScanSyncAfter || syncAfter;
                    boolean wasExplicit = pendingScanExplicit;
                    pendingScanReviveUris = null;
                    pendingScanSyncAfter = false;
                    pendingScanExplicit = false;
                    scanOriginalDirAsync(revive, after, wasExplicit);
                } else if (syncAfter && sync.getFolderUri() != null) {
                    runManualSync(() -> {
                        if (!inReader) refreshLibraryOrSettings();
                    });
                }
            });
        }).start();
    }

    /** Manual 「重新掃描本地書庫」 (Kang): re-scan every
     *  original-library path recursively right now, so files
     *  newly added into an already-added folder enter the
     *  shelf without reopening the app or syncing. Explicit:
     *  progress shows immediately; queued if a scan is
     *  already running. Local only — no sync afterwards.
     *  A manual rescan is an explicit re-import of every
     *  added path (like re-adding the folder): books whose
     *  files are still there come back even if a deletion
     *  tombstone was suppressing them in background scans
     *  (Kang's JOJO cbz volumes missing from the series).
     *  Background scans keep deleted books deleted. */
    private void rescanLocalLibrary() {
        if (sync.getOriginalPaths().isEmpty()) {
            toast("尚未加入本地書庫路徑，請先加入檔案或資料夾");
            return;
        }
        Set<String> revive = new HashSet<>();
        for (Uri p : sync.getOriginalPaths())
            revive.add(p.toString());
        scanOriginalDirAsync(revive, false, true);
    }

    /** 「清空書庫並重新掃描」 (Kang): wipe the local book
     *  records + cover/scan caches and rebuild by rescanning
     *  the added paths. Original files are never deleted and
     *  the cloud is not touched; progress / bookmarks /
     *  highlights / manual shelf / stats are preserved
     *  (BookStore snapshot) and reattach as each book returns.
     *  Refused while a scan/sync is running: those hold the
     *  pre-clear list in memory and would save it straight
     *  back over the cleared library. */
    private void confirmClearLibraryAndRescan() {
        if (localScanRunning || manualSyncRunning
                || sync.currentSyncInfo() != null
                || sync.currentScanInfo() != null) {
            toast("掃描或同步進行中，請等它完成後再清空書庫");
            return;
        }
        boolean noPaths = sync.getOriginalPaths().isEmpty();
        new AlertDialog.Builder(this)
                .setTitle("清空書庫並重新掃描？")
                .setMessage("清除本機書庫紀錄與封面快取，"
                        + "再重新掃描已加入的路徑重建書櫃。\n\n"
                        + "原始檔案不會刪除，雲端也不會動。"
                        + "閱讀進度、書籤、畫線、分類與閱讀統計"
                        + "都會保留，書掃回來時自動接上。\n\n"
                        + (noPaths
                                ? "目前尚未加入本地書庫路徑：清空後"
                                        + "書櫃會是空的，要加入路徑重新"
                                        + "掃描、或按立即同步，書才會回來。"
                                : "雲端下載的書不在原始路徑裡，"
                                        + "下次同步後會回來。"
                                        + "大書庫重新掃描需要一些時間。"))
                .setPositiveButton("清空並重新掃描",
                        (d, w) -> clearLibraryAndRescan())
                .setNegativeButton("取消", null)
                .show();
    }

    private void clearLibraryAndRescan() {
        // Re-check: a scan/sync may have started while the
        // confirmation dialog was up.
        if (localScanRunning || manualSyncRunning
                || sync.currentSyncInfo() != null
                || sync.currentScanInfo() != null) {
            toast("掃描或同步進行中，請等它完成後再清空書庫");
            return;
        }
        coverGeneration++; // queued covers are for cleared records
        new Thread(() -> {
            int cleared = store.clearLibraryPreservingProgress();
            deleteRecursive(coverCacheDir());
            sync.clearScanCache();
            runOnUiThread(() -> {
                toast("已清空 " + cleared + " 本書庫紀錄"
                        + "（進度／書籤／分類保留）");
                if (!inReader) refreshLibraryOrSettings();
                if (!sync.getOriginalPaths().isEmpty())
                    rescanLocalLibrary();
            });
        }).start();
    }

    private void pickBook() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // No MIME restriction: TXT/MD/RAR/7z MIME types vary by provider
        // and a restrictive list greys out valid books. The format is
        // validated after picking (BookFormats).
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_OPEN_BOOK);
    }

    // ---------- cloud sync setup ----------
    private String syncSectionText() {
        String auto = "\n自動同步：" + (autoSync
                ? "開啟（開啟軟體期間每 10 分鐘；軟體關閉後不背景同步）" : "關閉")
                + "\n同步模式：" + (sync.isStreamingMode()
                        ? "串流模式（僅進度同步；不下載雲端書檔，"
                        + "點開才抓到暫存、看完清暫存；進度／"
                        + "書籤／畫線／統計照常同步，本機新書"
                        + "照常上傳）"
                        : "書檔與進度同步（本機新書上傳雲端，"
                        + "雲端書下載到這台裝置）")
                + "\n漫畫：" + (sync.isComicNoSync()
                        ? "不同步（漫畫櫃的書進度不寫入雲端、"
                        + "不上傳、不下載，刪除與書籤也不傳；"
                        + "已在雲端的舊漫畫不會自動刪除，要刪"
                        + "請到雲端資料夾手動刪除）"
                        : "跟隨同步模式（跟著上面的同步模式走）");
        String notice = "\n同步會把書庫的書與閱讀進度上傳到你選的雲端資料夾；"
                + "其他裝置選同一個資料夾，就會依上面的同步模式取得書並接上進度。"
                + "自動同步開啟時新書也會上傳，請留意雲端空間與流量。"
                + "\n下載的書只存入本地同步目錄，不會寫入原始書庫。";
        if (sync.getFolderUri() == null) {
            return "尚未設定雲端同步\n"
                    + "請先在這台裝置安裝並登入雲端 App（Google Drive／Dropbox／OneDrive），"
                    + "再點下方按鈕，選擇該雲端裡的一個資料夾。"
                    + notice + auto;
        }
        return sync.describeTarget()
                + "\n上次同步結果：" + sync.getLastStatus() + notice + auto
                + "\n錯誤記錄：" + (CrashLog.lastCrashAt(this) > 0
                        ? "有（下方按鈕可查看／複製）" : "無")
                + (safeMode ? "\n目前為安全模式（跳過自動掃描／同步／封面）"
                        : "");
    }

    /** Compact default sync summary (v1.14): completion time, folder,
     *  cloud/local counts, upload/download/progress counts, failure
     *  reason. Full SAF/docId diagnostics stay collapsed below. */
    private String syncSummaryText() {
        if (sync.getFolderUri() == null) {
            return "尚未設定雲端同步\n請點下方雲端按鈕，選擇該雲端裡的一個資料夾。"
                    + "\n自動同步：" + (autoSync ? "開啟" : "關閉");
        }
        String folder = sync.getFolderDisplayName(sync.getFolderUri());
        long last = sync.getLastSyncTime();
        String when = last > 0 ? new SimpleDateFormat("MM/dd HH:mm",
                Locale.TAIWAN).format(new Date(last)) : null;
        return SyncStatusText.summary(sync.getLastStatus(), folder, when)
                + "\n自動同步：" + (autoSync
                        ? "開啟（開啟軟體期間每 10 分鐘）" : "關閉")
                + "\n同步模式：" + (sync.isStreamingMode()
                        ? "串流模式（僅進度同步，雲端書點開才抓）"
                        : "書檔與進度同步")
                + "\n漫畫：" + (sync.isComicNoSync()
                        ? "不同步" : "跟隨同步模式");
    }

    private void refreshSyncViews() {
        String summary = syncSummaryText();
        for (TextView v : syncStatusViews) v.setText(summary);
        String detail = syncSectionText();
        for (TextView v : syncDetailViews) {
            v.setText(detail);
            v.setVisibility(syncDetailExpanded ? View.VISIBLE : View.GONE);
        }
        for (Button b : syncDetailButtons)
            b.setText(syncDetailExpanded ? "收合詳細診斷 ▾" : "詳細診斷 ▸");
        refreshCloudButtons();
    }

    /** Marks the currently configured cloud ●, the rest ○ (v1.5).
     *  Judged from the saved sync-folder URI authority; an unrecognised
     *  provider counts as 其他資料夾; no folder set = all ○. */
    private void refreshCloudButtons() {
        Uri tree = sync.getFolderUri();
        String current = null;
        if (tree != null) {
            current = SyncManager.cloudNameForAuthority(tree.getAuthority());
            if (current == null) current = SyncManager.CLOUD_OTHER;
        }
        for (int i = 0; i < cloudButtons.size(); i++) {
            String name = cloudButtonNames.get(i);
            styleOptionButton(cloudButtons.get(i), name.equals(current), name);
        }
        for (Button b : openSyncFolderButtons) {
            b.setText(SyncFolderOpen.buttonLabel(current));
            b.setEnabled(tree != null);
        }
    }

    /** Open the chosen sync folder in its own cloud app (v2.3),
     *  so the user can pull-to-refresh a stale Drive listing
     *  (Kang 2026-12-19) without hunting for the folder.
     *  The folder URI goes only to that cloud's own app
     *  (package-pinned, read-only grant); an unrecognised
     *  provider never receives it via a generic handler. */
    private void openSyncFolderInCloudApp() {
        Uri tree = sync.getFolderUri();
        if (tree == null) {
            toast("尚未設定雲端同步，請先選擇同步資料夾");
            return;
        }
        String cloud = SyncManager.cloudNameForAuthority(
                tree.getAuthority());
        String pkg = SyncFolderOpen.packageForCloud(cloud);
        if (pkg == null) {
            toast("這個同步資料夾無法直接開啟，請手動開雲端 App，"
                    + "點進同步資料夾重新整理");
            return;
        }
        if (!isPackageInstalled(pkg)) {
            toast("這台裝置還沒有安裝 " + cloud + " App，"
                    + "請先安裝並登入");
            return;
        }
        try {
            Uri docUri = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree));
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(docUri,
                    DocumentsContract.Document.MIME_TYPE_DIR);
            i.setPackage(pkg);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
            toast("在 " + cloud + " 重新整理後，回哈寶寶"
                    + "重新選擇該資料夾，再同步一次");
        } catch (Exception e) {
            // Folder deep-link unsupported on this device/version:
            // fall back to just opening the cloud app.
            try {
                Intent launch = getPackageManager()
                        .getLaunchIntentForPackage(pkg);
                if (launch == null) throw new Exception("no launch");
                startActivity(launch);
                toast("無法直接開啟同步資料夾，已開啟 " + cloud
                        + "，請點進同步資料夾重新整理");
            } catch (Exception e2) {
                toast("無法開啟 " + cloud + "，請手動開 "
                        + cloud + " App，點進同步資料夾重新整理");
            }
        }
    }

    private Button cloudButton(String cloud) {
        Button b = bigButton("");
        b.setOnClickListener(v -> pickSyncFolder(cloud));
        cloudButtons.add(b);
        cloudButtonNames.add(cloud);
        return b;
    }

    /** Sync controls; the caller adds the section title. Used by both the
     *  library screen and the settings panel's sync section. */
    private void buildSyncSection(LinearLayout root) {
        // v1.14: summary by default; full diagnostics collapsed.
        // The detail text lives inside the scrollable body, never in
        // the sticky header, so it cannot crowd out scrolling.
        syncDetailExpanded = false;
        TextView status = label(syncSummaryText(), 15);
        syncStatusViews.add(status);
        root.addView(status);
        Button openFolderBtn = bigButton(
                SyncFolderOpen.buttonLabel(null));
        openFolderBtn.setTextSize(15);
        openFolderBtn.setOnClickListener(
                v -> openSyncFolderInCloudApp());
        openSyncFolderButtons.add(openFolderBtn);
        LinearLayout.LayoutParams openFolderLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        openFolderLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(openFolderBtn, openFolderLp);
        Button detailBtn = bigButton("詳細診斷 ▸");
        detailBtn.setOnClickListener(v -> {
            syncDetailExpanded = !syncDetailExpanded;
            refreshSyncViews();
        });
        syncDetailButtons.add(detailBtn);
        LinearLayout.LayoutParams detailBtnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        detailBtnLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(detailBtn, detailBtnLp);
        TextView detail = label(syncSectionText(), 14);
        detail.setVisibility(View.GONE);
        syncDetailViews.add(detail);
        root.addView(detail);
        // Crash record + safe cleanup (v1.26), part of 詳細診斷:
        // view/copy the last crash, or clear caches/corrupt
        // state without touching paths/progress/settings.
        Button crashViewBtn = bigButton("查看錯誤記錄");
        crashViewBtn.setTextSize(15);
        crashViewBtn.setOnClickListener(v -> showCrashLogDialog(false));
        Button crashCopyBtn = bigButton("複製錯誤記錄");
        crashCopyBtn.setTextSize(15);
        crashCopyBtn.setOnClickListener(v -> {
            String crash = CrashLog.read(this);
            if (crash.isEmpty()) toast("目前沒有錯誤記錄");
            else {
                copyToClipboard("哈寶寶閱讀器錯誤記錄", crash);
                toast("已複製錯誤記錄");
            }
        });
        root.addView(row(crashViewBtn, crashCopyBtn));
        Button cleanupBtn = bigButton("清除快取與損壞狀態（保留路徑／進度／設定）");
        cleanupBtn.setTextSize(15);
        cleanupBtn.setOnClickListener(v -> {
            clearCachesAndCorruptState();
            refreshLibraryOrSettings();
        });
        LinearLayout.LayoutParams cleanupLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        cleanupLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(cleanupBtn, cleanupLp);
        // Cloud choice is an option group (v1.5): the configured cloud
        // shows ●, the others ○; tapping still opens that cloud's
        // folder-picker flow.
        root.addView(row(cloudButton(SyncManager.CLOUD_DRIVE),
                cloudButton(SyncManager.CLOUD_DROPBOX)));
        root.addView(row(cloudButton(SyncManager.CLOUD_ONEDRIVE),
                cloudButton(SyncManager.CLOUD_OTHER)));
        refreshCloudButtons();
        // v2.2: sync mode is one of two (Kang), not a streaming
        // on/off toggle. Both directions are spelled out:
        // local new books go up in BOTH modes; only the
        // download side differs.
        root.addView(label("同步模式（二選一）", 15));
        Button fullSyncBtn = bigButton("");
        fullSyncBtn.setTextSize(15);
        fullSyncBtn.setTag(Boolean.FALSE);
        fullSyncBtn.setOnClickListener(
                v -> setSyncModeChoice(false));
        streamingButtons.add(fullSyncBtn);
        Button streamingBtn = bigButton("");
        streamingBtn.setTextSize(15);
        streamingBtn.setTag(Boolean.TRUE);
        streamingBtn.setOnClickListener(
                v -> setSyncModeChoice(true));
        streamingButtons.add(streamingBtn);
        root.addView(row(fullSyncBtn, streamingBtn));
        refreshStreamingButtons();
        root.addView(label("書檔與進度同步：本機新書上傳到雲端，"
                + "雲端書下載到這台裝置，閱讀進度、書籤、畫線"
                + "與統計一起同步。\n"
                + "串流模式（僅進度同步）：進度、書籤、畫線與"
                + "統計照常同步，本機新書照常上傳；雲端書不"
                + "下載到這台裝置，書櫃照常顯示雲端所有的書"
                + "（標示「雲端」，沒有封面時顯示書名占位，"
                + "不會為了封面下載整本），點開一本才把那一本"
                + "抓到暫存閱讀，關閉或換書後自動清除暫存，"
                + "下次點開再抓一次（需要網路）。已經下載到這台"
                + "裝置的書不會自動刪除，照常開啟；要清出空間"
                + "請另外刪除。CBR／CB7 等格式不支援串流，"
                + "點開時會說明並可改單本下載。\n"
                + "重要：想用串流模式，請先在這裡選好，再按"
                + "同步，不要先同步。自動同步若開啟，開啟軟體"
                + "時也會自動同步，所以請先來這裡選。", 14));
        // Comics: 不同步 / 跟隨同步模式 (v2.2), default
        // 不同步. 跟隨 means comics obey the mode above
        // (upload+download, or tap-to-fetch streaming).
        root.addView(label("漫畫（二選一）", 15));
        Button comicNoSyncBtn = bigButton("");
        comicNoSyncBtn.setTextSize(15);
        comicNoSyncBtn.setTag(Boolean.TRUE);
        comicNoSyncBtn.setOnClickListener(
                v -> setComicNoSyncChoice(true));
        comicNoSyncButtons.add(comicNoSyncBtn);
        Button comicFollowBtn = bigButton("");
        comicFollowBtn.setTextSize(15);
        comicFollowBtn.setTag(Boolean.FALSE);
        comicFollowBtn.setOnClickListener(
                v -> setComicNoSyncChoice(false));
        comicNoSyncButtons.add(comicFollowBtn);
        root.addView(row(comicNoSyncBtn, comicFollowBtn));
        refreshComicNoSyncButtons();
        root.addView(label("漫畫不同步：漫畫櫃的書完全不同步，"
                + "進度不寫入雲端、不上傳檔案、不下載雲端"
                + "漫畫，刪除與書籤也不傳到其他裝置（本機進度"
                + "照常保留；閱讀統計時間仍跨裝置同步）。已在"
                + "雲端的舊漫畫不會自動刪除，要刪請到雲端資料夾"
                + "手動刪除。\n"
                + "漫畫跟隨同步模式：漫畫跟著上面的同步模式走"
                + "——書檔與進度同步時上傳與下載，串流模式時"
                + "點開才抓到暫存。漫畫檔案通常很大，選跟隨"
                + "前請留意雲端空間與流量。", 14));
        // Auto-sync is only about WHEN sync runs; it does not
        // change what the mode above moves.
        Button autoSyncBtn = bigButton("");
        autoSyncBtn.setTextSize(15);
        autoSyncBtn.setOnClickListener(v -> toggleAutoSync());
        autoSyncButtons.add(autoSyncBtn);
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        autoLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(autoSyncBtn, autoLp);
        refreshAutoSyncButtons();
        // No progress strip here: feedback lives in the always-visible
        // sticky settings header / library bottom area (v1.4), so it is
        // on screen whichever manual-sync button was pressed.
        Button syncNow = bigButton("手動即刻同步");
        syncNow.setOnClickListener(v -> runSyncUser());
        registerManualSyncButton(syncNow);
        Button cancelSync = bigButton("取消同步設定");
        cancelSync.setOnClickListener(v -> confirmCancelSync());
        root.addView(row(syncNow, cancelSync));
    }

    // ---------- local directories (v1.8: original vs sync, separated) ----------
    // Original library = the user's own collection, READ-ONLY for the
    // app (scan + upload only). Local sync directory = where downloads
    // land. The two must be separate paths (neither containing the
    // other) so sync can never overwrite or pollute the original
    // library (Kang, v1.8). The pre-v1.8 single local book directory
    // migrated to the original library; see SyncManager.migrateLocalDirs.
    private String localSyncDirSectionText() {
        return "▍本地同步目錄：" + sync.describeLocalSyncDir() + "\n"
                + "存放其他裝置同步下載的書，與原始書庫分開，"
                + "避免下載覆蓋原始書庫的書。未設定時存在軟體內。"
                + "切換目錄後舊目錄的書留在原處、照常可開，"
                + "新下載的書才存新目錄。";
    }

    private void refreshLocalDirViews() {
        String text = localSyncDirSectionText();
        for (TextView v : localDirStatusViews) v.setText(text);
        for (LinearLayout list : localDirListViews)
            buildOriginalPathRows(list);
        refreshDuplicateViews();
    }

    /** Duplicate-copy line + button states, from the last
     *  check (kept across settings rebuilds). */
    private void refreshDuplicateViews() {
        String text;
        if (duplicateCheckRunning) {
            text = "重複副本：檢查中…（掃描原始書庫並比對"
                    + "同步目錄，書多時需要一點時間）";
        } else if (lastDuplicateReport == null) {
            text = "重複副本：尚未檢查（原始書庫已有同內容的書，"
                    + "同步時不會再下載一份；先前已下載的重複"
                    + "副本可在這裡檢查與清理）";
        } else {
            text = LocalDirs.duplicateSummaryText(
                    lastDuplicateReport.copies.size(),
                    lastDuplicateReport.bytes);
            if (!lastDuplicateReport.note.isEmpty())
                text += "\n" + lastDuplicateReport.note;
        }
        for (TextView v : duplicateStatusViews) v.setText(text);
        for (Button b : duplicateCheckButtons)
            b.setEnabled(!duplicateCheckRunning);
        boolean canClean = !duplicateCheckRunning
                && lastDuplicateReport != null
                && !lastDuplicateReport.copies.isEmpty();
        for (Button b : duplicateCleanupButtons)
            b.setEnabled(canClean);
    }

    /** Check the download areas for copies duplicating an
     *  original-library book (background; hashing can take a
     *  while on a large shelf). */
    private void checkSyncDuplicatesAsync() {
        if (duplicateCheckRunning) return;
        if (sync.getOriginalPaths().isEmpty()) {
            toast("尚未加入原始書庫路徑，無法判斷重複副本");
            return;
        }
        duplicateCheckRunning = true;
        refreshDuplicateViews();
        new Thread(() -> {
            SyncManager.DuplicateReport report;
            try {
                report = sync.findSyncDuplicates();
            } catch (Exception e) {
                report = new SyncManager.DuplicateReport();
                report.note = "檢查失敗：" + e.getMessage();
            }
            final SyncManager.DuplicateReport done = report;
            runOnUiThread(() -> {
                duplicateCheckRunning = false;
                lastDuplicateReport = done;
                refreshDuplicateViews();
                if (!done.copies.isEmpty())
                    toast(LocalDirs.duplicateSummaryText(
                            done.copies.size(), done.bytes));
                else if (done.note.isEmpty())
                    toast("沒有重複副本");
            });
        }).start();
    }

    /** One-tap cleanup: confirm, then delete only the proven
     *  duplicate downloaded copies (originals kept, records
     *  repointed at them), then re-check to show the result. */
    private void confirmCleanupSyncDuplicates() {
        if (duplicateCheckRunning || lastDuplicateReport == null
                || lastDuplicateReport.copies.isEmpty()) return;
        final List<LocalDirs.DuplicateCopy> copies =
                new ArrayList<>(lastDuplicateReport.copies);
        StringBuilder msg = new StringBuilder();
        msg.append("將刪除同步目錄裡 ").append(copies.size())
                .append(" 本重複副本，共約 ")
                .append(LocalDirs.formatBytes(
                        lastDuplicateReport.bytes))
                .append("。\n\n這些書在原始書庫都有同內容的"
                        + "原始檔，原始檔不會被刪除，書庫紀錄與"
                        + "進度保留並改指原始檔。\n");
        int shown = Math.min(copies.size(), 8);
        for (int i = 0; i < shown; i++)
            msg.append("\n・《").append(copies.get(i).title)
                    .append("》")
                    .append(LocalDirs.formatBytes(
                            copies.get(i).size));
        if (copies.size() > shown)
            msg.append("\n…等 ").append(copies.size()).append(" 本");
        new AlertDialog.Builder(this)
                .setTitle("清理重複副本")
                .setMessage(msg.toString())
                .setPositiveButton("刪除重複副本", (d, w) -> {
                    duplicateCheckRunning = true;
                    refreshDuplicateViews();
                    new Thread(() -> {
                        SyncManager.DuplicateCleanup cleanup;
                        SyncManager.DuplicateReport after;
                        try {
                            cleanup = sync.deleteSyncDuplicates(copies);
                            after = sync.findSyncDuplicates();
                        } catch (Exception e) {
                            cleanup = new SyncManager.DuplicateCleanup();
                            cleanup.failed = copies.size();
                            after = new SyncManager.DuplicateReport();
                            after.note = "清理後重新檢查失敗："
                                    + e.getMessage();
                        }
                        if (!cleanup.note.isEmpty()
                                && after.note.isEmpty())
                            after.note = cleanup.note;
                        final SyncManager.DuplicateCleanup doneCleanup =
                                cleanup;
                        final SyncManager.DuplicateReport doneAfter =
                                after;
                        runOnUiThread(() -> {
                            duplicateCheckRunning = false;
                            lastDuplicateReport = doneAfter;
                            refreshDuplicateViews();
                            toast("已刪除重複副本 "
                                    + doneCleanup.deleted + " 本，釋出約 "
                                    + LocalDirs.formatBytes(
                                            doneCleanup.bytes)
                                    + (doneCleanup.failed > 0
                                            ? "；" + doneCleanup.failed
                                            + " 本未刪除（原始檔或副本"
                                            + "已改變，先保留）"
                                            : ""));
                        });
                    }).start();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** One row per original path (📁 folder / 📄 file) with its own
     *  移除 button; rebuilt on every refresh. */
    private void buildOriginalPathRows(LinearLayout list) {
        list.removeAllViews();
        List<Uri> paths = sync.getOriginalPaths();
        if (paths.isEmpty()) {
            list.addView(label("尚未設定（可加入檔案或資料夾，可累加多個）", 15));
            return;
        }
        for (Uri path : paths) {
            LinearLayout rowLayout = new LinearLayout(this);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            rowLayout.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = label((SyncManager.isTreePath(path)
                    ? "📁 " : "📄 ") + sync.describeOriginalPath(path), 15);
            name.setMaxLines(2);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            rowLayout.addView(name, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button remove = bigButton("移除");
            remove.setTextSize(14);
            remove.setMinHeight(dp(40));
            remove.setOnClickListener(v -> {
                sync.removeOriginalPath(path);
                refreshLocalDirViews();
                toast("已移除路徑「" + sync.describeOriginalPath(path)
                        + "」（檔案不會被刪除，書庫紀錄與進度保留）");
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dp(84), LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(6), dp(2), dp(2), dp(2));
            rowLayout.addView(remove, lp);
            list.addView(rowLayout);
        }
    }

    /** Local-directory controls; caller adds the section title. Action
     *  buttons, so no ○/● marking (v1.5 convention). */
    private void buildLocalDirSection(LinearLayout root) {
        root.addView(label("▍原始書庫（唯讀，可設定多個路徑）", 15));
        root.addView(label("你自己藏書的地方：可加入個別檔案，也可加入"
                + "整個資料夾（自動掃描加入，含子資料夾），可持續累加。"
                + "軟體只讀取上傳，絕不寫入任何檔案：不放下載的書與進度、"
                + "不改名不刪除。", 14));
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        localDirListViews.add(list);
        root.addView(list);
        buildOriginalPathRows(list);
        Button addFiles = bigButton("＋ 加入檔案");
        addFiles.setOnClickListener(v -> pickOriginalFiles());
        Button addFolder = bigButton("＋ 加入資料夾");
        addFolder.setOnClickListener(v -> pickOriginalDir());
        root.addView(row(addFiles, addFolder));
        Button rescan = bigButton("重新掃描本地書庫");
        rescan.setOnClickListener(v -> rescanLocalLibrary());
        LinearLayout.LayoutParams rescanLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rescanLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(rescan, rescanLp);
        root.addView(label("在已加入的資料夾裡新增檔案後，重新開啟"
                + "軟體、按立即同步，或按上方按鈕重新掃描，"
                + "新書就會加入書櫃。手動重新掃描會把檔案還在"
                + "資料夾裡的書都找回書櫃（包含先前移除過的）。", 14));
        Button clearLibrary = bigButton("清空書庫並重新掃描");
        clearLibrary.setOnClickListener(
                v -> confirmClearLibraryAndRescan());
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        clearLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(clearLibrary, clearLp);
        root.addView(label("書櫃紀錄亂掉時可用：清除本機書庫紀錄與"
                + "封面快取後重新掃描重建。原始檔案不刪、雲端不動；"
                + "進度、書籤、畫線、分類與統計保留，書回來自動接上。",
                14));
        TextView status = label(localSyncDirSectionText(), 15);
        localDirStatusViews.add(status);
        root.addView(status);
        Button chooseSync = bigButton("選擇本地同步目錄");
        chooseSync.setOnClickListener(v -> pickLocalSyncDir());
        Button resetSync = bigButton("同步目錄改回預設");
        resetSync.setOnClickListener(v -> {
            sync.setLocalSyncDirUri(null);
            refreshLocalDirViews();
            toast("本地同步目錄已改回軟體內（預設）；既有書籍留在原處");
        });
        root.addView(row(chooseSync, resetSync));
        TextView dupStatus = label("", 15);
        duplicateStatusViews.add(dupStatus);
        root.addView(dupStatus);
        Button checkDup = bigButton("檢查重複副本");
        checkDup.setOnClickListener(v -> checkSyncDuplicatesAsync());
        duplicateCheckButtons.add(checkDup);
        Button cleanDup = bigButton("清理重複副本");
        cleanDup.setOnClickListener(
                v -> confirmCleanupSyncDuplicates());
        duplicateCleanupButtons.add(cleanDup);
        root.addView(row(checkDup, cleanDup));
        refreshDuplicateViews();
    }

    /** Add individual book files to the original library (multi-
     *  select, accumulates; read-only grant only). */
    private void pickOriginalFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_ADD_ORIGINAL_FILES);
    }

    private void pickOriginalDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        // Read-only grant: the app must never write into the original
        // library, so it does not even ask for write permission.
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_ORIGINAL_DIR);
    }

    private void pickLocalSyncDir() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_LOCAL_SYNC_DIR);
    }

    /** Reject a local-directory pick that clashes with the other
     *  directory (same folder or parent/child), with an explanation. */
    private boolean rejectIfLocalDirConflict(Uri uri, boolean forOriginal) {
        String warning = sync.localDirConflict(uri, forOriginal);
        if (warning == null) return false;
        new AlertDialog.Builder(this)
                .setTitle("兩個本地目錄必須分開")
                .setMessage(warning)
                .setPositiveButton("改選其他目錄", (d, w) -> {
                    if (forOriginal) pickOriginalDir();
                    else pickLocalSyncDir();
                })
                .setNegativeButton("取消", null)
                .show();
        return true;
    }

    private String packageForCloud(String cloud) {
        return SyncFolderOpen.packageForCloud(cloud);
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private void pickSyncFolder(String expectedCloud) {
        pendingExpectedCloud = expectedCloud;
        String pkg = packageForCloud(expectedCloud);
        if (pkg != null && !isPackageInstalled(pkg)) {
            new AlertDialog.Builder(this)
                    .setTitle("尚未安裝 " + expectedCloud)
                    .setMessage("這台裝置還沒有安裝 " + expectedCloud + " App。"
                            + "請先安裝並登入 " + expectedCloud
                            + "，再回來這裡選擇它裡面的資料夾。\n\n"
                            + "也可以改用其他已安裝的雲端或本機資料夾同步。")
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("改用其他資料夾",
                            (d, w) -> pickSyncFolder(SyncManager.CLOUD_OTHER))
                    .show();
            return;
        }
        if (pkg != null) {
            new AlertDialog.Builder(this)
                    .setTitle("選擇 " + expectedCloud + " 資料夾")
                    .setMessage("請在接下來的畫面中，選擇 " + expectedCloud
                            + " 裡的一個資料夾（建議選一個專用資料夾）。"
                            + "若畫面顯示的不是 " + expectedCloud
                            + "，點左上角選單切換來源。")
                    .setPositiveButton("繼續選擇", (d, w) -> launchSyncFolderPicker())
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            toast("請選擇要同步進度的資料夾");
            launchSyncFolderPicker();
        }
    }

    private void launchSyncFolderPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_SYNC_FOLDER);
    }

    private void showSyncGuide() {
        final String[] choices = {SyncManager.CLOUD_DRIVE, SyncManager.CLOUD_DROPBOX,
                SyncManager.CLOUD_ONEDRIVE, SyncManager.CLOUD_OTHER};
        new AlertDialog.Builder(this)
                .setTitle("尚未設定雲端同步")
                .setMessage("先選擇要用哪個雲端同步閱讀進度。"
                        + "請確認該雲端 App 已安裝並登入。")
                .setItems(choices, (d, w) -> pickSyncFolder(choices[w]))
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmCancelSync() {
        if (sync.getFolderUri() == null) {
            toast("尚未設定雲端同步");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("取消同步設定？")
                .setMessage(sync.describeTarget()
                        + "\n\n取消後這台裝置不再同步，雲端上的檔案不會被刪除。")
                .setPositiveButton("取消同步設定", (d, w) -> {
                    Uri tree = sync.getFolderUri();
                    if (tree != null) {
                        try {
                            getContentResolver().releasePersistableUriPermission(tree,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        } catch (Exception ignored) {}
                    }
                    sync.clearFolder();
                    if (autoSync) setAutoSync(false);
                    toast("已取消同步設定");
                    if (!inReader) refreshLibraryOrSettings(); else refreshSyncViews();
                })
                .setNegativeButton("返回", null)
                .show();
    }

    /** Manual sync entry point (手動即刻同步 / header 同步 / library 立即同步):
     *  guides cloud setup if needed, otherwise syncs with progress feedback. */
    private void runSyncUser() {
        if (sync.getFolderUri() == null) {
            // v1.10: from the library home, guide into the settings
            // page sync section instead of expanding settings here.
            if (!inReader && !inSettingsPage) {
                toast("尚未設定雲端同步，請在設定頁選擇雲端資料夾");
                showSettingsPage();
            } else {
                showSyncGuide();
            }
            return;
        }
        runManualSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
    }

    private void registerManualSyncButton(Button b) {
        manualSyncButtons.add(b);
        b.setEnabled(!manualSyncRunning);
    }

    /** Adds a sync progress bar + result line to {@code parent} and keeps
     *  it in sync with the shared manual-sync state. The bar only moves
     *  at coarse stages (no animation), which suits e-ink refresh. */
    private void addSyncFeedbackStrip(LinearLayout parent) {
        TextView scanFeedback = label("", 15);
        scanFeedback.setMaxLines(2);
        scanFeedback.setEllipsize(android.text.TextUtils.TruncateAt.END);
        scanFeedback.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        scanFeedback.setPadding(0, dp(4), 0, 0);
        scanFeedbackViews.add(scanFeedback);
        parent.addView(scanFeedback);
        TextView feedback = label("", 15);
        // Hard cap: sticky-header feedback must never grow tall
        // enough to squeeze the scrollable settings body away
        // (v1.14 scroll bug root cause).
        feedback.setMaxLines(4);
        feedback.setEllipsize(android.text.TextUtils.TruncateAt.END);
        feedback.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        feedback.setPadding(0, dp(4), 0, 0);
        syncFeedbackViews.add(feedback);
        parent.addView(feedback);
        ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setMinHeight(dp(14));
        bar.setProgressTintList(ColorStateList.valueOf(Color.BLACK));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.LTGRAY));
        syncProgressBars.add(bar);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), 0, dp(4));
        parent.addView(bar, lp);
        // 取消同步 (stop the running operation) — distinct from
        // 設定裡的「取消同步設定」(remove the sync folder).
        Button cancelSync = headerButton("取消同步");
        cancelSync.setOnClickListener(v -> cancelCurrentSync());
        cancelSyncButtons.add(cancelSync);
        LinearLayout.LayoutParams cancelLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        cancelLp.setMargins(0, 0, 0, dp(4));
        parent.addView(cancelSync, cancelLp);
        applySyncFeedback();
        applyScanFeedback();
    }

    private void applyScanFeedback() {
        boolean show = scanFeedbackText != null;
        for (TextView v : scanFeedbackViews) {
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) v.setText(scanFeedbackText);
        }
    }

    private void setScanFeedback(String text) {
        scanFeedbackText = text;
        applyScanFeedback();
    }

    private void applySyncFeedback() {
        boolean show = syncFeedbackText != null;
        for (TextView v : syncFeedbackViews) {
            v.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) v.setText(!inReader && !inSettingsPage
                    ? compactFeedback(syncFeedbackText)
                    : SyncStatusText.feedbackSummary(syncFeedbackText));
        }
        for (ProgressBar bar : syncProgressBars) {
            bar.setVisibility(show ? View.VISIBLE : View.GONE);
            bar.setProgress(syncFeedbackPercent);
        }
        for (Button b : manualSyncButtons) b.setEnabled(!manualSyncRunning);
        for (Button b : cancelSyncButtons) {
            b.setVisibility(manualSyncRunning
                    ? View.VISIBLE : View.GONE);
            boolean cancelling = currentSyncHandle != null
                    && currentSyncHandle.isCancelRequested();
            b.setEnabled(manualSyncRunning && !cancelling);
            b.setText(cancelling ? "正在取消同步…" : "取消同步");
        }
    }

    private void cancelCurrentSync() {
        if (!manualSyncRunning || currentSyncHandle == null) return;
        currentSyncHandle.cancel();
        SyncOperation.Info info = currentSyncHandle.info();
        setSyncFeedback(info.percent,
                "正在取消同步…（" + info.step + "）");
    }

    /** Running line naming the exact step; after 15s without
     *  progress it also says when the inactivity timeout will
     *  stop the wait, instead of counting up forever (Kang's
     *  245-second screenshot). */
    private String syncRunningText(SyncOperation.Info info) {
        if (info.cancelRequested)
            return "正在取消同步…（" + info.step + "）";
        String prefix = "單本下載".equals(info.kind)
                ? "下載中…" : "同步中…";
        long silentSec = info.silentSeconds(
                System.currentTimeMillis());
        if (silentSec >= 15)
            return prefix + "（" + info.step + "；已 " + silentSec
                    + " 秒無進展，60 秒將停止）";
        return prefix + "（" + info.step + "）";
    }

    /** Terminal sync/scan messages clear themselves after a few
     *  seconds (Kang: 首頁訊息不要常駐擾人); details stay in the
     *  settings sync section. Generation-guarded so a newer
     *  operation's message is never cleared by an older timer. */
    private void scheduleSyncFeedbackClear(int generation) {
        syncWatchdogHandler.postDelayed(() -> {
            if (generation == manualSyncGeneration
                    && !manualSyncRunning)
                setSyncFeedback(syncFeedbackPercent, null);
        }, FEEDBACK_CLEAR_MS);
    }

    private void scheduleScanFeedbackClear(int generation) {
        scanClearHandler.postDelayed(() -> {
            if (generation == scanGeneration && !localScanRunning)
                setScanFeedback(null);
        }, FEEDBACK_CLEAR_MS);
    }

    /** Library-home version of the sync result: one short line; the
     *  full diagnostic counts are in the settings sync section. */
    private static String compactFeedback(String text) {
        if (text == null) return "";
        String line = text;
        int cut = text.indexOf("（雲端資料夾列舉到");
        if (cut > 0) line = text.substring(0, cut) + "（詳情見設定）";
        else {
            cut = text.indexOf("（雲端 ");
            if (cut > 0 && text.startsWith("同步失敗"))
                line = text.substring(0, cut) + "（詳情見設定）";
        }
        // The Drive/SAF folder listing can stay stale and hide
        // other devices' progress files (v2.2 vc70, two-step
        // wording vc71): a finished sync shows the refresh steps
        // on the home line too, not only in the settings summary.
        if (line.startsWith("同步完成"))
            line += "\n" + SyncStatusText.CLOUD_DELAY_HINT;
        return line;
    }

    private void setSyncFeedback(int percent, String text) {
        syncFeedbackPercent = percent;
        syncFeedbackText = text;
        applySyncFeedback();
    }

    /** Full sync with visible progress (manual / opening / auto /
     *  scan-after all share this): bar + exact step while running,
     *  取消同步 button, 60-second inactivity timeout naming the
     *  stuck step, then a terminal line that clears itself after
     *  a few seconds (details stay in settings). A request that
     *  arrives while another operation runs queues one follow-up
     *  sync + its after-callback instead of being dropped. */
    private void runManualSync(Runnable after) {
        if (sync.getFolderUri() == null) return;
        if (manualSyncRunning) {
            queuePendingSync(after);
            SyncOperation.Info info = currentSyncHandle == null
                    ? null : currentSyncHandle.info();
            toast("同步仍在進行（"
                    + (info == null ? "處理中" : info.step)
                    + "），已排入下一次；可按「取消同步」停止目前同步");
            return;
        }
        startFullSync(after);
    }

    private void queuePendingSync(Runnable after) {
        pendingSyncQueued = true;
        if (after != null) pendingSyncAfters.add(after);
    }

    private void startFullSync(Runnable after) {
        saveProgress();
        startSyncOperation("同步",
                (handle, progress) -> sync.syncNow(handle, progress),
                result -> {
                    if (!inReader) refreshLibraryOrSettings();
                    if (after != null) after.run();
                });
    }

    private void startSyncOperation(String kind, SyncStarter starter,
                                    SyncTerminal terminal) {
        manualSyncRunning = true;
        currentSyncKind = kind;
        currentSyncTerminal = terminal;
        final SyncManager.SyncHandle handle = sync.newSyncHandle(kind);
        currentSyncHandle = handle;
        manualSyncStartedAt = System.currentTimeMillis();
        manualSyncLastStageAt = manualSyncStartedAt;
        final int generation = ++manualSyncGeneration;
        setSyncFeedback(5, syncRunningText(handle.info()));
        Runnable watchdog = new Runnable() {
            @Override public void run() {
                if (!manualSyncRunning
                        || generation != manualSyncGeneration)
                    return;
                SyncOperation.Info info = handle.info();
                manualSyncLastStageAt = info.lastActivityAt;
                String text = syncRunningText(info);
                if (info.percent != syncFeedbackPercent
                        || !text.equals(syncFeedbackText))
                    setSyncFeedback(info.percent, text);
                // Backup abandonment: SyncManager already returns
                // after the cancel grace, but if its caller thread
                // somehow never comes back the UI must not wait
                // forever either.
                if (info.cancelRequested
                        && info.cancelRequestedAt > 0
                        && System.currentTimeMillis()
                                - info.cancelRequestedAt >= 6000L) {
                    SyncManager.Result result = new SyncManager.Result();
                    result.timedOut = info.timedOut;
                    result.cancelled = !info.timedOut;
                    result.abandoned = true;
                    result.stuckStep = info.step;
                    result.status = (info.timedOut
                            ? "同步失敗：逾時，卡在「" + info.step
                                    + "」，已停止等待"
                            : "同步已取消：停在「" + info.step + "」")
                            + "。本機進度已保存，未完成的同步下次按"
                            + "「立即同步」會再試；雲端 App 仍未回應"
                            + "上一個操作，若重試仍卡住，請關閉重開"
                            + "軟體後再同步";
                    int forced = ++manualSyncGeneration;
                    finishSyncOperation(forced, result,
                            currentSyncTerminal);
                    return;
                }
                syncWatchdogHandler.postDelayed(this, 1000L);
            }
        };
        syncWatchdogHandler.postDelayed(watchdog, 1000L);
        new Thread(() -> {
            SyncManager.Result result;
            try {
                result = starter.run(handle,
                        (percent, stage) -> runOnUiThread(() -> {
                    if (generation == manualSyncGeneration
                            && manualSyncRunning) {
                        SyncOperation.Info info = handle.info();
                        String text = syncRunningText(info);
                        if (percent != syncFeedbackPercent
                                || !text.equals(syncFeedbackText))
                            setSyncFeedback(percent, text);
                    }
                }));
            } catch (Exception e) {
                result = new SyncManager.Result();
                result.status = "同步失敗：" + e.getMessage()
                        + "（本機進度已保存，請再按「立即同步」重試）";
            }
            final SyncManager.Result done = result;
            runOnUiThread(() -> finishSyncOperation(
                    generation, done, terminal));
        }).start();
    }

    private void finishSyncOperation(int generation,
                                     SyncManager.Result result,
                                     SyncTerminal terminal) {
        if (generation != manualSyncGeneration) return;
        manualSyncRunning = false;
        currentSyncHandle = null;
        currentSyncTerminal = null;
        lastSyncResult = result;
        String status = result.status;
        String time = new SimpleDateFormat("HH:mm:ss", Locale.TAIWAN)
                .format(new Date());
        if (result.cancelled || result.timedOut || result.busy) {
            setSyncFeedback(syncFeedbackPercent,
                    status != null && !status.isEmpty()
                            ? status : "同步已取消");
        } else if ("單本下載".equals(currentSyncKind)) {
            setSyncFeedback(100, result.ok ? status
                    : "下載失敗（點該書看原因）");
        } else if ("串流抓取".equals(currentSyncKind)) {
            setSyncFeedback(100, result.ok ? status
                    : "抓取失敗（點該書看原因）");
        } else if (result.ok && status != null
                && status.startsWith("已同步")
                && !result.downloadFailures.isEmpty()) {
            setSyncFeedback(100, "同步完成 ✓ " + time
                    + "，但仍有 " + result.downloadFailures.size()
                    + " 本未下載（點該書看原因）");
        } else if (result.ok && status != null
                && status.startsWith("已同步")) {
            setSyncFeedback(100, "同步完成 ✓ " + time + "（" + status + "）");
        } else {
            setSyncFeedback(100, status != null ? status : "同步失敗：未知錯誤");
        }
        scheduleSyncFeedbackClear(generation);
        refreshSyncViews();
        refreshLocalDirViews();
        applyRemoteProgressToCurrent();
        refreshHighlights();
        refreshBookmarkRibbon();
        if (inReader) refreshQuickPanel();
        if (terminal != null) terminal.onDone(result);
        // Queued follow-up sync: run it after a normal finish;
        // after cancel/timeout/busy only run its callbacks, so
        // cancelling really stops syncing until the user retries.
        if (pendingSyncQueued) {
            List<Runnable> afters = new ArrayList<>(pendingSyncAfters);
            pendingSyncQueued = false;
            pendingSyncAfters.clear();
            if (!result.cancelled && !result.timedOut && !result.busy
                    && sync.getFolderUri() != null) {
                startFullSync(() -> {
                    for (Runnable r : afters) r.run();
                });
            } else {
                for (Runnable r : afters) r.run();
            }
        }
    }

    /** After a sync, if the cloud had newer progress for the book being
     *  read, jump to it and tell the user (v1.6). Local-newer progress
     *  was already uploaded by the sync itself (newer wins). */
    private void applyRemoteProgressToCurrent() {
        if (!inReader || currentBook == null || loading) return;
        BookStore.Book stored = null;
        for (BookStore.Book b : store.load()) {
            if (b.id.equals(currentBook.id)
                    || (!b.hash.isEmpty() && b.hash.equals(currentBook.hash))) {
                stored = b;
                break;
            }
        }
        if (stored == null || stored.updatedAt <= currentBook.updatedAt)
            return;
        boolean modeChanged = stored.pdfReflow != currentBook.pdfReflow
                || !stored.format.equals(currentBook.format);
        currentBook.offset = stored.offset;
        currentBook.pdfPage = stored.pdfPage;
        currentBook.pdfTotal = stored.pdfTotal;
        // Comic spread basis (v1.18): the other device may count
        // logical (split on) or physical (split off / old version)
        // pages; map onto this device's basis by page identity.
        if (isComic() && comicSpreadMap != null) {
            currentBook.pdfPage = comicSpreadMap.convertStored(
                    stored.pdfPage, stored.pdfTotal, comicSplitSpread);
            currentBook.pdfTotal =
                    comicSpreadMap.total(comicSplitSpread);
        }
        currentBook.textLen = stored.textLen;
        currentBook.pdfReflow = stored.pdfReflow;
        currentBook.updatedAt = stored.updatedAt;
        currentBook.cloudFile = stored.cloudFile;
        // While streaming, keep reading the cache copy even
        // if a real local file appeared meanwhile (single
        // download / sync with the switch off); it is used
        // from the next open, and the cache copy is still
        // deleted on close as usual.
        if (!stored.uri.isEmpty()
                && streamingSessionBook == null)
            currentBook.uri = stored.uri;
        toast("已同步到其他裝置的進度");
        if (modeChanged) {
            openBook(currentBook);
        } else if (isPagedImage()) {
            if (isComic()) renderComicPage();
            else if (pdfRenderer != null
                    && currentBook.pdfPage < pdfRenderer.getPageCount())
                renderPdfPage();
            updateFooter();
        } else if (textView != null) {
            textView.goToOffset(currentBook.offset);
            updateFooter();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_ADD_ORIGINAL_FILES) {
            handleAddOriginalFiles(data);
            return;
        }
        if (data.getData() == null) return;
        Uri uri = data.getData();
        if (req == REQ_EXPORT_NOTES) {
            final String text = pendingNotesText;
            pendingNotesText = null;
            if (text == null) return;
            new Thread(() -> {
                boolean ok = false;
                try (OutputStream os = getContentResolver()
                        .openOutputStream(uri, "wt")) {
                    if (os != null) {
                        os.write(text.getBytes(
                                StandardCharsets.UTF_8));
                        ok = true;
                    }
                } catch (Exception ignored) {}
                final boolean done = ok;
                runOnUiThread(() -> toast(done
                        ? "筆記已匯出成文字檔"
                        : "匯出失敗，請換個位置再試"));
            }).start();
            return;
        }
        if (req == REQ_OPEN_BOOK) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            handlePickedBook(uri);
        } else if (req == REQ_IMPORT_FONT) {
            handlePickedFont(uri);
        } else if (req == REQ_ORIGINAL_DIR) {
            if (rejectIfLocalDirConflict(uri, true)) return;
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            boolean added = sync.addOriginalPath(uri);
            refreshLocalDirViews();
            toast(added ? "已加入原始書庫資料夾（唯讀）："
                    + sync.describeOriginalPath(uri)
                    : "這個資料夾已在原始書庫清單裡");
            // Explicitly adding a folder is a manual re-import,
            // same as adding files: previously deleted books
            // under it revive and show again. 漫畫完全不同步
            // only gates the cloud, never local scan/display.
            scanOriginalDirAsync(
                    Collections.singleton(uri.toString()),
                    sync.getFolderUri() != null, true);
            if (sync.getFolderUri() == null && !inReader)
                refreshLibraryOrSettings();
        } else if (req == REQ_LOCAL_SYNC_DIR) {
            if (rejectIfLocalDirConflict(uri, false)) return;
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            sync.setLocalSyncDirUri(uri);
            refreshLocalDirViews();
            toast("已設定本地同步目錄：" + sync.describeLocalSyncDir()
                    + "（之後下載的書存這裡；既有書籍留在原處）");
            if (!inReader) refreshLibraryOrSettings();
        } else if (req == REQ_SYNC_FOLDER) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            sync.setFolderUri(uri);
            refreshCloudButtons();
            if (pendingAutoSync) {
                pendingAutoSync = false;
                setAutoSync(true);
            }
            String expected = pendingExpectedCloud;
            pendingExpectedCloud = null;
            String actual = SyncManager.cloudNameForAuthority(uri.getAuthority());
            if (expected != null && !SyncManager.CLOUD_OTHER.equals(expected)
                    && !expected.equals(actual)) {
                String actualDesc = actual != null ? actual
                        : "其他來源（" + uri.getAuthority() + "）";
                new AlertDialog.Builder(this)
                        .setTitle("選到的不是 " + expected)
                        .setMessage("你剛才選的資料夾屬於「" + actualDesc + "」，不是 "
                                + expected + "。\n\n保留的話，閱讀進度會同步到「"
                                + actualDesc + "」。")
                        .setPositiveButton("保留並同步", (d, w) -> {
                            toast("已設定同步到 " + actualDesc + "，開始同步…");
                            runManualSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
                        })
                        .setNegativeButton("重新選擇", (d, w) -> pickSyncFolder(expected))
                        .show();
            } else {
                toast("已設定同步到 " + (actual != null ? actual : "所選資料夾")
                        + "，開始同步…");
                refreshSyncViews();
                runManualSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
            }
        }
    }

    /** Multi-selected files -> accumulate into the original path
     *  list (each read-only), then scan (explicitly re-added files
     *  revive deleted books) and sync so uploads cover them. */
    private void handleAddOriginalFiles(Intent data) {
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null && !uris.contains(u)) uris.add(u);
            }
        }
        if (data.getData() != null && !uris.contains(data.getData()))
            uris.add(data.getData());
        int added = 0, duplicate = 0, rejected = 0;
        Set<String> revive = new HashSet<>();
        for (Uri uri : uris) {
            String name = sync.describeOriginalPath(uri);
            String format = BookFormats.fromName(name);
            if (format.isEmpty())
                format = BookFormats.fromMime(
                        getContentResolver().getType(uri));
            if (format.isEmpty() || "doc".equals(format)
                    || BookFormats.isSystemLogFile(name)
                    || sync.localDirConflict(uri, true) != null) {
                rejected++;
                continue;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            if (sync.addOriginalPath(uri)) {
                added++;
                revive.add(uri.toString());
            } else {
                duplicate++;
                revive.add(uri.toString());
            }
        }
        refreshLocalDirViews();
        StringBuilder msg = new StringBuilder();
        if (added > 0) msg.append("已加入 ").append(added).append(" 個檔案到原始書庫");
        if (duplicate > 0) msg.append(msg.length() > 0 ? "；" : "")
                .append(duplicate).append(" 個已在清單裡");
        if (rejected > 0) msg.append(msg.length() > 0 ? "；" : "")
                .append(rejected).append(" 個不支援或與本地同步目錄重疊，未加入");
        toast(msg.length() > 0 ? msg.toString() : "沒有加入任何檔案");
        if (added > 0 || duplicate > 0)
            scanOriginalDirAsync(revive, sync.getFolderUri() != null, true);
        else if (!inReader) refreshLibraryOrSettings();
    }

    private void handlePickedBook(Uri uri) {
        String name = "未命名書籍";
        long size = 0;
        Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
        if (c != null) {
            if (c.moveToFirst()) {
                if (!c.isNull(0)) name = c.getString(0);
                if (!c.isNull(1)) size = c.getLong(1);
            }
            c.close();
        }
        String format = BookFormats.fromName(name);
        if (format.isEmpty())
            format = BookFormats.fromMime(getContentResolver().getType(uri));
        if (format.isEmpty()) {
            toast("不支援的檔案格式。支援：EPUB、PDF、TXT、MOBI、AZW3、FB2、"
                    + "DOCX、HTML、Markdown、RTF，漫畫 CBZ/CBR/CB7/ZIP/RAR/7z");
            return;
        }
        if ("doc".equals(format)) {
            toast("舊版 DOC 尚未支援，請先另存為 DOCX、EPUB 或 PDF");
            return;
        }
        if (BookFormats.isSystemLogFile(name)) {
            toast("這是系統錯誤記錄檔，不是書籍，未加入書庫");
            return;
        }
        String baseTitle = BookFormats.stripExtension(name);
        // v1.6: identity is the content SHA-256 (background thread so a
        // large book does not freeze the UI). Match an existing record
        // by hash first, then by legacy title+size id (migration), so
        // progress from older versions / other devices is kept.
        toast("開啟書籍中…");
        final long bookSize = size;
        final String bookFormat = format;
        new Thread(() -> {
            String hash = "";
            try (InputStream is = openBookStream(uri.toString())) {
                hash = SyncCore.sha256Hex(is);
            } catch (Exception ignored) {}
            final String contentHash = hash;
            runOnUiThread(() -> {
                BookStore.Book book = null;
                String legacyId = BookStore.makeId(baseTitle, bookSize);
                for (BookStore.Book b : store.load()) {
                    if (!contentHash.isEmpty()
                            && contentHash.equals(b.hash)) { book = b; break; }
                    if (b.id.equals(legacyId)
                            || legacyId.equals(b.legacyId)) book = b;
                }
                if (book == null) {
                    book = new BookStore.Book();
                    book.id = contentHash.isEmpty() ? legacyId : contentHash;
                    book.title = baseTitle;
                }
                if (!contentHash.isEmpty()) {
                    SyncCore.Record r = book.toRecord();
                    SyncCore.applyHash(r, contentHash);
                    book.applyRecord(r);
                }
                if (book.legacyId.isEmpty()) book.legacyId = legacyId;
                // Manual re-open/import revives a deleted book and
                // propagates the revival on next sync.
                store.restoreTombstone(book.toRecord(),
                        System.currentTimeMillis());
                book.uri = uri.toString();
                // Parent folder (when the provider id is
                // path-like) so an episode-only comic title
                // can group under its series folder name.
                if (book.sourceFolder.isEmpty()) {
                    try {
                        book.sourceFolder = ComicSeries
                                .usableFolderName(SyncManager
                                .parentFolderOfDocId(DocumentsContract
                                .getDocumentId(uri)));
                    } catch (Exception ignored) {}
                }
                try {
                    if (BookFormats.comicFolderOfFilePath(
                            DocumentsContract.getDocumentId(uri)))
                        book.comicFolder = true;
                } catch (Exception ignored) {}
                book.format = bookFormat;
                book.size = bookSize;
                // v1.10: a newly picked book with zero progress gets
                // NO fresh timestamp, or it would outrank the same
                // book's real progress already in the cloud. The
                // first actual page turn stamps it.
                store.upsert(book);
                openBook(book);
            });
        }).start();
    }

    // ---------- reader ----------
    private boolean isPdfOriginal() {
        return currentBook != null && currentBook.format.equals("pdf") && !currentBook.pdfReflow;
    }

    private boolean isComic() {
        return currentBook != null && (BookFormats.isComic(currentBook.format)
                || imageBookComic);
    }

    private static boolean isMobiFormat(String format) {
        return "mobi".equals(format) || "azw".equals(format)
                || "azw3".equals(format);
    }

    /** Seekable channel for a book uri (file:// or SAF fd), for
     *  streaming MOBI reads. Caller closes the fd. */
    private FileChannel bookChannel(ParcelFileDescriptor fd) {
        return new FileInputStream(fd.getFileDescriptor()).getChannel();
    }

    /** Image-page reading: PDF original mode or comic archive. Page
     *  state lives in Book.pdfPage/pdfTotal for both. */
    private boolean isPagedImage() {
        return isPdfOriginal() || isComic();
    }

    private int pagedImageTotal() {
        if (isComic()) {
            // Logical pages while spread splitting is on (v1.18).
            if (comicSpreadMap != null)
                return Math.max(1, comicSpreadMap.total(comicSplitSpread));
            return comicPages != null ? comicPages.size()
                    : Math.max(1, currentBook.pdfTotal);
        }
        if (pdfRenderer != null) return pdfRenderer.getPageCount();
        return Math.max(1, currentBook.pdfTotal);
    }

    /** Physical image index + half (ComicSpread.WHOLE/LEFT/RIGHT)
     *  behind the current comic logical page. */
    private int comicPhysicalPage(int logical) {
        if (comicSplitSpread && comicSpreadMap != null)
            return comicSpreadMap.physicalOf(logical);
        return logical;
    }

    private int comicHalf(int logical) {
        if (comicSplitSpread && comicSpreadMap != null)
            return comicSpreadMap.halfOf(logical);
        return ComicSpread.WHOLE;
    }

    /** Open a library book, computing its content hash first if this
     *  record predates v1.6 (migration keeps legacyId + progress). */
    private void ensureHashThenOpen(BookStore.Book book) {
        if (!book.hash.isEmpty() || book.uri.isEmpty()) {
            openBook(book);
            return;
        }
        toast("開啟書籍中…");
        new Thread(() -> {
            try (InputStream is = openBookStream(book.uri)) {
                String hash = SyncCore.sha256Hex(is);
                SyncCore.Record r = book.toRecord();
                SyncCore.applyHash(r, hash);
                book.applyRecord(r);
                store.upsert(book);
            } catch (Exception ignored) {}
            runOnUiThread(() -> openBook(book));
        }).start();
    }

    /** Open a book stream for SAF content:// and downloaded file:// uris. */
    private InputStream openBookStream(String uri) throws Exception {
        Uri u = Uri.parse(uri);
        if ("file".equals(u.getScheme()))
            return new FileInputStream(new File(u.getPath()));
        InputStream is = getContentResolver().openInputStream(u);
        if (is == null) throw new IOException("無法開啟書籍檔案");
        return is;
    }

    private ParcelFileDescriptor openBookFd(String uri) throws Exception {
        Uri u = Uri.parse(uri);
        if ("file".equals(u.getScheme()))
            return ParcelFileDescriptor.open(new File(u.getPath()),
                    ParcelFileDescriptor.MODE_READ_ONLY);
        return getContentResolver().openFileDescriptor(u, "r");
    }

    private void openBook(BookStore.Book book) {
        // Switching away from a streamed book: save its
        // progress, then delete its cache copy. Reopening the
        // same streamed book (PDF mode switch, synced-progress
        // mode change) keeps the session and the cache file.
        if (streamingSessionBook != null
                && book != streamingSessionBook) {
            flushStats();
            saveProgress();
            clearStreamingSession();
        }
        // v1.12: adopt the newest stored record for this book before
        // restoring, so a stale library snapshot (or duplicate copy)
        // cannot resurrect old progress on close/sync.
        for (BookStore.Book b : store.load()) {
            if (!SyncCore.sameBook(book.toRecord(),
                    b.toRecord())) continue;
            if (b.updatedAt > book.updatedAt) {
                String uri = book.uri;
                book.applyRecord(b.toRecord());
                if (!uri.isEmpty()) book.uri = uri;
            }
            // Marks can be newer than the progress record
            // (marked on another device without reading).
            if (b.marksUpdatedAt > book.marksUpdatedAt) {
                book.finished = b.finished;
                book.favorite = b.favorite;
                book.marksUpdatedAt = b.marksUpdatedAt;
            }
            break;
        }
        stopTts(false);
        flushStats();
        currentBook = book;
        imageBookComic = false;
        statsLastTickAt = System.currentTimeMillis();
        statsLastActivityAt = statsLastTickAt;
        statsHandler.removeCallbacks(statsTick);
        statsHandler.postDelayed(statsTick, 30 * 1000L);
        currentToc = new ArrayList<>();
        tocSourceNote = "";
        progressUserMoved = false;
        inReader = true;
        pdfZoom = 1f;
        pagePanX = 0f; pagePanY = 0f;
        buildReaderUi();
        if (isPdfOriginal()) {
            setupPdfOriginal();
        } else if (isComic()) {
            loadComic();
        } else {
            loadTextBook();
        }
        maybeShowCoverPage(book);
        applyLight(false);
        scheduleAutoTurn();
        startSleepTimer();
    }

    /**
     * Cover as first page (v2.1): only for a book opened with no
     * progress. The cover loads in the background; a book with no
     * real cover keeps the original behaviour (straight to text).
     * Showing the cover is not progress: nothing is saved or
     * stamped until the user actually turns into the text.
     */
    private void maybeShowCoverPage(BookStore.Book book) {
        if (book == null || book.uri == null || book.uri.isEmpty())
            return;
        if (!ProgressCore.shouldShowCoverPage(book.format,
                book.pdfReflow, book.offset, book.pdfPage))
            return;
        final ImageView view = coverPageView;
        if (view == null) return;
        final String key = CoverExtractor.cacheKey(book.hash,
                book.title, book.size, book.format);
        coverExecutor.execute(() -> {
            Bitmap bmp;
            try {
                bmp = coverBitmap(book, key, 1080);
            } catch (OutOfMemoryError oom) {
                bmp = null;
            }
            if (bmp == null) return; // no cover: original behaviour
            final Bitmap result = bmp;
            runOnUiThread(() -> {
                // Still the same book, still at the start, and the
                // reader UI was not rebuilt (image-comic switch).
                if (currentBook != book || coverPageView != view)
                    return;
                if (imageBookComic || isPagedImage()) return;
                if (!ProgressCore.shouldShowCoverPage(book.format,
                        book.pdfReflow, book.offset, book.pdfPage))
                    return;
                view.setImageBitmap(result);
                view.setVisibility(View.VISIBLE);
                coverPageShowing = true;
                coverPageAvailable = true;
                updateFooter();
            });
        });
    }

    private void hideCoverPage() {
        coverPageShowing = false;
        if (coverPageView != null)
            coverPageView.setVisibility(View.GONE);
    }

    private void buildReaderUi() {
        syncStatusViews.clear();
        syncDetailViews.clear();
        syncDetailButtons.clear();
        openSyncFolderButtons.clear();
        localDirStatusViews.clear();
        localDirListViews.clear();
        duplicateStatusViews.clear();
        duplicateCheckButtons.clear();
        duplicateCleanupButtons.clear();
        autoSyncButtons.clear();
        comicNoSyncButtons.clear();
        streamingButtons.clear();
        cloudButtons.clear();
        cloudButtonNames.clear();
        manualSyncButtons.clear();
        cancelSyncButtons.clear();
        syncProgressBars.clear();
        syncFeedbackViews.clear();
        scanFeedbackViews.clear();
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        readerRoot = root;
        currentRawText = null;
        coverPageShowing = false;
        coverPageAvailable = false;

        textView = new PagedTextView(this);
        textView.setTypeface(currentTypeface());
        textView.setFontSizePx(spToPx(fontSp));
        textView.setVertical(vertical);
        applyTextLayout();
        textView.setListener(new PagedTextView.Listener() {
            @Override public void onTap(float xFrac, float yFrac) { handleTap(xFrac, yFrac); }
            @Override public void onPageChanged(int offset, int page,
                                                int total,
                                                boolean userInitiated) {
                // v1.10: only an explicit page turn/jump is progress.
                // Opening a book, repagination (font/layout/rotation)
                // and applying synced progress snap the offset to a
                // page start; saving that with a fresh timestamp made
                // a just-opened book outrank the other device's real
                // progress. Keep the stored anchor offset untouched.
                if (userInitiated)
                    statsLastActivityAt =
                            System.currentTimeMillis();
                if (currentBook != null && !loading && userInitiated
                        && currentBook.offset != offset) {
                    currentBook.offset = offset;
                    progressUserMoved = true;
                    currentBook.updatedAt = System.currentTimeMillis();
                    store.upsert(currentBook);
                    if (offset > 0) hideCoverPage();
                }
                updateFooter();
            }
            @Override public void onSelection(int start, int end) {
                showHighlightChoice(start, end);
            }
        });
        // v1.16: reading area and bottom bar are stacked, not
        // overlaid. The old fixed 88dp bottom margin assumed the
        // bar never grew taller, but the footer wraps to two lines
        // when the page count/title get longer (e.g. after a font
        // size change); the bar's opaque background then covered
        // the bottom strip of the text view and clipped the last
        // glyph of every vertical column. Stacking gives the text
        // view exactly the height above the bar, whatever the
        // bar's real height, and onSizeChanged repaginates.
        LinearLayout readerColumn = new LinearLayout(this);
        readerColumn.setOrientation(LinearLayout.VERTICAL);
        root.addView(readerColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        FrameLayout readingArea = new FrameLayout(this);
        readerColumn.addView(readingArea, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        readingArea.addView(textView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        pdfImage = new ImageView(this);
        pdfImage.setBackgroundColor(Color.WHITE);
        pdfImage.setScaleType(ImageView.ScaleType.FIT_XY);
        pdfImage.setVisibility(View.GONE);
        // Pinch zoom + pan + double-tap for paged images (PDF
        // original and comics share this). Single tap is confirmed
        // (delayed ~double-tap window) so a double-tap zoom toggle
        // never also turns two pages; a drag beyond touch slop pans
        // when zoomed and never taps; pinch never taps. Volume keys
        // are untouched (onKeyDown).
        final ScaleGestureDetector scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector d) {
                        applyPinchZoom(d.getFocusX(), d.getFocusY(),
                                pdfZoom * d.getScaleFactor());
                        return true;
                    }
                    @Override public void onScaleEnd(ScaleGestureDetector d) {
                        if (pdfZoom <= ZoomMath.FIT_EPSILON) {
                            pdfZoom = 1f; pagePanX = 0f; pagePanY = 0f;
                        }
                        refreshPagedImageAfterZoom();
                    }
                });
        final GestureDetector tapDetector = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(MotionEvent e) { return true; }
                    @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                        float xFrac = pdfImage.getWidth() > 0
                                ? e.getX() / pdfImage.getWidth() : 0.5f;
                        float yFrac = pdfImage.getHeight() > 0
                                ? e.getY() / pdfImage.getHeight() : 0.5f;
                        handleTap(xFrac, yFrac);
                        return true;
                    }
                    @Override public boolean onDoubleTap(MotionEvent e) {
                        toggleDoubleTapZoom(e.getX(), e.getY());
                        return true;
                    }
                });
        final float touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final float[] lastTouch = new float[2];
        final boolean[] panning = {false};
        pdfImage.setOnTouchListener((v, ev) -> {
            scaleDetector.onTouchEvent(ev);
            if (scaleDetector.isInProgress() || ev.getPointerCount() > 1) {
                panning[0] = false;
                return true; // pinch: no tap, no pan, no page turn
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY();
                    panning[0] = false;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (pdfZoom > ZoomMath.FIT_EPSILON) {
                        float dx = ev.getX() - lastTouch[0];
                        float dy = ev.getY() - lastTouch[1];
                        if (panning[0] || Math.hypot(dx, dy) > touchSlop) {
                            panning[0] = true;
                            pagePanX += dx; pagePanY += dy;
                            clampPagePan();
                            scheduleZoomRender();
                        }
                    }
                    lastTouch[0] = ev.getX(); lastTouch[1] = ev.getY();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (panning[0]) { panning[0] = false; renderPagedImage(); return true; }
                    break;
            }
            tapDetector.onTouchEvent(ev);
            return true;
        });
        readingArea.addView(pdfImage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Cover page overlay (v2.1): above text/paged image,
        // below floating button and settings (added to root
        // later). Taps use the normal zones: forward enters the
        // text, centre opens settings, back stays on the cover.
        coverPageView = new ImageView(this);
        coverPageView.setBackgroundColor(Color.WHITE);
        coverPageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        coverPageView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        coverPageView.setVisibility(View.GONE);
        coverPageView.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP) {
                float xFrac = v.getWidth() > 0
                        ? ev.getX() / v.getWidth() : 0.5f;
                float yFrac = v.getHeight() > 0
                        ? ev.getY() / v.getHeight() : 0.5f;
                handleTap(xFrac, yFrac);
            }
            return true;
        });
        readingArea.addView(coverPageView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Bottom bar: draggable progress bar + status footer. It sits
        // below the reading area (v1.16, see above) and consumes its
        // own touches, so dragging it never triggers tap-to-turn-page.
        // Assign the field (not a local): progressBarTop() reads it
        // to keep the floating button above this bar. A local shadow
        // left it pointing at the library bottom bar, whose taller
        // height pushed the button needlessly far up (v1.15).
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(Color.WHITE);
        progressBar = new SeekBar(this);
        // v2.2 (Kang approved mockup): top/bottom whitespace
        // around the progress bar cut to a third, tight against
        // the page-number row, giving the height back to the
        // text. Horizontal drag range (side padding) unchanged.
        progressBar.setMinHeight(dp(44));
        progressBar.setPadding(dp(20), dp(2), dp(20), dp(0));
        progressBar.setProgressTintList(ColorStateList.valueOf(Color.BLACK));
        progressBar.setThumbTintList(ColorStateList.valueOf(Color.BLACK));
        progressBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                int total = progressTotalPages();
                int pct = total <= 1 ? 100 : (int) Math.round(prog * 100.0 / (total - 1));
                footer.setText("跳到第 " + (prog + 1) + " / " + total + " 頁（" + pct + "%）");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { seekDragging = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seekDragging = false;
                jumpToPage(sb.getProgress());
            }
        });
        bottomBar.addView(progressBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        footer = new TextView(this);
        footer.setTextSize(13);
        footer.setTextColor(Color.DKGRAY);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(dp(8), dp(0), dp(8), dp(2));
        // Double-tap the centred page display to jump to a typed page
        // number (v1.9). A single tap does nothing (and never turns a
        // page: the footer is outside the reading views).
        footer.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP) {
                long now = System.currentTimeMillis();
                if (now - footerLastTapAt < 400) {
                    footerLastTapAt = 0;
                    showPageJumpDialog();
                } else {
                    footerLastTapAt = now;
                }
            }
            return true;
        });
        bottomBar.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        readerColumn.addView(bottomBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // Floating quick button + quick panel (v1.9), reader only.
        // Added before the settings panel so settings cover them;
        // setSettingsVisible also hides the button explicitly.
        buildFloatingQuick(root);

        // Bookmark ribbon: top-right, margin-confined (never over
        // body text), hidden unless this page has a bookmark.
        // Added before the settings panel so settings cover it.
        bookmarkRibbon = new BookmarkRibbonView();
        bookmarkRibbon.setVisibility(View.GONE);
        bookmarkRibbon.setOnClickListener(
                v -> confirmRemoveCurrentBookmarks());
        FrameLayout.LayoutParams ribbonLp = new FrameLayout.LayoutParams(
                dp(44), dp(20), Gravity.TOP | Gravity.END);
        root.addView(bookmarkRibbon, ribbonLp);

        settingsPanel = buildSettingsPanel(false);
        settingsPanel.setVisibility(View.GONE);
        root.addView(settingsPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Warmth overlay on top (non-clickable, touches pass through) so the
        // cold/warm adjustment is visible immediately, even with the
        // settings panel open.
        warmthOverlay = new View(this);
        warmthOverlay.setClickable(false);
        warmthOverlay.setFocusable(false);
        root.addView(warmthOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        applyEyeCare();
        scheduleEyeCareCheck();
        setContentView(root);
        updateFooter();
    }

    /**
     * Map a tap to -1 (prev page), 0 (center: settings) or +1 (next page)
     * using the user's tap-zone setting. Auto mode keeps the v1.1 behaviour:
     * horizontal layout right=next, vertical layout left=next. A user-chosen
     * mode (1-4) is honoured as-is and no longer flips with the layout.
     * The reading views stop above the bottom progress bar, so the bottom
     * tap zone never overlaps the progress bar or the status footer.
     */
    private int tapZone(float xFrac, float yFrac) {
        int mode = tapMode;
        if (mode == 0) mode = (vertical && !isComic()) ? 2 : 1;
        switch (mode) {
            case 1: // left/right: right = next
                return xFrac < 0.3f ? -1 : (xFrac > 0.7f ? 1 : 0);
            case 2: // left/right: left = next
                return xFrac < 0.3f ? 1 : (xFrac > 0.7f ? -1 : 0);
            case 3: // top/bottom: bottom = next
                return yFrac < 0.3f ? -1 : (yFrac > 0.7f ? 1 : 0);
            case 4: // top/bottom: top = next
                return yFrac < 0.3f ? 1 : (yFrac > 0.7f ? -1 : 0);
            default:
                return 0;
        }
    }

    // ---------- v1.9: typography, floating quick panel, S2T, page jump ----------

    /** Effective margin in px (v1.18, Kang): top/left/right keep
     *  the 20dp base (top 0 felt too close to the edge; sides keep
     *  the floating button off the text), bottom setting as-is
     *  (0 = flush above the progress bar; the v1.16 glyph-box fit
     *  keeps it unclipped). */
    private int effMarginPx(int settingDp, int baseDp) {
        return dp(ReaderLayout.effectiveMarginDp(settingDp, baseDp));
    }

    /** Pushes letter/line spacing + margins into the text view. */
    private void applyTextLayout() {
        if (textView == null) return;
        textView.setTextLayout(letterSpacingEm, lineSpacing,
                effMarginPx(marginLeftDp, ReaderLayout.MARGIN_SIDE_BASE_DP),
                effMarginPx(marginTopDp, ReaderLayout.MARGIN_TOP_BASE_DP),
                effMarginPx(marginRightDp, ReaderLayout.MARGIN_SIDE_BASE_DP),
                effMarginPx(marginBottomDp, ReaderLayout.MARGIN_BOTTOM_BASE_DP));
        refreshBookmarkRibbon();
    }

    /** Margins also inset PDF-original and comic pages (v1.9). */
    private void applyMarginsToPagedImage() {
        if (!isPagedImage()) return;
        if (isComic()) renderComicPage(); else renderPdfPage();
        refreshBookmarkRibbon();
    }

    private void setSettingsVisible(boolean visible) {
        if (settingsPanel == null) return;
        if (visible) {
            // The quick panel may have changed font/layout/S2T since
            // this panel was built; re-sync its controls before show.
            if (settingsFontBar != null)
                settingsFontBar.setProgress((int) fontSp - 14);
            if (settingsFontLabelRefresh != null)
                settingsFontLabelRefresh.run();
            if (settingsVerticalRefresh != null)
                settingsVerticalRefresh.run();
            if (settingsS2tRefresh != null) settingsS2tRefresh.run();
            if (fontPreviewRefresh != null) fontPreviewRefresh.run();
            if (quickOverlay != null)
                quickOverlay.setVisibility(View.GONE);
        }
        settingsPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (floatBtn != null)
            floatBtn.setVisibility(visible ? View.GONE : View.VISIBLE);
        if (visible) {
            if (bookmarkRibbon != null)
                bookmarkRibbon.setVisibility(View.GONE);
        } else {
            refreshBookmarkRibbon();
        }
    }

    /** Shared by settings slider and quick panel so both stay in sync. */
    private void applyFontSp(float sp) {
        fontSp = Math.max(14f, Math.min(40f, sp));
        saveSettings();
        if (!isPagedImage() && textView != null)
            textView.setFontSizePx(spToPx(fontSp));
        refreshQuickPanel();
    }

    // ---------- font selection (built-in + imported) ----------
    private File fontsDir() {
        File d = new File(getFilesDir(), "fonts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** Imported font files currently in app-internal fonts/, sorted. */
    private List<File> importedFontFiles() {
        List<File> out = new ArrayList<>();
        File[] kids = fontsDir().listFiles();
        if (kids != null) for (File f : kids)
            if (f.isFile() && FontChoice.isSupportedFontFileName(f.getName()))
                out.add(f);
        Collections.sort(out, (a, b) -> a.getName()
                .compareToIgnoreCase(b.getName()));
        return out;
    }

    /**
     * Typeface for the current choice, cached. Imported file that
     * vanished or no longer parses falls back to the system default
     * (choice id is kept, so re-importing the same name revives it).
     * Missing glyphs fall back to the system font at draw time.
     */
    private android.graphics.Typeface currentTypeface() {
        if (cachedTypeface != null
                && fontChoiceId.equals(cachedTypefaceId))
            return cachedTypeface;
        android.graphics.Typeface tf = android.graphics.Typeface.DEFAULT;
        String family = FontChoice.builtinFamily(fontChoiceId);
        String fileName = FontChoice.importedFileName(fontChoiceId);
        try {
            if (family != null && !family.equals("default")) {
                tf = android.graphics.Typeface.create(family,
                        android.graphics.Typeface.NORMAL);
            } else if (fileName != null) {
                File f = new File(fontsDir(), fileName);
                if (f.isFile()) {
                    android.graphics.Typeface loaded =
                            android.graphics.Typeface.createFromFile(f);
                    if (loaded != null) tf = loaded;
                }
            }
        } catch (Throwable t) {
            tf = android.graphics.Typeface.DEFAULT;
        }
        cachedTypeface = tf;
        cachedTypefaceId = fontChoiceId;
        return tf;
    }

    /** Switch font: anchored repagination keeps the reading
     *  position; preview follows via fontPreviewRefresh. */
    private void applyFontChoice(String id) {
        fontChoiceId = id;
        cachedTypeface = null;
        cachedTypefaceId = null;
        saveSettings();
        if (textView != null && !isPagedImage())
            textView.setTypeface(currentTypeface());
        if (fontPreviewRefresh != null) fontPreviewRefresh.run();
    }

    private void pickFontFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        // Font MIME types vary by provider; validate by extension
        // + magic bytes + Typeface load after picking instead.
        i.setType("*/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(i, REQ_IMPORT_FONT);
    }

    /**
     * Copy a picked TTF/OTF/TTC into app-internal fonts/ (never the
     * original library), validate magic bytes and that Typeface can
     * load it, then select it. Imported fonts do not sync to the
     * cloud. TTC loads its first face only.
     */
    private void handlePickedFont(Uri uri) {
        String name = "font.ttf";
        Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
        if (c != null) {
            if (c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
            c.close();
        }
        final String displayName = name;
        if (!FontChoice.isSupportedFontFileName(displayName)) {
            toast("只支援 TTF／OTF／TTC 字體檔：" + displayName);
            return;
        }
        toast("匯入字體中…");
        new Thread(() -> {
            String error = null;
            String storedName = null;
            File tmp = new File(fontsDir(), ".importing.tmp");
            try (InputStream is = getContentResolver().openInputStream(uri);
                 OutputStream os = new FileOutputStream(tmp)) {
                if (is == null) throw new IOException("無法開啟字體檔案");
                byte[] buf = new byte[65536];
                long total = 0;
                int n;
                byte[] head = new byte[4];
                int headLen = 0;
                while ((n = is.read(buf)) > 0) {
                    if (headLen < 4) {
                        int take = Math.min(4 - headLen, n);
                        System.arraycopy(buf, 0, head, headLen, take);
                        headLen += take;
                    }
                    total += n;
                    if (total > 64L * 1024 * 1024)
                        throw new IOException("字體檔超過 64MB");
                    os.write(buf, 0, n);
                }
                os.flush();
                if (!FontChoice.hasFontMagic(head))
                    throw new IOException("不是有效的字體檔（檔頭不符）");
            } catch (Exception e) {
                error = e.getMessage();
            }
            if (error == null) {
                try {
                    android.graphics.Typeface tf =
                            android.graphics.Typeface.createFromFile(tmp);
                    if (tf == null) error = "字體無法載入";
                } catch (Throwable t) {
                    error = "字體無法載入：" + t.getClass().getSimpleName();
                }
            }
            if (error == null) {
                Set<String> existing = new HashSet<>();
                for (File f : importedFontFiles()) existing.add(f.getName());
                storedName = FontChoice.dedupeFileName(
                        FontChoice.sanitizeFileName(displayName), existing);
                if (!tmp.renameTo(new File(fontsDir(), storedName))) {
                    error = "存入 App 字體目錄失敗";
                    storedName = null;
                }
            }
            if (error != null && tmp.exists()) tmp.delete();
            final String err = error;
            final String stored = storedName;
            runOnUiThread(() -> {
                if (err != null) {
                    toast("匯入字體失敗：" + err);
                    return;
                }
                applyFontChoice(FontChoice.PREFIX_FILE + stored);
                toast("已匯入並套用字體：" + stored
                        + "（只存這台裝置，不同步雲端）");
                rebuildSettingsPanel();
            });
        }).start();
    }

    private void confirmDeleteImportedFont(File f) {
        new AlertDialog.Builder(this)
                .setTitle("刪除匯入字體")
                .setMessage("刪除「" + f.getName() + "」？\n"
                        + "只刪這台裝置 App 內的副本，原始檔案不受影響。")
                .setPositiveButton("刪除", (d, w) -> {
                    boolean wasSelected = fontChoiceId.equals(
                            FontChoice.PREFIX_FILE + f.getName());
                    if (wasSelected)
                        applyFontChoice(FontChoice.DEFAULT_ID);
                    boolean ok = f.delete();
                    toast(ok ? "已刪除字體：" + f.getName()
                            : "刪除失敗：" + f.getName());
                    rebuildSettingsPanel();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** Rebuild the settings UI in place (font import/delete change
     *  the list), preserving reader vs library context. */
    private void rebuildSettingsPanel() {
        if (inReader && readerRoot != null && settingsPanel != null) {
            int idx = readerRoot.indexOfChild(settingsPanel);
            boolean wasVisible =
                    settingsPanel.getVisibility() == View.VISIBLE;
            readerRoot.removeView(settingsPanel);
            settingsPanel = buildSettingsPanel(false);
            settingsPanel.setVisibility(
                    wasVisible ? View.VISIBLE : View.GONE);
            readerRoot.addView(settingsPanel, Math.max(0, idx),
                    new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
        } else if (inSettingsPage) {
            showSettingsPage();
        }
    }

    private void applyVertical(boolean toVertical) {
        if (toVertical == vertical) { refreshQuickPanel(); return; }
        vertical = toVertical;
        saveSettings();
        if (!isPagedImage() && textView != null)
            textView.setVertical(vertical);
        if (fontPreviewRefresh != null) fontPreviewRefresh.run();
        if (settingsVerticalRefresh != null) settingsVerticalRefresh.run();
        refreshQuickPanel();
        updateFooter();
    }

    private S2TConverter s2t() throws Exception {
        if (s2tConverter == null) {
            try (InputStream is = getAssets().open("s2t.txt");
                 Reader r = new InputStreamReader(is,
                         StandardCharsets.UTF_8)) {
                s2tConverter = S2TConverter.parse(r);
            }
        }
        return s2tConverter;
    }

    /** Display text for a raw book text under the current S2T setting.
     *  Call off the UI thread for whole books. */
    private String displayText(String raw) {
        if (!s2tEnabled || raw == null) return raw;
        try {
            return s2t().convert(raw);
        } catch (Exception e) {
            return raw;
        }
    }

    private void applyS2tEnabled(boolean on) {
        if (on == s2tEnabled) { refreshQuickPanel(); return; }
        s2tEnabled = on;
        saveSettings();
        if (settingsS2tRefresh != null) settingsS2tRefresh.run();
        refreshQuickPanel();
        // Re-render current text book in place, anchored at the same
        // character offset (conversion preserves length, so the
        // progress anchor does not move). PDF original / comics are
        // images and cannot be converted (noted in the UI).
        if (isPagedImage() || currentRawText == null || loading
                || textView == null) return;
        final String raw = currentRawText;
        final int offset = textView.getCurrentOffset();
        final int gen = ++s2tGeneration;
        final BookStore.Book book = currentBook;
        new Thread(() -> {
            String shown = displayText(raw);
            runOnUiThread(() -> {
                if (gen != s2tGeneration || currentBook != book
                        || currentRawText != raw) return;
                textView.setBookText(shown, offset);
                updateFooter();
            });
        }).start();
    }

    /** Builds the translucent draggable floating button and its quick
     *  panel overlay inside the reader root (v1.9). Reader only: the
     *  library screen never builds these. */
    private void buildFloatingQuick(FrameLayout root) {
        // Quick panel overlay first (under the button): a transparent
        // full-screen layer; tapping anywhere outside the card closes
        // it and that tap is consumed (no page turn). The card itself
        // consumes its own touches.
        quickOverlay = new FrameLayout(this);
        quickOverlay.setVisibility(View.GONE);
        quickOverlay.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_UP)
                quickOverlay.setVisibility(View.GONE);
            return true;
        });
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.WHITE);
        android.graphics.drawable.GradientDrawable cardBg =
                new android.graphics.drawable.GradientDrawable();
        cardBg.setColor(Color.WHITE);
        cardBg.setStroke(dp(2), Color.BLACK);
        cardBg.setCornerRadius(dp(8));
        card.setBackground(cardBg);
        card.setPadding(dp(14), dp(10), dp(14), dp(12));
        TextView cardTitle = label("快速調整", 17);
        cardTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        card.addView(cardTitle);

        // Action grid adapts to screen width (Kang): phone
        // widths get two roomy columns, larger readers three.
        // Buttons are single-line with auto-shrinking text, so
        // 書籤清單/書內搜尋/匯出筆記 never wrap or clip.
        float screenWidthDp = getResources().getDisplayMetrics()
                .widthPixels
                / getResources().getDisplayMetrics().density;
        boolean narrowPanel = screenWidthDp < 380;
        card.addView(label("目錄／書籤／畫線", 15));
        Button tocBtn = bigButton("目錄");
        Button bookmarkBtn = bigButton("書籤清單");
        Button highlightBtn = bigButton("畫線");
        tocBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            showTocDialog();
        });
        bookmarkBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            showBookmarksDialog();
        });
        highlightBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            showHighlightsDialog();
        });
        Button quickSearchBtn = bigButton("書內搜尋");
        quickTtsBtn = bigButton("朗讀");
        Button quickExportBtn = bigButton("匯出筆記");
        quickSearchBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            showBookSearchDialog();
        });
        quickTtsBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            toggleTts();
        });
        quickExportBtn.setOnClickListener(v -> {
            quickOverlay.setVisibility(View.GONE);
            showExportNotesDialog();
        });
        for (Button b : new Button[]{tocBtn, bookmarkBtn,
                highlightBtn, quickSearchBtn, quickTtsBtn,
                quickExportBtn}) {
            b.setPadding(dp(2), dp(4), dp(2), dp(4));
            b.setMinHeight(dp(44));
            fitSingleLine(b, 15);
        }
        if (narrowPanel) {
            card.addView(row(tocBtn, bookmarkBtn));
            card.addView(row(highlightBtn, quickSearchBtn));
            card.addView(row(quickTtsBtn, quickExportBtn));
        } else {
            card.addView(row(tocBtn, bookmarkBtn, highlightBtn));
            card.addView(row(quickSearchBtn, quickTtsBtn,
                    quickExportBtn));
        }

        // Quick bookmark toggle for the current page (Kang):
        // ○ 加入本頁書籤 / ● 本頁已加入書籤（點按移除）.
        // Adding shows the top-right ribbon immediately and syncs.
        quickBookmarkBtn = bigButton("");
        quickBookmarkBtn.setOnClickListener(v -> toggleCurrentBookmark());
        quickBookmarkBtn.setMinWidth(0);
        quickBookmarkBtn.setMinimumWidth(0);
        card.addView(row(quickBookmarkBtn));
        quickFontLabel = label("", 15);
        card.addView(quickFontLabel);
        quickFontMinus = bigButton("字體 −");
        quickFontPlus = bigButton("字體 ＋");
        fitSingleLine(quickFontMinus, 16);
        fitSingleLine(quickFontPlus, 16);
        quickFontMinus.setOnClickListener(v -> applyFontSp(fontSp - 1));
        quickFontPlus.setOnClickListener(v -> applyFontSp(fontSp + 1));
        card.addView(row(quickFontMinus, quickFontPlus));

        card.addView(label("排版", 15));
        quickHorizBtn = bigButton("");
        quickVertBtn = bigButton("");
        for (Button b : new Button[]{quickHorizBtn, quickVertBtn}) {
            b.setMinWidth(0);
            b.setMinimumWidth(0);
        }
        quickHorizBtn.setOnClickListener(v -> applyVertical(false));
        quickVertBtn.setOnClickListener(v -> applyVertical(true));
        card.addView(row(quickHorizBtn, quickVertBtn));

        card.addView(label("簡體轉繁體", 15));
        quickS2tOffBtn = bigButton("");
        quickS2tOnBtn = bigButton("");
        for (Button b : new Button[]{quickS2tOffBtn, quickS2tOnBtn}) {
            b.setMinWidth(0);
            b.setMinimumWidth(0);
        }
        quickS2tOffBtn.setOnClickListener(v -> applyS2tEnabled(false));
        quickS2tOnBtn.setOnClickListener(v -> applyS2tEnabled(true));
        card.addView(row(quickS2tOffBtn, quickS2tOnBtn));

        // Eye-care strength slider only (Kang 2027-01-01):
        // just the bar, no extra switch here — dragging it
        // on a tablet/phone turns eye care on and warms the
        // page live, same setting as the settings slider.
        // On e-ink / image pages it is greyed out with a
        // plain note (see refreshQuickPanel).
        quickEyeLabel = label("", 15);
        card.addView(quickEyeLabel);
        quickEyeBar = new SeekBar(this);
        quickEyeBar.setMax(100);
        quickEyeBar.setProgress(eyeStrength);
        quickEyeBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(
                    SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                eyeStrength = EyeCare.clampStrength(prog);
                eyeCareEnabled = true;
                saveSettings();
                applyEyeCare();
                scheduleEyeCareCheck();
                refreshQuickEyeLabel();
            }
        });
        card.addView(quickEyeBar);

        // TTS speed options (Kang 2027-01-01): remembered,
        // applied from the next spoken chunk.
        card.addView(label("朗讀速度", 15));
        quickTtsRateBtns = new Button[
                ReaderExtras.TTS_RATES.length];
        for (int i = 0; i < quickTtsRateBtns.length; i++) {
            final int idx = i;
            Button b = bigButton("");
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setPadding(dp(2), dp(4), dp(2), dp(4));
            fitSingleLine(b, 14);
            b.setOnClickListener(v -> applyTtsRate(idx));
            quickTtsRateBtns[i] = b;
        }
        card.addView(row(quickTtsRateBtns));

        quickNote = label("點小視窗外任意處關閉。", 13);
        card.addView(quickNote);

        // Card width follows the screen (phone to large reader),
        // capped so it stays a panel; wrapped in a ScrollView so
        // short screens (landscape phones) scroll instead of
        // clipping the bottom rows.
        int cardWidthDp = Math.round(Math.min(380f,
                Math.max(240f, screenWidthDp - 24f)));
        ScrollView cardScroll = new ScrollView(this);
        cardScroll.addView(card, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                dp(cardWidthDp),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        cardLp.topMargin = dp(12);
        cardLp.bottomMargin = dp(12);
        quickOverlay.addView(cardScroll, cardLp);
        root.addView(quickOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        // Round button, draggable anywhere except over the bottom
        // progress bar; a tap (no drag) opens the quick panel.
        // v1.14 (Kang): visual diameter halved (52dp -> 26dp), no text.
        // v1.15 (Kang): fill lightened from mid-grey to a 30% grey
        // level (30% black), solid opaque #B3B3B3. Opaque rather
        // than alpha so the level is predictable on e-ink (no
        // blending with the page beneath, no dithered edge); the
        // tradeoff is lower contrast against a white page, offset
        // by deepening while touched/dragged. The view
        // itself stays 40dp so the touch target is larger than the
        // visible circle (7dp transparent inset on every side).
        // Deepens while touched/dragged; quick panel stays opaque.
        floatBtn = new Button(this);
        floatBtn.setText("");
        floatBtn.setContentDescription("快速調整");
        floatBtn.setPadding(0, 0, 0, 0);
        floatBtn.setMinWidth(0);
        floatBtn.setMinHeight(0);
        floatBtn.setMinimumWidth(0);
        floatBtn.setMinimumHeight(0);
        final android.graphics.drawable.GradientDrawable btnBg =
                new android.graphics.drawable.GradientDrawable();
        btnBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        btnBg.setColor(Color.rgb(179, 179, 179)); // #B3B3B3, 30% grey, opaque
        floatBtn.setBackground(new android.graphics.drawable.InsetDrawable(
                btnBg, dp(FLOAT_VISUAL_INSET_DP), dp(FLOAT_VISUAL_INSET_DP),
                dp(FLOAT_VISUAL_INSET_DP), dp(FLOAT_VISUAL_INSET_DP)));
        final int btnSize = dp(40); // touch target; visual circle 26dp
        FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(
                btnSize, btnSize);
        btnLp.gravity = Gravity.TOP | Gravity.LEFT;
        root.addView(floatBtn, btnLp);
        final float[] downRaw = new float[2];
        final int[] startMargin = new int[2];
        final boolean[] dragging = new boolean[1];
        floatBtn.setOnTouchListener((v, ev) -> {
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) v.getLayoutParams();
            switch (ev.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    btnBg.setColor(Color.argb(230, 96, 96, 96));
                    downRaw[0] = ev.getRawX();
                    downRaw[1] = ev.getRawY();
                    startMargin[0] = lp.leftMargin;
                    startMargin[1] = lp.topMargin;
                    dragging[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getRawX() - downRaw[0];
                    float dy = ev.getRawY() - downRaw[1];
                    if (ReaderLayout.isDrag(dx, dy, dp(8)))
                        dragging[0] = true;
                    if (dragging[0]) {
                        int[] pos = ReaderLayout
                                .clampFloatingButtonVisual(
                                startMargin[0] + Math.round(dx),
                                startMargin[1] + Math.round(dy),
                                v.getWidth(), v.getHeight(),
                                dp(FLOAT_VISUAL_INSET_DP),
                                readerRoot.getWidth(),
                                readerRoot.getHeight(),
                                progressBarTop());
                        lp.leftMargin = pos[0];
                        lp.topMargin = pos[1];
                        v.setLayoutParams(lp);
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    btnBg.setColor(Color.rgb(179, 179, 179)); // back to 30% grey
                    return true;
                case MotionEvent.ACTION_UP:
                    btnBg.setColor(Color.rgb(179, 179, 179)); // back to 30% grey
                    if (dragging[0]) {
                        saveFloatingButtonPosition();
                    } else if (quickOverlay.getVisibility()
                            == View.VISIBLE) {
                        quickOverlay.setVisibility(View.GONE);
                    } else {
                        refreshQuickPanel();
                        quickOverlay.setVisibility(View.VISIBLE);
                    }
                    return true;
                default:
                    return true;
            }
        });
        refreshQuickPanel();
        root.post(this::positionFloatingButton);
    }

    /** Y where the bottom progress/footer bar starts, in reader-root
     *  coordinates; the floating button must stay above it. */
    private int progressBarTop() {
        if (readerRoot == null || bottomBar == null) return 0;
        int h = bottomBar.getHeight();
        if (h <= 0) h = dp(88);
        return readerRoot.getHeight() - h;
    }

    /** Places the floating button at its saved position (fractions of
     *  the travel range), clamped into view and above the progress
     *  bar; defaults to the right side just above the bar. */
    private void positionFloatingButton() {
        if (floatBtn == null || readerRoot == null) return;
        int rootW = readerRoot.getWidth(), rootH = readerRoot.getHeight();
        if (rootW <= 0 || rootH <= 0) {
            readerRoot.post(this::positionFloatingButton);
            return;
        }
        int bw = floatBtn.getWidth() > 0 ? floatBtn.getWidth() : dp(40);
        int bh = floatBtn.getHeight() > 0 ? floatBtn.getHeight() : dp(40);
        // v1.17: travel range is by the visual circle (inset inside
        // the touch view): the circle may sit flush with the right
        // edge and the progress bar's top edge, never cut off.
        int inset = dp(FLOAT_VISUAL_INSET_DP);
        int minX = -inset, minY = -inset;
        int maxX = Math.max(minX, rootW - bw + inset);
        int maxY = Math.max(minY, progressBarTop() - bh + inset);
        int x, y;
        if (floatBtnXFrac < 0 || floatBtnYFrac < 0) {
            // Default: bottom-right corner, circle flush with the
            // right edge and the progress bar's top edge.
            x = maxX;
            y = maxY;
        } else {
            x = minX + Math.round(floatBtnXFrac * (maxX - minX));
            y = minY + Math.round(floatBtnYFrac * (maxY - minY));
        }
        int[] pos = ReaderLayout.clampFloatingButtonVisual(
                x, y, bw, bh, inset, rootW, rootH, progressBarTop());
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) floatBtn.getLayoutParams();
        lp.leftMargin = pos[0];
        lp.topMargin = pos[1];
        floatBtn.setLayoutParams(lp);
    }

    private void saveFloatingButtonPosition() {
        if (floatBtn == null || readerRoot == null) return;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) floatBtn.getLayoutParams();
        int inset = dp(FLOAT_VISUAL_INSET_DP);
        int rangeX = Math.max(1, readerRoot.getWidth()
                - floatBtn.getWidth() + 2 * inset);
        int rangeY = Math.max(1, progressBarTop()
                - floatBtn.getHeight() + 2 * inset);
        floatBtnXFrac = Math.max(0f, Math.min(1f,
                (lp.leftMargin + inset) / (float) rangeX));
        floatBtnYFrac = Math.max(0f, Math.min(1f,
                (lp.topMargin + inset) / (float) rangeY));
        saveSettings();
    }

    /** Eye-care slider label/state in the quick panel.
     *  E-ink: greyed, front light is the tool there.
     *  Image pages: greyed, eye care never tints images.
     *  Night dark active: slider still sets the daytime
     *  strength, label says so instead of looking broken. */
    private void refreshQuickEyeLabel() {
        if (quickEyeLabel == null || quickEyeBar == null) return;
        boolean eink = isEinkDevice();
        boolean paged = isPagedImage();
        boolean usable = !eink && !paged;
        quickEyeBar.setEnabled(usable);
        if (quickEyeBar.getProgress() != eyeStrength)
            quickEyeBar.setProgress(eyeStrength);
        String suffix = eink ? "（墨水屏請用前光）"
                : paged ? "（圖片頁不適用）"
                : !eyeCareEnabled ? "（拖動即開啟）"
                : eyeNightNow() ? "（夜間深色中）" : "";
        quickEyeLabel.setText("護眼強度：" + eyeStrength
                + "（左輕右強）" + suffix);
        quickEyeLabel.setTextColor(
                usable ? Color.BLACK : Color.GRAY);
    }

    /** Syncs quick-panel controls with current state; greys out what
     *  does not apply to comics / PDF original (images). */
    private void refreshQuickPanel() {
        if (quickFontLabel == null) return;
        boolean paged = isPagedImage();
        quickFontLabel.setText("字體大小：" + (int) fontSp + " sp"
                + (paged ? "（目前模式不適用）" : ""));
        styleQuickOptionButton(quickHorizBtn, !vertical, "橫排");
        styleQuickOptionButton(quickVertBtn, vertical, "直排");
        styleQuickOptionButton(quickS2tOffBtn, !s2tEnabled, "簡轉繁關閉");
        styleQuickOptionButton(quickS2tOnBtn, s2tEnabled, "簡轉繁開啟");
        if (quickBookmarkBtn != null) {
            boolean has = !currentPageBookmarks().isEmpty();
            styleQuickOptionButton(quickBookmarkBtn, has, has
                    ? "本頁已加入書籤（點按移除）"
                    : "加入本頁書籤");
            quickBookmarkBtn.setEnabled(
                    currentBook != null && !loading);
            if (currentBook == null || loading)
                quickBookmarkBtn.setTextColor(Color.GRAY);
        }
        for (Button b : new Button[]{quickFontMinus, quickFontPlus,
                quickHorizBtn, quickVertBtn,
                quickS2tOffBtn, quickS2tOnBtn}) {
            b.setEnabled(!paged);
            if (paged) b.setTextColor(Color.GRAY);
        }
        if (quickTtsBtn != null) {
            quickTtsBtn.setText(ttsSpeaking ? "停止朗讀" : "朗讀");
            quickTtsBtn.setEnabled(!paged && !loading);
            if (paged || loading)
                quickTtsBtn.setTextColor(Color.GRAY);
            else quickTtsBtn.setTextColor(Color.BLACK);
        }
        refreshQuickEyeLabel();
        if (quickTtsRateBtns != null)
            for (int i = 0; i < quickTtsRateBtns.length; i++) {
                styleQuickOptionButton(quickTtsRateBtns[i],
                        ttsRateIndex == i,
                        ReaderExtras.TTS_RATE_LABELS[i]);
                quickTtsRateBtns[i].setEnabled(!paged);
                if (paged)
                    quickTtsRateBtns[i].setTextColor(Color.GRAY);
            }
        quickNote.setText(paged
                ? "目前是" + (isComic() ? "漫畫" : "PDF 原版")
                        + "（圖片），字體/直橫排/簡轉繁不適用，"
                        + "畫線請用書籤（PDF 切換重排模式可畫線）。"
                        + "點小視窗外任意處關閉。"
                : "長按文字拖選可查字典或畫線。點小視窗外任意處關閉。");
    }

    /** Double-tap on the footer page display: type a page number. */
    private void showPageJumpDialog() {
        if (currentBook == null) return;
        final int total = Math.max(1, progressTotalPages());
        final int current = progressCurrentPage() + 1;
        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(current));
        input.setSelectAllOnFocus(true);
        input.setTextSize(20);
        int pad = dp(20);
        input.setPadding(pad, dp(12), pad, dp(12));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("跳到指定頁（共 " + total + " 頁）")
                .setMessage("目前第 " + current + " 頁，輸入頁碼後按「跳頁」；"
                        + "超出範圍會自動調整到 1–" + total + "。")
                .setView(input)
                .setPositiveButton("跳頁", (d, w) -> {
                    int page = ReaderLayout.parsePageInput(
                            input.getText().toString(), total);
                    if (page < 0) {
                        toast("請輸入頁碼（1–" + total + "）");
                        return;
                    }
                    jumpToPage(page - 1);
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        input.requestFocus();
        input.post(() -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null)
                imm.showSoftInput(input,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }

    /** Double-tap a margin name (v2.2): type the dp value
     *  directly instead of dragging the slider. Range is the
     *  same 0..128dp as the slider; out-of-range input is
     *  clamped, and the slider + label follow the typed value. */
    private void showMarginInputDialog(int which, String name,
            Runnable refreshMargin) {
        int current = which == 0 ? marginTopDp
                : which == 1 ? marginBottomDp
                : which == 2 ? marginLeftDp : marginRightDp;
        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(current));
        input.setSelectAllOnFocus(true);
        input.setTextSize(20);
        int pad = dp(20);
        input.setPadding(pad, dp(12), pad, dp(12));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(name + "距離")
                .setMessage("輸入 0–" + ReaderLayout.MARGIN_MAX_DP
                        + " 之間的數值（dp），超出範圍會自動調整。"
                        + "也可以用滑桿調整。")
                .setView(input)
                .setPositiveButton("確定", (d, w) -> {
                    int v;
                    try {
                        v = Integer.parseInt(
                                input.getText().toString().trim());
                    } catch (Exception e) {
                        toast("請輸入數值（0–"
                                + ReaderLayout.MARGIN_MAX_DP + "）");
                        return;
                    }
                    v = ReaderLayout.clampMarginDp(v);
                    if (which == 0) marginTopDp = v;
                    else if (which == 1) marginBottomDp = v;
                    else if (which == 2) marginLeftDp = v;
                    else marginRightDp = v;
                    if (settingsMarginBars != null
                            && settingsMarginBars[which] != null)
                        settingsMarginBars[which]
                                .setProgress(v / 2);
                    if (refreshMargin != null) refreshMargin.run();
                    saveSettings();
                    applyTextLayout();
                    applyMarginsToPagedImage();
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        input.requestFocus();
        input.post(() -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null)
                imm.showSoftInput(input,
                        android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void scheduleAutoTurn() {
        readerTimerHandler.removeCallbacks(autoTurnTask);
        if (inReader && autoPageSeconds > 0
                && currentBook != null)
            readerTimerHandler.postDelayed(autoTurnTask,
                    autoPageSeconds * 1000L);
    }

    private void startSleepTimer() {
        readerTimerHandler.removeCallbacks(sleepTask);
        sleepDeadlineAt = 0;
        sleepRemainingMs = 0;
        if (inReader && sleepMinutes > 0) {
            sleepRemainingMs = sleepMinutes * 60_000L;
            sleepDeadlineAt = System.currentTimeMillis()
                    + sleepRemainingMs;
            readerTimerHandler.postDelayed(sleepTask,
                    sleepRemainingMs);
        }
    }

    private void stopReaderTimers() {
        readerTimerHandler.removeCallbacks(autoTurnTask);
        readerTimerHandler.removeCallbacks(sleepTask);
        readerTimerHandler.removeCallbacks(eyeCareTask);
        sleepDeadlineAt = 0;
        sleepRemainingMs = 0;
    }

    private void setAutoPageSeconds(int seconds) {
        autoPageSeconds = seconds;
        saveSettings();
        scheduleAutoTurn();
        toast(seconds > 0
                ? "自動翻頁：每 " + seconds + " 秒翻一頁"
                        + (inReader ? "" : "（開始閱讀後生效）")
                : "已關閉自動翻頁");
    }

    private void setSleepMinutes(int minutes) {
        sleepMinutes = minutes;
        saveSettings();
        if (inReader) startSleepTimer();
        toast(minutes > 0
                ? "睡眠定時：" + minutes + " 分鐘後自動關閉軟體"
                        + (inReader ? ""
                                : "（開始閱讀後開始計時）")
                : "已關閉睡眠定時");
    }

    private void handleTap(float xFrac, float yFrac) {
        if (quickOverlay != null
                && quickOverlay.getVisibility() == View.VISIBLE)
            return; // quick panel open: taps never turn pages
        int zone = tapZone(xFrac, yFrac);
        if (settingsPanel != null && settingsPanel.getVisibility() == View.VISIBLE) {
            if (zone == 0) setSettingsVisible(false);
            return;
        }
        if (zone == 0) {
            setSettingsVisible(true);
        } else if (zone > 0) {
            nextPage();
        } else {
            prevPage();
        }
    }

    private void nextPage() {
        if (!autoTurning) scheduleAutoTurn();
        statsLastActivityAt = System.currentTimeMillis();
        if (ttsSpeaking) stopTts(false);
        if (coverPageShowing) {
            // Cover is the first page: forward enters the text
            // at its first page (already restored underneath).
            hideCoverPage();
            updateFooter();
            return;
        }
        if (isPagedImage()) {
            if (currentBook.pdfPage >= pagedImageTotal() - 1
                    && isComic()) {
                offerNextEpisode();
            } else if (currentBook.pdfPage < pagedImageTotal() - 1) {
                currentBook.pdfPage++;
                pagePanX = 0f; pagePanY = 0f; // keep zoom, recentre
                progressUserMoved = true;
                saveProgress();
                if (isComic()) renderComicPage(); else renderPdfPage();
            }
        } else {
            textView.nextPage();
        }
        updateFooter();
    }

    private void prevPage() {
        scheduleAutoTurn();
        statsLastActivityAt = System.currentTimeMillis();
        if (ttsSpeaking) stopTts(false);
        if (coverPageShowing) return; // cover is the first page
        if (coverPageAvailable && !isPagedImage()
                && textView != null
                && textView.getCurrentPage() <= 0
                && currentBook != null
                && currentBook.offset <= 0) {
            coverPageShowing = true;
            if (coverPageView != null)
                coverPageView.setVisibility(View.VISIBLE);
            updateFooter();
            return;
        }
        if (isPagedImage()) {
            if (currentBook.pdfPage > 0) {
                currentBook.pdfPage--;
                pagePanX = 0f; pagePanY = 0f; // keep zoom, recentre
                progressUserMoved = true;
                saveProgress();
                if (isComic()) renderComicPage(); else renderPdfPage();
            }
        } else {
            textView.prevPage();
        }
        updateFooter();
    }

    private void updateFooter() {
        if (footer == null || currentBook == null) return;
        String s;
        if (coverPageShowing) {
            footer.setText(currentBook.title + "　封面");
            if (progressBar != null && !seekDragging) {
                progressBar.setMax(Math.max(1,
                        progressTotalPages() - 1));
                progressBar.setProgress(0);
            }
            refreshBookmarkRibbon();
            return;
        }
        if (isComic()) {
            int half = comicHalf(currentBook.pdfPage);
            s = currentBook.title + "　第 " + (currentBook.pdfPage + 1) + " / "
                    + pagedImageTotal() + " 頁（漫畫"
                    + (half == ComicSpread.RIGHT ? "・跨頁右半"
                            : half == ComicSpread.LEFT ? "・跨頁左半" : "")
                    + "）　雙點頁碼跳頁";
        } else if (isPdfOriginal() && pdfRenderer != null) {
            s = currentBook.title + "　第 " + (currentBook.pdfPage + 1) + " / "
                    + pdfRenderer.getPageCount() + " 頁（PDF 原版）　雙點頁碼跳頁";
        } else if (textView != null) {
            s = currentBook.title + "　第 " + (textView.getCurrentPage() + 1) + " / "
                    + textView.getTotalPages() + " 頁　"
                    + String.format(Locale.TAIWAN, "%.0f%%", currentBook.percent() * 100)
                    + (vertical ? "（直排）" : "（橫排）")
                    + "　雙點頁碼跳頁";
        } else {
            s = currentBook.title;
        }
        footer.setText(s);
        if (progressBar != null && !seekDragging) {
            int total = progressTotalPages();
            progressBar.setMax(Math.max(1, total - 1));
            progressBar.setProgress(progressCurrentPage());
        }
        refreshBookmarkRibbon();
    }

    private int progressTotalPages() {
        if (isPagedImage()) return pagedImageTotal();
        if (textView != null) return textView.getTotalPages();
        return 1;
    }

    private int progressCurrentPage() {
        if (isPagedImage()) return currentBook != null ? currentBook.pdfPage : 0;
        if (textView != null) return textView.getCurrentPage();
        return 0;
    }

    /** Jump via progress bar: text formats use display pages, PDF
     *  original and comics use their page numbers. */
    private void jumpToPage(int page) {
        if (currentBook == null) return;
        scheduleAutoTurn();
        statsLastActivityAt = System.currentTimeMillis();
        // v1.12: tapping the progress bar / re-entering the current
        // page number is not a progress change — no stamp, no sync
        // write-back of a restored position.
        if (!ProgressCore.isRealJump(progressCurrentPage(), page))
            return;
        hideCoverPage();
        progressUserMoved = true;
        // Explicit jump: exempt from the sync regression guard
        // even when jumping backwards (v2.2 vc69).
        currentBook.progressJumpAt = System.currentTimeMillis();
        if (isPagedImage()) {
            currentBook.pdfPage = Math.max(0,
                    Math.min(page, pagedImageTotal() - 1));
            pagePanX = 0f; pagePanY = 0f; // keep zoom, recentre
            if (isComic()) renderComicPage(); else renderPdfPage();
        } else {
            textView.goToPage(page); // notifies listener, which saves offset
        }
        saveProgress();
        updateFooter();
        runSync(null);
    }

    /** Close immediately (Kang: waiting on every close was
     *  annoying): no confirmation dialog, no waiting for the
     *  cloud. Local progress/stats/settings are committed to
     *  disk first; if progress changed since the last cloud
     *  write, a durable pending marker is committed, the
     *  foreground service writes the progress file in the
     *  background, a persisted job retries on failure, and
     *  the full sync on next open retries anything still owed.
     *  Book-file sync remains open/manual/auto only. */
    private void exitApp() {
        if (exiting) return;
        exiting = true;
        stopReaderTimers();
        stopTts(false);
        CrashLog.markStable(this); // deliberate exit = clean
        autoSyncHandler.removeCallbacks(autoSyncTask);
        statsHandler.removeCallbacks(statsTick);
        flushStats();
        saveProgress();
        saveSettings();
        store.commitPending();
        boolean queue = false;
        try {
            queue = SyncCore.shouldQueueCloseSync(
                    sync.getFolderUri() != null,
                    sync.hasPendingProgressChanges(),
                    sync.isPendingCloseSync());
        } catch (Exception ignored) {
            // If the pending check itself failed but a cloud
            // folder exists, queue anyway: the background
            // writer re-checks the fingerprint and no-ops
            // when nothing actually changed.
            queue = sync.getFolderUri() != null;
        }
        if (queue) {
            sync.markPendingCloseSync();
            boolean started = CloseSyncService.start(this);
            // Watchdog/retry layer even when the foreground
            // service started: if the process is killed before
            // it writes, the persisted job still runs. It is
            // cancelled on success and no-ops if it fires late.
            CloseSyncScheduler.schedule(this,
                    started ? 60_000L : 0L);
        } else {
            // Flush settings apply() writes too.
            settings.edit().putLong("lastExitAt",
                    System.currentTimeMillis()).commit();
        }
        // 串流模式: progress already committed above (cache
        // uri stripped on save); delete the cache copy. The
        // background close-sync only writes the progress file
        // and never touches the cache dir.
        clearStreamingSession();
        finishAndRemoveTask();
    }

    private void saveProgress() {
        if (currentBook == null) return;
        // Only bump updatedAt when progress actually changed (v1.6):
        // bumping on every save would make this device always "newer"
        // and break cross-device progress merge.
        BookStore.Book stored = null;
        for (BookStore.Book b : store.load()) {
            if (b.id.equals(currentBook.id)
                    || (!currentBook.hash.isEmpty()
                    && currentBook.hash.equals(b.hash))
                    || (!currentBook.legacyId.isEmpty()
                    && currentBook.legacyId.equals(b.legacyId))) {
                stored = b;
                break;
            }
        }
        // v1.12: stamp only a real user page turn/jump this session.
        // Before, any difference from the stored (converged) record
        // stamped "now" — opening a stale duplicate copy, or a
        // pdfPage clamped during restore, then closing/pausing/
        // syncing made the restored position outrank the other
        // device's real progress.
        if (!progressUserMoved) {
            // Do not overwrite a newer/different stored record with
            // this session's restored snapshot either.
            if (stored != null
                    && (stored.offset != currentBook.offset
                    || stored.pdfPage != currentBook.pdfPage
                    || stored.updatedAt != currentBook.updatedAt))
                return;
            store.upsert(currentBook);
            return;
        }
        boolean changed = stored == null
                || ProgressCore.shouldStamp(true, stored.offset,
                        stored.pdfPage, currentBook.offset,
                        currentBook.pdfPage);
        if (changed)
            currentBook.updatedAt = Math.max(currentBook.updatedAt,
                    System.currentTimeMillis());
        store.upsert(currentBook);
    }

    private void closeBookToLibrary() {
        stopReaderTimers();
        stopTts(false);
        flushStats();
        statsHandler.removeCallbacks(statsTick);
        saveProgress();
        // 串流模式: progress is saved (and syncs below), the
        // cache copy goes. Next tap fetches it again.
        clearStreamingSession();
        currentBook = null;
        showLibrary();
        runSync(() -> { if (!inReader) refreshLibraryOrSettings(); });
    }

    @Override public void onBackPressed() {
        if (inReader && quickOverlay != null
                && quickOverlay.getVisibility() == View.VISIBLE) {
            quickOverlay.setVisibility(View.GONE);
        } else if (inReader) {
            if (settingsPanel != null && settingsPanel.getVisibility() == View.VISIBLE) {
                setSettingsVisible(false);
            } else {
                closeBookToLibrary();
            }
        } else if (inSettingsPage) {
            showLibrary();
        } else if (librarySelectMode) {
            exitSelectMode();
        } else if (librarySeriesKey != null) {
            librarySeriesKey = null;
            showLibrary();
        } else {
            super.onBackPressed();
        }
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (inReader && quickOverlay != null
                && quickOverlay.getVisibility() == View.VISIBLE
                && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            return true; // quick panel open: no page turning
        }
        if (inReader && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) nextPage(); else prevPage();
            return true; // consume: do not change system volume
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---------- TOC / bookmarks / highlights (v1.21) ----------
    // Entry: floating quick panel （目錄/書籤/畫線）, so reading is
    // never blocked. Bookmarks/highlights sync to the cloud in
    // the per-device progress JSON with deletion tombstones.
    // PDF original / comics are images: bookmarks are the tool
    // there; highlighting works on text formats + PDF reflow.

    private File tocCacheFile(BookStore.Book book) {
        return new File(getCacheDir(), book.id + "-toc-v1.json");
    }

    private void saveTocCache(BookStore.Book book,
            List<Annotations.TocEntry> toc) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            for (Annotations.TocEntry t : toc) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("title", t.title); o.put("level", t.level);
                o.put("offset", t.offset); o.put("pdfPage", t.pdfPage);
                arr.put(o);
            }
            writeFile(tocCacheFile(book), arr.toString());
        } catch (Exception ignored) {}
    }

    private List<Annotations.TocEntry> loadTocCache(BookStore.Book book) {
        List<Annotations.TocEntry> out = new ArrayList<>();
        try {
            File f = tocCacheFile(book);
            if (!f.isFile()) return out;
            org.json.JSONArray arr =
                    new org.json.JSONArray(readFile(f));
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.getJSONObject(i);
                out.add(new Annotations.TocEntry(o.optString("title"),
                        o.optInt("level"), o.optInt("offset", -1),
                        o.optInt("pdfPage", -1)));
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<Annotations.Entry> annotationsForCurrent(String kind) {
        if (currentBook == null) return new ArrayList<>();
        return Annotations.forBook(store.loadAnnotations(), kind,
                currentBook.hash, currentBook.legacyId,
                currentBook.title, currentBook.format, currentBook.size);
    }

    private void refreshHighlights() {
        if (textView != null && currentBook != null && !isPagedImage())
            textView.setHighlights(
                    annotationsForCurrent(Annotations.KIND_HIGHLIGHT));
    }

    private Map<Integer, Integer> pdfPageOffsets() {
        if (currentRawText == null) return new HashMap<>();
        if (cachedPageOffsetsText != currentRawText) {
            cachedPageOffsetsText = currentRawText;
            cachedPageOffsets =
                    Annotations.pageOffsetsFromReflowText(currentRawText);
        }
        return cachedPageOffsets;
    }

    /** Live bookmarks landing on the page currently shown:
     *  text/PDF-reflow by char-offset range, PDF-original/comic
     *  by page (comic stored pages converted from their split
     *  basis). */
    private List<Annotations.Entry> currentPageBookmarks() {
        List<Annotations.Entry> out = new ArrayList<>();
        if (currentBook == null || loading) return out;
        List<Annotations.Entry> marks =
                annotationsForCurrent(Annotations.KIND_BOOKMARK);
        if (marks.isEmpty()) return out;
        if (isPagedImage()) {
            for (Annotations.Entry e : marks) {
                if (e.pdfPage < 0) continue;
                int page = e.pdfPage;
                if (isComic() && comicSpreadMap != null)
                    page = comicSpreadMap.convertStored(
                            e.pdfPage, e.pdfTotal, comicSplitSpread);
                if (page == currentBook.pdfPage) out.add(e);
            }
        } else if (textView != null) {
            Map<Integer, Integer> pageOffsets = null;
            for (Annotations.Entry e : marks) {
                if (e.offset == 0 && e.pdfPage >= 0
                        && currentBook.format.equals("pdf")
                        && pageOffsets == null)
                    pageOffsets = pdfPageOffsets();
                if (Annotations.bookmarkOnTextPage(e,
                        textView.getCurrentOffset(),
                        textView.getCurrentPageEndOffset(),
                        textView.getTextLength(), pageOffsets))
                    out.add(e);
            }
        }
        return out;
    }

    /**
     * Show/hide + size the bookmark ribbon for the current page.
     * Geometry is margin-confined (ReaderLayout.bookmarkRibbonDp):
     * the visual ribbon sits entirely in the top/right margin
     * corner and shrinks when margins are small, so it never
     * covers body content. Hidden while loading, while settings
     * are open, and while a paged image is zoomed (zoomed content
     * can fill the margins).
     */
    private void refreshBookmarkRibbon() {
        if (bookmarkRibbon == null) return;
        boolean show = inReader && currentBook != null && !loading
                && (settingsPanel == null
                        || settingsPanel.getVisibility() != View.VISIBLE)
                && !(isPagedImage()
                        && pdfZoom > ZoomMath.FIT_EPSILON)
                && !currentPageBookmarks().isEmpty();
        if (!show) {
            bookmarkRibbon.setVisibility(View.GONE);
            return;
        }
        int[] g = ReaderLayout.bookmarkRibbonDp(
                ReaderLayout.effectiveTopMarginDp(marginTopDp),
                ReaderLayout.effectiveSideMarginDp(marginRightDp));
        if (g[0] <= 0 || g[1] <= 0) {
            bookmarkRibbon.setVisibility(View.GONE);
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                bookmarkRibbon.getLayoutParams();
        if (lp.width != dp(g[2]) || lp.height != dp(g[3])) {
            lp.width = dp(g[2]);
            lp.height = dp(g[3]);
            lp.gravity = Gravity.TOP | Gravity.END;
            bookmarkRibbon.setLayoutParams(lp);
        }
        bookmarkRibbon.setGeometry(dp(g[0]), dp(g[1]), dp(g[4]));
        bookmarkRibbon.setVisibility(View.VISIBLE);
    }

    /** Tap on the ribbon: confirm, then remove this page's
     *  bookmark(s) (whole-annotation tombstones, synced). */
    private void confirmRemoveCurrentBookmarks() {
        List<Annotations.Entry> marks = currentPageBookmarks();
        if (marks.isEmpty()) {
            refreshBookmarkRibbon();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("移除本頁書籤？")
                .setMessage(marks.size() > 1
                        ? "這一頁有 " + marks.size()
                                + " 個書籤，全部移除並同步到雲端。"
                        : "移除這一頁的書籤並同步到雲端。")
                .setPositiveButton("移除",
                        (d, w) -> removeCurrentBookmarks(marks))
                .setNegativeButton("取消", null)
                .show();
    }

    /** Remove this page's bookmark(s): whole-annotation
     *  tombstones, ribbon/panel refresh, one cloud sync. */
    private void removeCurrentBookmarks(
            List<Annotations.Entry> marks) {
        long now = System.currentTimeMillis();
        for (Annotations.Entry e : marks)
            store.upsertAnnotation(
                    Annotations.tombstoneWhole(e, now));
        refreshBookmarkRibbon();
        refreshQuickPanel();
        toast("已移除本頁書籤，同步中…");
        runSync(null);
    }

    /** Floating-panel bookmark toggle: add this page (ribbon
     *  appears at once, syncs) or remove its bookmark(s). The
     *  panel closes so the ribbon/page is visible immediately. */
    private void toggleCurrentBookmark() {
        if (currentBook == null || loading) return;
        List<Annotations.Entry> marks = currentPageBookmarks();
        if (quickOverlay != null)
            quickOverlay.setVisibility(View.GONE);
        if (marks.isEmpty()) {
            addBookmarkHere(); // refreshes ribbon + syncs
            refreshQuickPanel();
        } else {
            removeCurrentBookmarks(marks);
        }
    }

    private Annotations.Entry newAnnotation(String kind) {
        Annotations.Entry e = new Annotations.Entry();
        e.id = UUID.randomUUID().toString();
        e.kind = kind;
        e.hash = currentBook.hash;
        e.legacyId = currentBook.legacyId;
        e.title = currentBook.title;
        e.format = currentBook.format;
        e.size = currentBook.size;
        e.shelf = currentBook.shelf;
        e.comicFolder = currentBook.comicFolder;
        e.textLen = currentBook.textLen;
        e.pdfTotal = currentBook.pdfTotal;
        e.createdAt = e.updatedAt = System.currentTimeMillis();
        return e;
    }

    private String positionLabel(Annotations.Entry e) {
        if (isPagedImage() || (e.pdfPage >= 0 && e.offset == 0))
            return "第 " + (e.pdfPage + 1) + " 頁";
        if (e.textLen > 0)
            return String.format(Locale.TAIWAN, "%.0f%%",
                    e.offset * 100.0 / e.textLen);
        return "";
    }

    private void jumpToOffset(int offset) {
        if (currentBook == null || textView == null) return;
        progressUserMoved = true;
        currentBook.offset = Math.max(0, offset);
        currentBook.updatedAt = System.currentTimeMillis();
        currentBook.progressJumpAt = currentBook.updatedAt;
        textView.goToOffset(currentBook.offset);
        store.upsert(currentBook);
        updateFooter();
        runSync(null);
    }

    private void jumpToPdfPage(int page, int storedTotal) {
        if (currentBook == null) return;
        int target = page;
        if (isComic() && comicSpreadMap != null && storedTotal > 0)
            target = comicSpreadMap.convertStored(page, storedTotal,
                    comicSplitSpread);
        progressUserMoved = true;
        currentBook.pdfPage = Math.max(0,
                Math.min(target, pagedImageTotal() - 1));
        currentBook.updatedAt = System.currentTimeMillis();
        currentBook.progressJumpAt = currentBook.updatedAt;
        pagePanX = 0f; pagePanY = 0f;
        if (isComic()) renderComicPage(); else renderPdfPage();
        store.upsert(currentBook);
        updateFooter();
        runSync(null);
    }

    /** Scrollable list dialog; rows built by the caller. Scrolls
     *  so the current-chapter row is visible. */
    private AlertDialog listDialog(String title, LinearLayout list,
            int scrollToRow) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton("關閉", null)
                .create();
        dialog.show();
        if (scrollToRow > 2)
            scroll.post(() -> scroll.scrollTo(0,
                    Math.max(0, (scrollToRow - 2) * dp(56))));
        return dialog;
    }

    private LinearLayout dialogList() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(10), dp(6), dp(10), dp(6));
        return list;
    }

    private void showTocDialog() {
        if (currentBook == null) return;
        LinearLayout list = dialogList();
        if (currentToc.isEmpty()) {
            list.addView(label(isComic()
                    ? "漫畫沒有目錄，請用書籤記錄位置。"
                    : "這本書沒有目錄資料（EPUB nav/NCX、PDF 大綱"
                            + "都沒有，也偵測不到章節標題）。"
                            + "可用書籤記錄位置。", 15));
            listDialog("目錄", list, 0);
            return;
        }
        int curOffset = textView != null ? textView.getCurrentOffset()
                : currentBook.offset;
        int current = Annotations.currentTocIndex(currentToc,
                curOffset, currentBook.pdfPage, isPagedImage());
        final AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < currentToc.size(); i++) {
            final Annotations.TocEntry t = currentToc.get(i);
            String indent = "";
            for (int k = 0; k < Math.min(3, t.level); k++) indent += "　";
            String pos = isPagedImage() && t.pdfPage >= 0
                    ? "（第 " + (t.pdfPage + 1) + " 頁）"
                    : t.offset >= 0 && currentBook.textLen > 0
                            ? String.format(Locale.TAIWAN, "（%.0f%%）",
                                    t.offset * 100.0
                                            / currentBook.textLen)
                            : t.pdfPage >= 0
                                    ? "（第 " + (t.pdfPage + 1) + " 頁）"
                                    : "";
            Button b = bigButton(indent + t.title + pos);
            b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            if (i == current) {
                // Current chapter inverted (Kang, Pubu-style).
                b.setBackgroundColor(Color.BLACK);
                b.setTextColor(Color.WHITE);
                b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            }
            b.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (isPagedImage() && t.pdfPage >= 0)
                    jumpToPdfPage(t.pdfPage, 0);
                else if (t.offset >= 0)
                    jumpToOffset(t.offset);
                else if (t.pdfPage >= 0)
                    jumpToPdfPage(t.pdfPage, 0);
            });
            list.addView(b);
        }
        String title = "目錄" + (tocSourceNote.isEmpty() ? ""
                : "（" + tocSourceNote + "）");
        holder[0] = listDialog(title, list, Math.max(0, current));
    }

    private void showBookmarksDialog() {
        if (currentBook == null) return;
        List<Annotations.Entry> marks =
                annotationsForCurrent(Annotations.KIND_BOOKMARK);
        LinearLayout list = dialogList();
        final AlertDialog[] holder = new AlertDialog[1];
        Button add = bigButton("＋ 新增書籤（目前位置）");
        add.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            addBookmarkHere();
        });
        list.addView(add);
        Button exportBm = bigButton("匯出筆記（書籤＋畫線）");
        exportBm.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showExportNotesDialog();
        });
        list.addView(exportBm);
        if (marks.isEmpty())
            list.addView(label("尚無書籤。書籤會同步到雲端，"
                    + "其他裝置也看得到。", 15));
        for (Annotations.Entry e : marks) {
            LinearLayout rowL = new LinearLayout(this);
            rowL.setOrientation(LinearLayout.HORIZONTAL);
            String text = positionLabel(e)
                    + (e.quote.isEmpty() ? "" : "　" + e.quote);
            Button go = bigButton(text);
            go.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            go.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                if (isPagedImage() && e.pdfPage >= 0)
                    jumpToPdfPage(e.pdfPage, e.pdfTotal);
                else
                    jumpToOffset(e.offset);
            });
            Button del = bigButton("刪除");
            del.setOnClickListener(v -> {
                deleteAnnotation(e);
                if (holder[0] != null) holder[0].dismiss();
                showBookmarksDialog();
            });
            rowL.addView(go, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            rowL.addView(del);
            list.addView(rowL);
        }
        holder[0] = listDialog("書籤", list, 0);
    }

    private void addBookmarkHere() {
        if (currentBook == null) return;
        Annotations.Entry e = newAnnotation(Annotations.KIND_BOOKMARK);
        if (isPagedImage()) {
            e.pdfPage = currentBook.pdfPage;
            e.pdfTotal = pagedImageTotal();
            int cur = Annotations.currentTocIndex(currentToc, 0,
                    currentBook.pdfPage, true);
            e.quote = cur >= 0 ? currentToc.get(cur).title
                    : currentBook.title;
        } else {
            e.offset = textView != null ? textView.getCurrentOffset()
                    : currentBook.offset;
            e.endOffset = e.offset;
            e.quote = currentRawText != null
                    ? Annotations.snippet(currentRawText, e.offset,
                            e.offset + 60, 40)
                    : "";
            // PDF reflow: also record the PDF page so the ribbon
            // shows in original mode too.
            if (currentBook.format.equals("pdf")
                    && currentRawText != null) {
                Map<Integer, Integer> pageOffsets = pdfPageOffsets();
                int page = Annotations.pdfPageForOffset(
                        pageOffsets, e.offset);
                if (page >= 0) {
                    e.pdfPage = page;
                    int total = currentBook.pdfTotal;
                    for (int k : pageOffsets.keySet())
                        total = Math.max(total, k);
                    e.pdfTotal = total;
                }
            }
        }
        store.upsertAnnotation(e);
        refreshBookmarkRibbon();
        refreshQuickPanel();
        toast("已新增書籤（" + positionLabel(e) + "），同步中…");
        runSync(null);
    }

    private void deleteAnnotation(Annotations.Entry e) {
        // Whole-annotation tombstone: a highlight is deleted in
        // its entirety (full stored range), never just the part
        // that was tapped/selected (Kang, 2026-12-13). Deletion
        // propagates and stale devices cannot resurrect it
        // (merge by UUID, newest stamp wins).
        store.upsertAnnotation(Annotations.tombstoneWhole(e,
                System.currentTimeMillis()));
        refreshHighlights();
        refreshBookmarkRibbon();
        refreshQuickPanel();
        toast(e.isHighlight() ? "已刪除整條畫線，同步中…"
                : "已刪除，同步中…");
        runSync(null);
    }

    private void showHighlightsDialog() {
        if (currentBook == null) return;
        LinearLayout list = dialogList();
        if (isPagedImage()) {
            list.addView(label("目前是" + (isComic() ? "漫畫" : "PDF 原版")
                    + "（圖片），無法畫線，請用書籤記錄位置。"
                    + (isComic() ? ""
                            : "切換到 PDF 重排模式即可畫線。"), 15));
            listDialog("畫線", list, 0);
            return;
        }
        List<Annotations.Entry> hls =
                annotationsForCurrent(Annotations.KIND_HIGHLIGHT);
        final AlertDialog[] holder = new AlertDialog[1];
        Button exportHl = bigButton("匯出筆記（書籤＋畫線）");
        exportHl.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            showExportNotesDialog();
        });
        list.addView(exportHl);
        if (hls.isEmpty())
            list.addView(label("尚無畫線。閱讀時長按文字並拖選範圍，"
                    + "放開後選色塊或底線顏色。畫線會同步到雲端。", 15));
        for (Annotations.Entry e : hls) {
            LinearLayout rowL = new LinearLayout(this);
            rowL.setOrientation(LinearLayout.HORIZONTAL);
            String style = Annotations.styleLabel(e.color, e.style);
            Button go = bigButton("【" + style + "】"
                    + positionLabel(e) + "　" + e.quote);
            go.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            go.setBackgroundColor(Annotations.colorArgb(e.color));
            go.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                jumpToOffset(e.offset);
            });
            Button del = bigButton("刪除");
            del.setOnClickListener(v -> {
                deleteAnnotation(e);
                if (holder[0] != null) holder[0].dismiss();
                showHighlightsDialog();
            });
            rowL.addView(go, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            rowL.addView(del);
            list.addView(rowL);
        }
        holder[0] = listDialog("畫線", list, 0);
    }

    /** Colour-wash / coloured-underline / delete choice after a
     *  long-press drag selection. Light yellow/blue/pink
     *  (no green) for both styles; overlapping an existing
     *  highlight offers deleting that whole highlight. */
    private void showHighlightChoice(int start, int end) {
        if (currentBook == null || isPagedImage()
                || currentRawText == null) {
            if (textView != null) textView.clearSelection();
            return;
        }
        String quote = Annotations.snippet(
                currentRawText, start, end, 120);
        List<Annotations.Entry> overlapping =
                Annotations.overlappingHighlights(
                        annotationsForCurrent(
                                Annotations.KIND_HIGHLIGHT),
                        start, end);
        LinearLayout list = dialogList();
        list.addView(label("「" + quote + "」", 15));
        final AlertDialog[] holder = new AlertDialog[1];
        // 查字典 (v2.2): look up the selected word; the
        // selection stays until the dictionary dialog closes.
        Button dictBtn = bigButton("查字典");
        dictBtn.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            String selected = currentRawText.substring(
                    Math.max(0, Math.min(start,
                            currentRawText.length())),
                    Math.max(0, Math.min(end,
                            currentRawText.length())));
            if (textView != null) textView.clearSelection();
            showDictionary(selected);
        });
        list.addView(dictBtn);
        list.addView(label("色塊畫線", 14));
        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        for (String color : Annotations.COLORS) {
            Button b = bigButton(Annotations.colorLabel(color));
            b.setBackgroundColor(Annotations.colorArgb(color));
            b.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                addHighlight(start, end, quote, color, "");
            });
            colorRow.addView(b, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        list.addView(colorRow);
        // Underline also picks a colour (stored as color+style;
        // drawn left of vertical glyphs, below horizontal ones).
        list.addView(label("底線畫線（直排在字左側、橫排在字下方）",
                14));
        LinearLayout underlineRow = new LinearLayout(this);
        underlineRow.setOrientation(LinearLayout.HORIZONTAL);
        for (String color : Annotations.COLORS) {
            Button b = bigButton(Annotations.styleLabel(color,
                    Annotations.STYLE_UNDERLINE));
            b.setBackgroundColor(Annotations.colorArgb(color));
            b.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                addHighlight(start, end, quote, color,
                        Annotations.STYLE_UNDERLINE);
            });
            underlineRow.addView(b, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        list.addView(underlineRow);
        if (!overlapping.isEmpty()) {
            Button cancelHl = bigButton("刪除既有整條畫線（"
                    + overlapping.size() + " 段）");
            cancelHl.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                // Whole highlights, even if the selection only
                // touched part of one: no trimming/splitting.
                long now = System.currentTimeMillis();
                for (Annotations.Entry e : overlapping)
                    store.upsertAnnotation(
                            Annotations.tombstoneWhole(e, now));
                if (textView != null) textView.clearSelection();
                refreshHighlights();
                toast("已刪除整條畫線，同步中…");
                runSync(null);
            });
            list.addView(cancelHl);
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        holder[0] = new AlertDialog.Builder(this)
                .setTitle("查字典／畫線")
                .setView(scroll)
                .setNegativeButton("取消", (d, w) -> {
                    if (textView != null) textView.clearSelection();
                })
                .setOnCancelListener(d -> {
                    if (textView != null) textView.clearSelection();
                })
                .create();
        holder[0].show();
    }

    private void addHighlight(int start, int end, String quote,
            String color, String style) {
        Annotations.Entry e = newAnnotation(Annotations.KIND_HIGHLIGHT);
        e.offset = start;
        e.endOffset = end;
        e.quote = quote;
        e.color = color;
        e.style = style;
        store.upsertAnnotation(e);
        if (textView != null) textView.clearSelection();
        refreshHighlights();
        toast("已畫線（" + Annotations.styleLabel(color, style)
                + "），同步中…");
        runSync(null);
    }

    // ---------- dictionary (v2.2) ----------

    private File dictPackDir() {
        // No-backup dir: the pack is large and re-downloadable,
        // it must not eat the system auto-backup quota.
        return new File(getNoBackupFilesDir(), "dictionary");
    }

    private String dictStatusText() {
        if (dictDownloading)
            return "離線字典包下載中：" + dictDownloadStage;
        if (Dictionary.isPackReady(dictPackDir()))
            return "離線字典包已下載（"
                    + Dictionary.packInfo(dictPackDir()) + "）";
        return "離線字典包尚未下載";
    }

    /** Look up the selected text. Online sends only the
     *  selected word; offline needs the downloaded pack. */
    private void showDictionary(String selectedRaw) {
        String selected = selectedRaw == null ? ""
                : selectedRaw;
        // Look up what the reader sees: with 簡轉繁 on, the
        // selected simplified text is converted first so the
        // traditional-Chinese dictionary can match it.
        if (s2tEnabled) {
            try {
                selected = s2t().convert(selected);
            } catch (Exception ignored) {}
        }
        final String term = Dictionary.cleanSelection(selected);
        if (term.isEmpty()) {
            toast("請先選一個詞再查字典");
            return;
        }
        boolean english = Dictionary.isEnglishTerm(term);
        if ((!english && term.length() > 16)
                || (english && term.length() > 48)) {
            toast("選的文字太長，請選短一點的詞再查字典");
            return;
        }
        if (dictMode == 1
                && !Dictionary.isPackReady(dictPackDir())) {
            promptDictDownload(() -> showDictionary(term));
            return;
        }
        TextView body = label("查詢「" + term + "」中…", 16);
        body.setPadding(dp(18), dp(12), dp(18), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("查字典")
                .setView(scroll)
                .setPositiveButton("關閉", null)
                .create();
        java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic
                        .AtomicBoolean(false);
        dialog.setOnDismissListener(
                d -> cancelled.set(true));
        dialog.show();
        new Thread(() -> {
            String text;
            String title = term;
            try {
                Dictionary.Result r = dictMode == 1
                        ? Dictionary.offlineLookup(
                                dictPackDir(), term)
                        : Dictionary.onlineLookup(term,
                                cancelled);
                if (r == null) {
                    text = "離線字典包裡查無「" + term + "」。";
                } else {
                    title = r.title;
                    String entryBody = r.body;
                    // ECDICT glosses are simplified Chinese;
                    // show them in traditional (Kang).
                    if (dictMode == 1 && english) {
                        try {
                            entryBody = s2t().convert(entryBody);
                        } catch (Exception ignored) {}
                    }
                    text = (r.foundTerm.equals(term) ? ""
                            : "查無「" + term + "」，顯示「"
                                    + r.foundTerm + "」：\n\n")
                            + entryBody
                            + "\n\n" + r.source;
                }
            } catch (Dictionary.NotFound e) {
                text = "查無「" + term + "」。"
                        + (english
                                ? "Wiktionary 沒有這個英文詞條。"
                                : "萌典沒有這個詞條，"
                                        + "可以選短一點再試。");
            } catch (Exception e) {
                text = dictMode == 1
                        ? "離線查字典失敗：" + e.getMessage()
                        : "線上查字典失敗，請確認網路後再試。\n"
                                + "（" + e.getMessage() + "）";
            }
            final String shownText = text;
            final String shownTitle = title;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                dialog.setTitle(shownTitle);
                body.setText(shownText);
                body.setTextIsSelectable(true);
            });
        }).start();
    }

    /** Ask before the one-time offline pack download, then
     *  run {@code after} when it is ready. */
    private void promptDictDownload(Runnable after) {
        if (dictDownloading) {
            toast("離線字典包下載中：" + dictDownloadStage);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("下載離線字典包？")
                .setMessage("離線字典包包含中文辭典"
                        + "＋英漢辭典（含英翻中），下載量約數十至"
                        + "近百 MB，整理後佔用更多，建議在 "
                        + "Wi-Fi 下下載。下載完成後查字典不連網。"
                        + "\n\n也可以改用線上查，不必下載。")
                .setPositiveButton("下載字典包",
                        (d, w) -> startDictDownload(after))
                .setNegativeButton("改用線上查", (d, w) -> {
                    dictMode = 0;
                    saveSettings();
                    if (after != null) after.run();
                })
                .setNeutralButton("取消", null)
                .show();
    }

    private void startDictDownload(Runnable after) {
        if (dictDownloading) return;
        dictDownloading = true;
        dictDownloadStage = "準備中";
        toast("開始下載離線字典包，完成後會通知");
        new Thread(() -> {
            String error = null;
            try {
                Dictionary.downloadPack(dictPackDir(),
                        (stage, percent) -> {
                            dictDownloadStage = stage
                                    + (percent >= 0
                                            ? " " + percent + "%"
                                            : "");
                        });
            } catch (Exception e) {
                error = e.getMessage();
            }
            dictDownloading = false;
            dictDownloadStage = "";
            final String err = error;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (err != null) {
                    toast("離線字典包下載失敗：" + err);
                    return;
                }
                toast("離線字典包下載完成（"
                        + Dictionary.packInfo(dictPackDir())
                        + "）");
                if (!inReader) refreshLibraryOrSettings();
                if (after != null) after.run();
            });
        }).start();
    }

    // ---------- reader extras: search / next episode / TTS / notes ----------

    /** Comic finished: offer the next episode of the series
     *  (same-folder grouping, episode order) instead of making
     *  the reader go back to the shelf. */
    private void offerNextEpisode() {
        if (currentBook == null) return;
        BookStore.Book next = ReaderExtras.nextEpisode(
                store.load(), currentBook);
        if (next == null) {
            toast("已是本系列最後一集");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("本集看完了")
                .setMessage("下一集：" + next.title + "\n要直接續讀嗎？")
                .setPositiveButton("續讀下一集", (d, w) -> {
                    progressUserMoved = true;
                    saveProgress();
                    if (next.uri.isEmpty()) {
                        // Same tap decision as the shelf:
                        // streaming fetch, unsupported-format /
                        // comic-no-sync dialog, or sync download.
                        downloadUndownloadedBook(next);
                    } else {
                        openBook(next);
                    }
                })
                .setNegativeButton("留在本集", null)
                .show();
    }

    /** In-book keyword search (text formats + PDF reflow):
     *  type a word, tap a hit to jump there. */
    private void showBookSearchDialog() {
        if (currentBook == null) return;
        if (isPagedImage()) {
            toast(isComic()
                    ? "漫畫是圖片，無法搜尋文字"
                    : "PDF 原版是圖片，請切換重排模式再搜尋");
            return;
        }
        if (loading || currentRawText == null) {
            toast("書還在載入，等一下再搜尋");
            return;
        }
        final EditText input = new EditText(this);
        input.setHint("輸入關鍵字（人名、詞語）");
        input.setText(lastBookSearchQuery);
        input.setSelectAllOnFocus(true);
        input.setSingleLine(true);
        input.setTextSize(18);
        int pad = dp(20);
        input.setPadding(pad, dp(12), pad, dp(12));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("書內搜尋")
                .setView(input)
                .setPositiveButton("搜尋", (d, w) -> {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) {
                        toast("請先輸入關鍵字");
                        return;
                    }
                    lastBookSearchQuery = q;
                    showBookSearchResults(q);
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        input.requestFocus();
        input.post(() -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null)
                imm.showSoftInput(input,
                        android.view.inputmethod.InputMethodManager
                                .SHOW_IMPLICIT);
        });
    }

    private void showBookSearchResults(String query) {
        if (currentBook == null || currentRawText == null) return;
        String shown = displayText(currentRawText);
        List<ReaderExtras.Hit> hits = ReaderExtras.searchInText(
                shown, query, 200);
        LinearLayout list = dialogList();
        if (hits.isEmpty()) {
            list.addView(label("找不到「" + query + "」。", 15));
            listDialog("搜尋結果", list, 0);
            return;
        }
        list.addView(label("找到 " + hits.size() + " 處"
                + (hits.size() >= 200 ? "（只列前 200 處）" : "")
                + "，點按跳過去：", 15));
        final AlertDialog[] holder = new AlertDialog[1];
        int len = Math.max(1, shown.length());
        for (ReaderExtras.Hit h : hits) {
            String pct = String.format(Locale.TAIWAN, "%.0f%%",
                    h.offset * 100.0 / len);
            Button b = bigButton("[" + pct + "] " + h.snippet);
            b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                jumpToOffset(h.offset);
            });
            list.addView(b);
        }
        holder[0] = listDialog("搜尋「" + query + "」", list, 0);
    }

    /** Export bookmarks + highlights of the open book as a
     *  plain-text file (save / copy / share). */
    private void showExportNotesDialog() {
        if (currentBook == null) return;
        List<Annotations.Entry> bm =
                annotationsForCurrent(Annotations.KIND_BOOKMARK);
        List<Annotations.Entry> hl =
                annotationsForCurrent(Annotations.KIND_HIGHLIGHT);
        if (bm.isEmpty() && hl.isEmpty()) {
            toast("這本書還沒有書籤或畫線可匯出");
            return;
        }
        String date = new SimpleDateFormat("yyyy-MM-dd HH:mm",
                Locale.TAIWAN).format(new Date());
        final String text = ReaderExtras.notesExport(
                currentBook.title, bm, hl, date);
        final String name = ReaderExtras.notesFileName(
                currentBook.title);
        LinearLayout list = dialogList();
        list.addView(label("書籤 " + bm.size() + " 條、畫線 "
                + hl.size() + " 條，匯出成文字檔：", 15));
        final AlertDialog[] holder = new AlertDialog[1];
        Button save = bigButton("儲存成文字檔（選位置）");
        save.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            pendingNotesText = text;
            pendingNotesName = name;
            Intent intent = new Intent(
                    Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, name);
            try {
                startActivityForResult(intent, REQ_EXPORT_NOTES);
            } catch (Exception e) {
                pendingNotesText = null;
                toast("找不到可儲存的檔案管理程式");
            }
        });
        list.addView(save);
        Button copy = bigButton("複製到剪貼簿");
        copy.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            copyToClipboard(name, text);
            toast("筆記已複製，可貼到其他程式");
        });
        list.addView(copy);
        Button share = bigButton("分享到其他程式");
        share.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_SUBJECT, name);
            intent.putExtra(Intent.EXTRA_TEXT, text);
            try {
                startActivity(Intent.createChooser(
                        intent, "分享筆記"));
            } catch (Exception e) {
                toast("沒有可分享的程式");
            }
        });
        list.addView(share);
        holder[0] = listDialog("匯出筆記", list, 0);
    }

    /** TTS toggle: system voice reads from the current page,
     *  page follows, progress saved as it goes. Manual page
     *  turns / leaving the book stop it. */
    private void toggleTts() {
        if (ttsSpeaking) {
            stopTts(false);
            toast("已停止朗讀");
            return;
        }
        if (currentBook == null) return;
        if (isPagedImage()) {
            toast(isComic()
                    ? "漫畫是圖片，無法朗讀"
                    : "PDF 原版是圖片，請切換重排模式再朗讀");
            return;
        }
        if (loading || currentRawText == null) {
            toast("書還在載入，等一下再朗讀");
            return;
        }
        String shown = displayText(currentRawText);
        int start = textView != null
                ? textView.getCurrentOffset() : currentBook.offset;
        // 150-char chunks: a 400-char chunk runs over a
        // minute, so a speed change waiting for the next
        // chunk sounded like no change at all (Kang
        // 2027-01-01).
        ttsChunks = ReaderExtras.ttsChunks(shown, start, 150);
        if (ttsChunks.isEmpty()) {
            toast("這一頁之後沒有可朗讀的文字");
            return;
        }
        ttsChunkIndex = 0;
        ttsBook = currentBook;
        if (tts != null && ttsReady) {
            startSpeakingChunks();
            return;
        }
        toast("準備語音中…");
        ttsReady = false;
        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) {
                ttsReady = false;
                toast("這台裝置沒有可用的語音引擎，無法朗讀");
                return;
            }
            int r = tts.setLanguage(Locale.TAIWAN);
            if (r == TextToSpeech.LANG_MISSING_DATA
                    || r == TextToSpeech.LANG_NOT_SUPPORTED)
                r = tts.setLanguage(Locale.CHINESE);
            if (r == TextToSpeech.LANG_MISSING_DATA
                    || r == TextToSpeech.LANG_NOT_SUPPORTED)
                toast("語音引擎可能沒有中文語音，朗讀效果有限");
            tts.setOnUtteranceProgressListener(
                    new UtteranceProgressListener() {
                        @Override public void onStart(String id) {}
                        @Override public void onDone(String id) {
                            runOnUiThread(() -> {
                                if (!ttsSpeaking
                                        || !id.equals(
                                            ttsCurrentUtteranceId))
                                    return;
                                ttsChunkIndex++;
                                speakNextChunk();
                            });
                        }
                        @Override public void onError(String id) {
                            runOnUiThread(() -> {
                                if (!ttsSpeaking
                                        || !id.equals(
                                            ttsCurrentUtteranceId))
                                    return;
                                ttsChunkIndex++;
                                speakNextChunk();
                            });
                        }
                        @Override public void onStop(
                                String id, boolean interrupted) {
                            // Flushed by a speed-change restart
                            // or stopTts; the new utterance (or
                            // the stop) already owns the state.
                        }
                    });
            ttsReady = true;
            if (ttsBook == currentBook && inReader)
                startSpeakingChunks();
        });
    }

    /** Sets TTS speed. While speaking, the current chunk
     *  restarts at once at the new speed: setSpeechRate
     *  only affects later utterances, and waiting for the
     *  next chunk made the change inaudible (Kang
     *  2027-01-01). The flushed utterance's callbacks are
     *  ignored via ttsCurrentUtteranceId. */
    private void applyTtsRate(int idx) {
        ttsRateIndex = ReaderExtras.clampTtsRateIndex(idx);
        saveSettings();
        int r = TextToSpeech.SUCCESS;
        if (tts != null && ttsReady)
            r = tts.setSpeechRate(
                    ReaderExtras.ttsRate(ttsRateIndex));
        refreshQuickPanel();
        if (r == TextToSpeech.ERROR) {
            toast("這台語音引擎不支援調整朗讀速度");
            return;
        }
        boolean restart = ttsSpeaking && tts != null && ttsReady
                && ttsChunks != null
                && ttsChunkIndex < ttsChunks.size();
        if (restart) speakNextChunk();
        toast("朗讀速度 "
                + ReaderExtras.TTS_RATE_LABELS[ttsRateIndex]
                + (restart ? "（這段重新唸）" : ""));
    }

    private void startSpeakingChunks() {
        ttsSpeaking = true;
        refreshQuickPanel();
        toast("開始朗讀（快速面板或設定可停止）");
        speakNextChunk();
    }

    private void speakNextChunk() {
        if (!ttsSpeaking || tts == null) return;
        if (ttsChunks == null
                || ttsChunkIndex >= ttsChunks.size()) {
            stopTts(false);
            toast("朗讀完畢");
            return;
        }
        ReaderExtras.Chunk c = ttsChunks.get(ttsChunkIndex);
        // Follow along: turn to the chunk's page and save
        // progress there, without stamping a manual jump sync
        // on every chunk (saveProgress on stop/close syncs).
        statsLastActivityAt = System.currentTimeMillis();
        if (textView != null
                && c.start >= textView.getCurrentPageEndOffset())
            textView.goToOffset(c.start);
        if (currentBook != null && ttsBook == currentBook) {
            currentBook.offset = c.start;
            progressUserMoved = true;
            currentBook.updatedAt = System.currentTimeMillis();
            store.upsert(currentBook);
            updateFooter();
        }
        tts.setSpeechRate(ReaderExtras.ttsRate(ttsRateIndex));
        ttsCurrentUtteranceId =
                "habao-" + ttsChunkIndex + "-" + (++ttsUtteranceSeq);
        tts.speak(c.text, TextToSpeech.QUEUE_FLUSH, null,
                ttsCurrentUtteranceId);
    }

    private void stopTts(boolean shutdown) {
        boolean was = ttsSpeaking;
        ttsSpeaking = false;
        ttsChunks = null;
        ttsBook = null;
        if (tts != null) {
            try { tts.stop(); } catch (Exception ignored) {}
            if (shutdown) {
                try { tts.shutdown(); } catch (Exception ignored) {}
                tts = null;
                ttsReady = false;
            }
        }
        if (was) {
            saveProgress();
            refreshQuickPanel();
        }
    }

    // ---------- text loading ----------
    private File cacheFile(String suffix) {
        return new File(getCacheDir(), currentBook.id + suffix);
    }

    private String pdfCacheSuffix(BookStore.Book book) {
        String dir = book.pdfDirection == 1 ? "vertical"
                : book.pdfDirection == 2 ? "horizontal" : "auto";
        return "-pdf-v" + PdfText.ALGORITHM_VERSION + "-" + dir + ".txt";
    }

    /** Per-book figure cache for PDF reflow (v1.3 image markers). */
    private File pdfImageDir(BookStore.Book book) {
        return new File(getCacheDir(), book.id + "-images-v"
                + PdfText.ALGORITHM_VERSION);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursive(c);
        f.delete();
    }

    private void clearPdfCaches(BookStore.Book book) {
        String[] suffixes = {"-pdf.txt",
                "-pdf-v2-auto.txt", "-pdf-v2-vertical.txt", "-pdf-v2-horizontal.txt",
                "-pdf-v" + PdfText.ALGORITHM_VERSION + "-auto.txt",
                "-pdf-v" + PdfText.ALGORITHM_VERSION + "-vertical.txt",
                "-pdf-v" + PdfText.ALGORITHM_VERSION + "-horizontal.txt"};
        for (String suf : suffixes) {
            new File(getCacheDir(), book.id + suf).delete();
            new File(getCacheDir(), book.id + suf + ".meta").delete();
        }
        deleteRecursive(pdfImageDir(book));
    }

    private PdfReflow.Direction pdfDirectionEnum(BookStore.Book book) {
        return book.pdfDirection == 1 ? PdfReflow.Direction.VERTICAL
                : book.pdfDirection == 2 ? PdfReflow.Direction.HORIZONTAL
                : PdfReflow.Direction.AUTO;
    }

    /** Reader error page: plain words, always horizontal —
     *  a vertical book must not render the explanation as
     *  vertical columns of single letters (Kang's screenshot),
     *  and provider English stacks never reach the screen. */
    private void showReaderError(String kind,
                                 BookStore.Book book, Throwable e) {
        loading = false;
        pdfImage.setVisibility(View.GONE);
        textView.setVisibility(View.VISIBLE);
        textView.setVertical(false);
        String msg = e instanceof OutOfMemoryError
                ? "這本書太大了，裝置記憶體不足，無法開啟。"
                : e != null ? e.getMessage() : null;
        textView.setBookText(LocalDirs.openFailureMessage(kind,
                book != null ? book.title : "", msg), 0);
        updateFooter();
    }

    private void loadTextBook() {
        loading = true;
        textView.setVisibility(View.VISIBLE);
        pdfImage.setVisibility(View.GONE);
        textView.setBookText("載入中…\n\n" + currentBook.title, 0);
        final BookStore.Book book = currentBook;
        new Thread(() -> {
            try {
                // v1.29: image MOBI/AZW3/EPUB (comic) must not go
                // through the text parser — whole-book reads
                // OOM-crashed on Kang's 伊藤潤二 MOBI and 龍狼傳
                // EPUB, leaving 載入中 forever. Probe small
                // entries only; image-dominant books switch to
                // the comic reader and stream pages to disk.
                if (isMobiFormat(book.format)
                        || "epub".equals(book.format)) {
                    boolean imageBook;
                    try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                        imageBook = isMobiFormat(book.format)
                                ? MobiBook.isImageBook(MobiBook.probe(
                                        bookChannel(fd)))
                                : EpubBook.isImageBook(EpubBook.probe(
                                        bookChannel(fd)));
                    }
                    if (imageBook) {
                        runOnUiThread(() -> {
                            if (currentBook != book) return;
                            imageBookComic = true;
                            buildReaderUi();
                            loadComic();
                        });
                        return;
                    }
                }
                // Older caches expire via the versioned name: v1.0
                // ("-pdf.txt") held scrambled text for vertical books, v1.1/
                // v1.2 ("-pdf-v2-…") has no figure markers.
                new File(getCacheDir(), book.id + "-pdf.txt").delete();
                for (String old : new String[]{"-pdf-v2-auto.txt",
                        "-pdf-v2-vertical.txt", "-pdf-v2-horizontal.txt"}) {
                    new File(getCacheDir(), book.id + old).delete();
                    new File(getCacheDir(), book.id + old + ".meta").delete();
                }
                boolean isPdf = book.format.equals("pdf");
                File cache = cacheFile(isPdf ? pdfCacheSuffix(book)
                        : book.format.equals("epub") ? "-epub.txt"
                        : "-text-v1.txt");
                String text = null;
                String note = "";
                List<Annotations.TocEntry> toc = new ArrayList<>();
                String tocNote = "";
                if (cache.exists() && cache.length() > 0) {
                    text = readFile(cache);
                    // Figure markers without their image cache (e.g. system
                    // cleared part of the cache) need a fresh extraction.
                    if (text.contains("[[IMG:")
                            && !pdfImageDir(book).isDirectory()) {
                        text = null;
                    }
                }
                if (text != null) {
                    if (isPdf) {
                        File meta = new File(cache.getPath() + ".meta");
                        if (meta.exists()) {
                            book.pdfDetected = readFile(meta).trim().equals("vertical") ? 1 : 2;
                        }
                    }
                } else if (book.format.equals("epub")) {
                    try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                        EpubParser.Result r = EpubBook.parseText(
                                bookChannel(fd));
                        if (!r.title.isEmpty()) book.title = r.title;
                        text = r.text;
                        toc = r.toc;
                    }
                    writeFile(cache, text);
                    saveTocCache(book, toc);
                } else if (isPdf) {
                    PdfReflow.Result result;
                    try (InputStream is = openBookStream(book.uri)) {
                        result = PdfText.extract(this, is, pdfDirectionEnum(book),
                                (page, total) -> runOnUiThread(() -> {
                            if (loading && currentBook == book) {
                                footer.setText("PDF 重新排版處理中… " + page + " / " + total + " 頁");
                            }
                        }), pdfImageDir(book));
                    }
                    text = result.text;
                    toc = result.outline;
                    Annotations.fillOffsetsFromPages(toc,
                            result.pageOffsets);
                    saveTocCache(book, toc);
                    book.pdfDetected = result.vertical ? 1 : 2;
                    if ("__NO_TEXT_LAYER__".equals(text)) {
                        runOnUiThread(() -> {
                            loading = false;
                            textView.setBookText("這本 PDF 似乎是掃描圖片、沒有文字層，無法重新排版。\n\n"
                                    + "請點中央開啟設定，切換回「PDF 原版」模式閱讀。", 0);
                            updateFooter();
                        });
                        return;
                    }
                    writeFile(cache, text);
                    writeFile(new File(cache.getPath() + ".meta"),
                            book.pdfDetected == 1 ? "vertical" : "horizontal");
                } else {
                    // v1.7 text formats: TXT/MOBI/AZW3/FB2/DOCX/HTML/MD/RTF.
                    // MOBI streams record by record (never readAll).
                    TextBookParser.Result r;
                    if (isMobiFormat(book.format)) {
                        try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                            r = MobiBook.parseText(bookChannel(fd));
                        }
                    } else {
                        try (InputStream is = openBookStream(book.uri)) {
                            r = TextBookParser.parse(book.format, is);
                        }
                    }
                    if (!r.title.isEmpty()
                            && (book.title.isEmpty()
                            || book.title.equals("未命名書籍")))
                        book.title = r.title;
                    text = r.text;
                    note = r.note;
                    if (!r.images.isEmpty()) {
                        File dir = pdfImageDir(book);
                        deleteRecursive(dir);
                        dir.mkdirs();
                        for (Map.Entry<String, byte[]> e : r.images.entrySet()) {
                            // BitmapFactory sniffs content, so the .png
                            // suffix is fine for JPEG/GIF/etc. bytes.
                            try (OutputStream os = new FileOutputStream(
                                    new File(dir, e.getKey() + ".png"))) {
                                os.write(e.getValue());
                            }
                        }
                    }
                    writeFile(cache, text);
                }
                // TOC when text came from cache (v1.21): cached
                // TOC first, else re-parse source for TOC only
                // (EPUB nav/NCX, PDF outline), else chapter
                // detection over the extracted text.
                if (toc.isEmpty()) toc = loadTocCache(book);
                if (toc.isEmpty() && book.format.equals("epub")) {
                    try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                        toc = EpubBook.parseText(bookChannel(fd)).toc;
                        saveTocCache(book, toc);
                    } catch (Exception ignored) {}
                }
                if (toc.isEmpty() && isPdf) {
                    try (InputStream is = openBookStream(book.uri)) {
                        toc = PdfText.extractOutline(this, is);
                        saveTocCache(book, toc);
                    } catch (Exception ignored) {}
                }
                if (isPdf && !toc.isEmpty())
                    Annotations.fillOffsetsFromPages(toc,
                            Annotations.pageOffsetsFromReflowText(text));
                if (toc.isEmpty()) {
                    toc = Annotations.detectChapters(text);
                    if (!toc.isEmpty()) tocNote = "章節偵測";
                } else if (book.format.equals("epub")) {
                    tocNote = "EPUB 目錄";
                } else if (isPdf) {
                    tocNote = "PDF 大綱";
                }
                final List<Annotations.TocEntry> finalToc = toc;
                final String finalTocNote = tocNote;
                // v1.12: if a newer stored record appeared while
                // loading (sync), restore from it, not the snapshot.
                for (BookStore.Book b : store.load()) {
                    if (SyncCore.sameBook(book.toRecord(), b.toRecord())
                            && b.updatedAt > book.updatedAt) {
                        book.offset = b.offset;
                        book.pdfPage = b.pdfPage;
                        book.updatedAt = b.updatedAt;
                        break;
                    }
                }
                // v1.12: extracted-text length can differ across
                // devices (PDF reflow direction/markers). Rescale
                // the offset so the percentage is preserved instead
                // of the same offset silently meaning ~half as much.
                // No updatedAt stamp: opening is not a page turn.
                book.offset = ProgressCore.rescaleOffset(book.offset,
                        book.textLen, text.length());
                book.textLen = text.length();
                store.upsert(book);
                final String finalText = text;
                final String shownText = displayText(text);
                final String finalNote = note;
                runOnUiThread(() -> {
                    if (currentBook != book) return;
                    loading = false;
                    if (!finalNote.isEmpty()) toast(finalNote);
                    currentRawText = finalText;
                    currentToc = finalToc;
                    tocSourceNote = finalTocNote;
                    textView.setFontSizePx(spToPx(fontSp));
                    textView.setVertical(vertical);
                    applyTextLayout();
                    textView.setImageDir(pdfImageDir(book),
                            finalText.contains("[[IMG:"));
                    textView.setBookText(shownText, book.offset);
                    refreshHighlights();
                    updateFooter();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    if (currentBook != book) return;
                    showReaderError("", book, e);
                });
            }
        }).start();
    }

    // ---------- comic reader (v1.7) ----------

    private File comicCacheDir(BookStore.Book book) {
        return new File(getCacheDir(), book.id + "-comic-v1");
    }

    private void loadComic() {
        loading = true;
        textView.setVisibility(View.GONE);
        pdfImage.setVisibility(View.VISIBLE);
        pdfImage.setImageBitmap(null);
        footer.setText("漫畫載入中… " + currentBook.title);
        final BookStore.Book book = currentBook;
        comicDir = comicCacheDir(book);
        comicPages = ComicArchive.readManifest(comicDir);
        comicSpreadMap = null;
        comicSpreads = null;
        comicBitmap = null;
        comicBitmapPage = -1;
        comicNextBitmap = null;
        comicNextPage = -1;
        final List<String> cached = comicPages;
        // Extraction (first open) and the page-dimension scan for
        // spread detection both run off the UI thread; dimensions
        // are cached in the comic cache dir (dims.txt) so reopening
        // does not rescan every image header.
        new Thread(() -> {
            File temp = null;
            try {
                List<String> pages = cached;
                if (pages == null && "epub".equals(book.format)) {
                    // Image EPUB: stream spine page images one by
                    // one straight from the fd (ZIP directory
                    // reads, no temp copy, no whole-book RAM).
                    deleteRecursive(comicDir);
                    try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                        pages = EpubBook.extractImages(bookChannel(fd),
                                comicDir,
                                (done, total) -> runOnUiThread(() -> {
                                    if (loading && currentBook == book)
                                        footer.setText("漫畫解壓縮中… " + done
                                                + " / " + total + " 頁");
                                }));
                    }
                }
                if (pages == null && isMobiFormat(book.format)) {
                    // Image MOBI: stream image records page by page
                    // straight from the fd, no temp copy of the book.
                    deleteRecursive(comicDir);
                    try (ParcelFileDescriptor fd = openBookFd(book.uri)) {
                        pages = MobiBook.extractImages(bookChannel(fd),
                                comicDir,
                                (done, total) -> runOnUiThread(() -> {
                                    if (loading && currentBook == book)
                                        footer.setText("漫畫解壓縮中… " + done
                                                + " / " + total + " 頁");
                                }));
                    }
                }
                if (pages == null) {
                    File source;
                    Uri u = Uri.parse(book.uri);
                    if ("file".equals(u.getScheme())) {
                        source = new File(u.getPath());
                    } else {
                        // Archive readers need a real file (random access).
                        temp = new File(getCacheDir(),
                                book.id + "-comic-src." + book.format);
                        try (InputStream is = openBookStream(book.uri);
                             OutputStream os = new BufferedOutputStream(
                                     new FileOutputStream(temp))) {
                            byte[] buf = new byte[65536];
                            int n;
                            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        }
                        source = temp;
                    }
                    deleteRecursive(comicDir);
                    pages = ComicArchive.extract(
                            book.format, source, comicDir,
                            (done, total) -> runOnUiThread(() -> {
                                if (loading && currentBook == book)
                                    footer.setText("漫畫解壓縮中… " + done
                                            + " / " + total + " 頁");
                            }));
                }
                final List<String> ready = pages;
                final boolean[] spreads = scanComicSpreads(ready);
                runOnUiThread(() -> {
                    if (currentBook != book) return;
                    loading = false;
                    comicPages = ready;
                    comicSpreads = spreads;
                    comicSpreadMap = ComicSpread.build(
                            spreads, comicSplitRightFirst);
                    // Map stored progress (physical pages from an
                    // old version / split-off device, or logical
                    // pages from a split-on device) onto this
                    // device's basis. No updatedAt stamp: opening
                    // a book is not a progress change (v1.12).
                    book.pdfPage = comicSpreadMap.convertStored(
                            book.pdfPage, book.pdfTotal, comicSplitSpread);
                    book.pdfTotal =
                            comicSpreadMap.total(comicSplitSpread);
                    store.upsert(book);
                    currentToc = new ArrayList<>();
                    tocSourceNote = "漫畫無目錄，以書籤為主";
                    renderComicPage();
                    updateFooter();
                });
            } catch (Throwable e) {
                deleteRecursive(comicDir);
                runOnUiThread(() -> {
                    if (currentBook != book) return;
                    showReaderError("漫畫", book, e);
                });
            } finally {
                if (temp != null) temp.delete();
            }
        }).start();
    }

    /**
     * Spread flags for the extracted pages, from image dimensions
     * (bounds-only decode, no pixels). Cached as dims.txt in the
     * comic cache dir; undecodable pages (TIFF etc.) get 0x0 and
     * are never split. Runs on a background thread.
     */
    private boolean[] scanComicSpreads(List<String> pages) {
        int n = pages.size();
        int[] widths = new int[n];
        int[] heights = new int[n];
        File dimsFile = new File(comicDir, "dims.txt");
        boolean cached = false;
        try {
            if (dimsFile.isFile()) {
                List<String> lines = new ArrayList<>();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(
                                new FileInputStream(dimsFile),
                                StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) lines.add(line.trim());
                }
                if (lines.size() == n) {
                    cached = true;
                    for (int i = 0; i < n; i++) {
                        String[] wh = lines.get(i).split("x");
                        widths[i] = Integer.parseInt(wh[0]);
                        heights[i] = Integer.parseInt(wh[1]);
                    }
                }
            }
        } catch (Exception ignored) {
            cached = false;
        }
        if (!cached) {
            for (int i = 0; i < n; i++) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(
                        new File(comicDir, pages.get(i)).getPath(), bounds);
                widths[i] = Math.max(0, bounds.outWidth);
                heights[i] = Math.max(0, bounds.outHeight);
            }
            try (OutputStream os = new BufferedOutputStream(
                    new FileOutputStream(dimsFile))) {
                for (int i = 0; i < n; i++)
                    os.write((widths[i] + "x" + heights[i] + "\n")
                            .getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
        }
        return ComicSpread.detect(widths, heights);
    }

    /**
     * Apply a spread-splitting setting change. While reading a
     * comic, the position is converted by page/half identity so
     * the same content stays on screen; this is not a progress
     * change, so updatedAt is not stamped (v1.12 rule).
     */
    private void applyComicSplitSetting(boolean split, boolean rightFirst) {
        boolean wasSplit = comicSplitSpread;
        boolean wasRightFirst = comicSplitRightFirst;
        if (split == wasSplit && rightFirst == wasRightFirst) return;
        comicSplitSpread = split;
        comicSplitRightFirst = rightFirst;
        saveSettings();
        if (!isComic() || comicPages == null || comicSpreads == null)
            return;
        ComicSpread oldMap = comicSpreadMap;
        comicSpreadMap = ComicSpread.build(comicSpreads, rightFirst);
        int page = currentBook.pdfPage;
        if (wasSplit && split && oldMap != null)
            page = oldMap.convertOrder(comicSpreadMap, page);
        else
            page = comicSpreadMap.convertToggle(page, wasSplit, split);
        currentBook.pdfPage = page;
        currentBook.pdfTotal = comicSpreadMap.total(split);
        store.upsert(currentBook);
        comicBitmap = null;
        comicBitmapPage = -1;
        comicNextBitmap = null;
        comicNextPage = -1;
        pagePanX = 0f; pagePanY = 0f;
        renderComicPage();
        updateFooter();
    }


    // ---------- paged-image pinch zoom (PDF original + comics) ----------

    /** Margin inset rect {mL, mT, cw, ch} for the paged-image view. */
    private float[] pagedInset() {
        int vw = pdfImage.getWidth(), vh = pdfImage.getHeight();
        int mL = effMarginPx(marginLeftDp, ReaderLayout.MARGIN_SIDE_BASE_DP);
        int mT = effMarginPx(marginTopDp, ReaderLayout.MARGIN_TOP_BASE_DP);
        int cw = Math.max(1, vw - mL
                - effMarginPx(marginRightDp, ReaderLayout.MARGIN_SIDE_BASE_DP));
        int ch = Math.max(1, vh - mT
                - effMarginPx(marginBottomDp, ReaderLayout.MARGIN_BOTTOM_BASE_DP));
        return new float[]{mL, mT, cw, ch};
    }

    private void clampPagePan() {
        if (pageContentW <= 0 || pageContentH <= 0) return;
        float[] in = pagedInset();
        float fit = ZoomMath.fitScale(pageContentW, pageContentH, in[2], in[3]);
        pagePanX = ZoomMath.clampPanAxis(pagePanX,
                ZoomMath.dispW(pageContentW, fit, pdfZoom), in[2]);
        pagePanY = ZoomMath.clampPanAxis(pagePanY,
                ZoomMath.dispH(pageContentH, fit, pdfZoom), in[3]);
    }

    /** Pinch: zoom about the two-finger focal point (1x..5x). */
    private void applyPinchZoom(float fx, float fy, float newZoom) {
        newZoom = ZoomMath.clampZoom(newZoom);
        if (pageContentW > 0 && pageContentH > 0) {
            float[] in = pagedInset();
            float fit = ZoomMath.fitScale(pageContentW, pageContentH, in[2], in[3]);
            float[] pan = ZoomMath.focalPan(fx, fy, in[0], in[1], in[2], in[3],
                    pageContentW, pageContentH, fit, pdfZoom, newZoom,
                    pagePanX, pagePanY);
            pagePanX = pan[0]; pagePanY = pan[1];
        }
        pdfZoom = newZoom;
        if (pdfZoom > ZoomMath.FIT_EPSILON && bookmarkRibbon != null)
            bookmarkRibbon.setVisibility(View.GONE);
        scheduleZoomRender();
    }

    /** Double-tap: fit -> 2x about the tap point; zoomed -> fit. */
    private void toggleDoubleTapZoom(float fx, float fy) {
        if (pdfZoom > ZoomMath.FIT_EPSILON) {
            pdfZoom = 1f; pagePanX = 0f; pagePanY = 0f;
            refreshPagedImageAfterZoom();
        } else {
            applyPinchZoom(fx, fy, 2f);
            refreshPagedImageAfterZoom();
        }
    }

    /** Throttled re-render during pinch/pan (PDF re-render is the
     *  expensive part; ~11fps is plenty on e-ink and the final
     *  render on gesture end is always full quality). */
    private void scheduleZoomRender() {
        long now = System.currentTimeMillis();
        if (now - lastZoomRenderAt >= 90) {
            lastZoomRenderAt = now;
            renderPagedImage();
            return;
        }
        if (pendingZoomRender == null) {
            pendingZoomRender = () -> {
                pendingZoomRender = null;
                lastZoomRenderAt = System.currentTimeMillis();
                renderPagedImage();
            };
            zoomHandler.postDelayed(pendingZoomRender, 90);
        }
    }

    private void renderPagedImage() {
        if (!isPagedImage()) return;
        if (isComic()) renderComicPage(); else renderPdfPage();
    }

    /** Gesture finished: render crisp. Comics re-decode at higher
     *  resolution when zoomed so the page stays sharp (bounded in
     *  decodeComicPage); PDF always re-renders the visible region
     *  at view resolution, so it is already crisp at any zoom. */
    private void refreshPagedImageAfterZoom() {
        if (pendingZoomRender != null) {
            zoomHandler.removeCallbacks(pendingZoomRender);
            pendingZoomRender = null;
        }
        // Effective on-screen source width: a split half-page only
        // shows half the decoded bitmap width (v1.18).
        int effBitmapW = comicBitmap == null ? 0
                : comicHalf(currentBook.pdfPage) == ComicSpread.WHOLE
                        ? comicBitmap.getWidth()
                        : comicBitmap.getWidth() / 2;
        if (isComic() && pdfZoom > ZoomMath.FIT_EPSILON
                && comicBitmap != null && pdfImage.getWidth() > 0
                && effBitmapW < pdfImage.getWidth() * pdfZoom * 0.9f) {
            comicBitmap = null;
            comicBitmapPage = -1; // force higher-res decode
        }
        renderPagedImage();
    }

    private void renderComicPage() {
        if (!isComic() || comicPages == null || comicDir == null) return;
        if (pdfImage.getWidth() <= 0 || pdfImage.getHeight() <= 0) {
            pdfImage.post(this::renderComicPage);
            return;
        }
        int page = Math.max(0, Math.min(currentBook.pdfPage,
                pagedImageTotal() - 1));
        currentBook.pdfPage = page;
        int physical = comicPhysicalPage(page);
        int half = comicHalf(page);
        Bitmap bmp = comicBitmapFor(physical);
        int vw = pdfImage.getWidth(), vh = pdfImage.getHeight();
        // v1.9 margins inset the comic page area (v1.18: top/left/
        // right +20dp base, bottom as set, 0 = flush).
        int mL = effMarginPx(marginLeftDp, ReaderLayout.MARGIN_SIDE_BASE_DP), mT = effMarginPx(marginTopDp, ReaderLayout.MARGIN_TOP_BASE_DP);
        int mR = effMarginPx(marginRightDp, ReaderLayout.MARGIN_SIDE_BASE_DP), mB = effMarginPx(marginBottomDp, ReaderLayout.MARGIN_BOTTOM_BASE_DP);
        int cw = Math.max(1, vw - mL - mR), ch = Math.max(1, vh - mT - mB);
        Bitmap canvas = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
        canvas.eraseColor(Color.WHITE);
        android.graphics.Canvas c = new android.graphics.Canvas(canvas);
        if (bmp != null) {
            // Fit inside the inset area either way so no edge of
            // the page is clipped by the margins (v1.15); the
            // chosen fit dimension is the binding one unless the
            // other dimension would overflow.
            // Spread split (v1.18): content is one half of the
            // image; pinch zoom/pan geometry uses the half size,
            // so zooming a split page behaves like a single page.
            int srcLeft = half == ComicSpread.RIGHT ? bmp.getWidth() / 2 : 0;
            int srcRight = half == ComicSpread.LEFT
                    ? bmp.getWidth() / 2 : bmp.getWidth();
            int contentW = Math.max(1, srcRight - srcLeft);
            pageContentW = contentW; pageContentH = bmp.getHeight();
            clampPagePan();
            float scale = ZoomMath.fitScale(contentW, bmp.getHeight(), cw, ch)
                    * pdfZoom;
            float dstLeft = ZoomMath.left(mL, cw, contentW * scale, pagePanX);
            float dstTop = ZoomMath.top(mT, ch, bmp.getHeight() * scale, pagePanY);
            c.drawBitmap(bmp,
                    new android.graphics.Rect(srcLeft, 0, srcRight,
                            bmp.getHeight()),
                    new android.graphics.RectF(dstLeft, dstTop,
                            dstLeft + contentW * scale,
                            dstTop + bmp.getHeight() * scale),
                    new android.graphics.Paint(
                            android.graphics.Paint.FILTER_BITMAP_FLAG));
        } else {
            // Undecodable page (TIFF, AVIF/HEIC on older Android, ...):
            // clear message instead of a crash or a blank page.
            String ext = BookFormats.imageExt(comicPages.get(physical))
                    .toUpperCase(Locale.ROOT);
            android.graphics.Paint paint = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK);
            paint.setTextSize(spToPx(18));
            paint.setTextAlign(android.graphics.Paint.Align.CENTER);
            String[] lines = {
                    "此頁圖片無法顯示（" + ext + "）",
                    "TIFF 不支援；AVIF/HEIC 依裝置",
                    "Android 版本的解碼能力。",
                    "可點按或用音量鍵跳到下一頁。"};
            float y = vh / 2f - spToPx(18) * 1.8f;
            for (String line : lines) {
                c.drawText(line, vw / 2f, y, paint);
                y += spToPx(18) * 1.5f;
            }
        }
        pdfImage.setImageBitmap(canvas);
        updateFooter();
        preloadNextComicPage(page);
    }

    /** Decode a comic page downsampled to the view size (OOM-safe).
     *  GIF shows its first frame. Returns null when undecodable. */
    private Bitmap comicBitmapFor(int page) {
        if (page == comicBitmapPage && comicBitmap != null)
            return comicBitmap;
        if (page == comicNextPage && comicNextBitmap != null) {
            comicBitmap = comicNextBitmap;
            comicBitmapPage = page;
            comicNextBitmap = null;
            comicNextPage = -1;
            return comicBitmap;
        }
        Bitmap bmp = decodeComicPage(page);
        comicBitmap = bmp;
        comicBitmapPage = page;
        return bmp;
    }

    private Bitmap decodeComicPage(int page) {
        if (comicPages == null || page < 0 || page >= comicPages.size())
            return null;
        File f = new File(comicDir, comicPages.get(page));
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getPath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return decodeWithImageDecoder(f);
            }
            // Decode enough pixels for the current zoom (cap 3x
            // view / ~8MP) so zoomed comic pages stay sharp
            // without unbounded memory.
            float zf = Math.min(pdfZoom, 3f);
            int targetW = Math.max(1, (int) (pdfImage.getWidth() * zf));
            // Split spread: only half the bitmap is shown, so the
            // full image needs twice the width for the same
            // sharpness (still bounded by the 8MP cap below).
            if (comicSplitSpread && comicSpreads != null
                    && page >= 0 && page < comicSpreads.length
                    && comicSpreads[page])
                targetW *= 2;
            int targetH = Math.max(1, (int) (pdfImage.getHeight() * zf));
            while ((long) targetW * targetH > 8_000_000L) {
                targetW = targetW * 3 / 4; targetH = targetH * 3 / 4;
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= targetW
                    && bounds.outHeight / (sample * 2) >= targetH)
                sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(f.getPath(), opts);
            if (bmp == null) bmp = decodeWithImageDecoder(f);
            return bmp;
        } catch (Throwable t) {
            return null;
        }
    }

    /** AVIF/HEIC fallback via ImageDecoder (Android 9+; actual codec
     *  support depends on the device/Android version). */
    private Bitmap decodeWithImageDecoder(File f) {
        if (android.os.Build.VERSION.SDK_INT < 28) return null;
        try {
            android.graphics.ImageDecoder.Source src =
                    android.graphics.ImageDecoder.createSource(f);
            return android.graphics.ImageDecoder.decodeBitmap(src,
                    (decoder, info, source) -> {
                        int w = info.getSize().getWidth();
                        int h = info.getSize().getHeight();
                        float zf = Math.min(pdfZoom, 3f);
                        int targetW = Math.max(1, (int) (pdfImage.getWidth() * zf));
                        int targetH = Math.max(1, (int) (pdfImage.getHeight() * zf));
                        while ((long) targetW * targetH > 8_000_000L) {
                            targetW = targetW * 3 / 4; targetH = targetH * 3 / 4;
                        }
                        int sample = 1;
                        while (w / (sample * 2) >= targetW
                                && h / (sample * 2) >= targetH)
                            sample *= 2;
                        decoder.setTargetSampleSize(sample);
                    });
        } catch (Throwable t) {
            return null;
        }
    }

    private void preloadNextComicPage(int logicalPage) {
        // Preload the physical image behind the next logical page;
        // the other half of a spread is already decoded.
        final int next = comicPhysicalPage(logicalPage + 1);
        if (comicPages == null || logicalPage + 1 >= pagedImageTotal()
                || next == comicNextPage || next == comicBitmapPage) return;
        final BookStore.Book book = currentBook;
        new Thread(() -> {
            Bitmap bmp = decodeComicPage(next);
            runOnUiThread(() -> {
                if (currentBook == book && isComic()) {
                    comicNextBitmap = bmp;
                    comicNextPage = next;
                }
            });
        }).start();
    }

    private String readFile(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void writeFile(File f, String text) {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    // ---------- PDF original ----------
    private void setupPdfOriginal() {
        textView.setVisibility(View.GONE);
        pdfImage.setVisibility(View.VISIBLE);
        try {
            closePdfRenderer();
            pdfFd = openBookFd(currentBook.uri);
            if (pdfFd == null) throw new IOException("無法開啟 PDF 檔案");
            pdfRenderer = new PdfRenderer(pdfFd);
            currentBook.pdfTotal = pdfRenderer.getPageCount();
            if (currentBook.pdfPage >= currentBook.pdfTotal) currentBook.pdfPage = Math.max(0, currentBook.pdfTotal - 1);
            store.upsert(currentBook);
            pdfImage.post(this::renderPdfPage);
            updateFooter();
            // PDF outline for the TOC (best-effort, async).
            final BookStore.Book book = currentBook;
            new Thread(() -> {
                List<Annotations.TocEntry> toc = loadTocCache(book);
                if (toc.isEmpty()) {
                    try (InputStream is = openBookStream(book.uri)) {
                        toc = PdfText.extractOutline(this, is);
                        saveTocCache(book, toc);
                    } catch (Exception ignored) {}
                }
                final List<Annotations.TocEntry> ready = toc;
                runOnUiThread(() -> {
                    if (currentBook == book && isPdfOriginal()) {
                        currentToc = ready;
                        tocSourceNote = ready.isEmpty() ? ""
                                : "PDF 大綱";
                    }
                });
            }).start();
        } catch (Exception e) {
            showReaderError("PDF", currentBook, e);
        }
    }

    private void renderPdfPage() {
        if (pdfRenderer == null || pdfImage.getWidth() <= 0 || pdfImage.getHeight() <= 0) return;
        try {
            PdfRenderer.Page page = pdfRenderer.openPage(currentBook.pdfPage);
            int vw = pdfImage.getWidth(), vh = pdfImage.getHeight();
            Bitmap bmp = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            // v1.9 margins inset the page area (v1.18: top/left/
            // right +20dp base, bottom as set, 0 = flush; at zoom 1
            // the whole page fits inside, nothing clipped).
            int mL = effMarginPx(marginLeftDp, ReaderLayout.MARGIN_SIDE_BASE_DP), mT = effMarginPx(marginTopDp, ReaderLayout.MARGIN_TOP_BASE_DP);
            int cw = Math.max(1, vw - mL - effMarginPx(marginRightDp, ReaderLayout.MARGIN_SIDE_BASE_DP));
            int ch = Math.max(1, vh - mT - effMarginPx(marginBottomDp, ReaderLayout.MARGIN_BOTTOM_BASE_DP));
            pageContentW = page.getWidth(); pageContentH = page.getHeight();
            clampPagePan();
            float fit = ZoomMath.fitScale(page.getWidth(), page.getHeight(), cw, ch);
            float scale = fit * pdfZoom;
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            // Centred in the inset area plus pinch/pan offset. The
            // bitmap is view-sized and the page is rendered through
            // this matrix, so the visible region is always rendered
            // at full view resolution (crisp at 5x, bounded memory).
            m.postTranslate(ZoomMath.left(mL, cw, page.getWidth() * scale, pagePanX),
                    ZoomMath.top(mT, ch, page.getHeight() * scale, pagePanY));
            page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            page.close();
            pdfImage.setImageBitmap(bmp);
            updateFooter();
        } catch (Exception e) {
            toast("PDF 這一頁顯示失敗，檔案可能已損壞");
        }
    }

    private void closePdfRenderer() {
        try { if (pdfRenderer != null) pdfRenderer.close(); } catch (Exception ignored) {}
        try { if (pdfFd != null) pdfFd.close(); } catch (Exception ignored) {}
        pdfRenderer = null;
        pdfFd = null;
    }

    // ---------- light ----------
    /** @param userChanged true when the user moved a slider. All front-light
     *  pathways are attempted on every device (Pubook fix: previously
     *  non-Boox devices only got window brightness + overlay, which e-ink
     *  panels ignore). Window brightness is always applied too as a
     *  fallback; the colour overlay is skipped only when a warmth-capable
     *  hardware pathway accepted the values. */
    private void applyLight(boolean userChanged) {
        // Kang: never override the system-built-in front light on
        // startup / opening settings / opening a book -- calibrated
        // scaling still cannot match the built-in control exactly.
        // Only a manual slider drag or channel toggle this session
        // writes hardware / system brightness / overlay.
        if (userChanged) frontLightTouched = true;
        int[] eff = FrontLightController.effectiveLevels(
                coldLevel, warmLevel, coldOn, warmOn);
        int[] bw = FrontLightController.deriveBrightnessWarmth(eff[0], eff[1]);
        if (userChanged) {
            frontLight.applyDual(coldLevel, warmLevel, coldOn, warmOn);
        }
        if (userChanged) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = Math.max(0.01f, bw[0] / 100f);
            getWindow().setAttributes(lp);
            frontLight.setWindowBrightnessInfo(lp.screenBrightness);
        }
        if (userChanged && warmthOverlay != null) {
            // Colour overlay only as fallback when no warmth-capable
            // hardware pathway accepted the channels; tint follows
            // the derived warmth of the effective levels.
            if (!frontLightTouched || frontLight.isWarmthHardware() || bw[1] == 0 || bw[0] == 0) {
                warmthOverlay.setBackgroundColor(Color.TRANSPARENT);
            } else if (bw[1] > 0) {
                int alpha = (int) (bw[1] / 50f * 70);
                warmthOverlay.setBackgroundColor(Color.argb(alpha, 255, 140, 0));
            } else {
                int alpha = (int) (-bw[1] / 50f * 70);
                warmthOverlay.setBackgroundColor(Color.argb(alpha, 80, 140, 255));
            }
        }
        if (frontLightStatusView != null) {
            frontLightStatusView.setText(frontLightTouched
                    ? "前光控制方式：" + frontLight.getStatus()
                    : "前光：未調整前光，維持系統設定（拖動冷／暖滑桿或切換開關才套用）");
        }
        if (frontLightDiagView != null && frontLightDiagExpanded) {
            frontLightDiagView.setText(frontLight.diagnostics());
        }
    }
    // ---------- sync ----------
    /** Opening / auto sync: same visible, cancellable operation
     *  as manual sync (Kang's 245-second hang was this path).
     *  Silent only when no sync folder is configured. */
    private void runSync(Runnable after) {
        if (sync.getFolderUri() == null) return;
        if (manualSyncRunning) {
            queuePendingSync(after);
            return;
        }
        startFullSync(after);
    }

    private String fontPreviewText() {
        String sample = "";
        if (!isPagedImage() && textView != null) sample = textView.getTextSnippet(90);
        if (sample.length() < 20 || sample.startsWith("載入中")) {
            sample = "這是字體大小預覽。電子墨水閱讀器適合長時間閱讀，"
                    + "調整到舒服的大小再開始讀書。The quick brown fox 123。";
        }
        if (!vertical) return sample;
        // Vertical preview: columns right-to-left, characters top-to-bottom,
        // rendered as monospace-ish rows for the settings panel.
        String clean = sample.replace(" ", "");
        int perCol = 3, cols = 2; // two columns only: keep the preview compact
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < perCol; r++) {
            for (int c = cols - 1; c >= 0; c--) {
                int idx = c * perCol + r;
                sb.append(idx < clean.length() ? clean.charAt(idx) : '　');
                if (c > 0) sb.append(' ');
            }
            if (r < perCol - 1) sb.append('\n');
        }
        return sb.toString();
    }

    // ---------- eye care (tablet / phone) ----------
    /** Known e-ink reader by make/model only (never refresh
     *  rate: ordinary 60 Hz phones/tablets are not e-ink).
     *  Eye care is not applied there at all, so enabling it
     *  cannot add ghosting or slow page turns. */
    private boolean isEinkDevice() {
        return ShelfGridBatch.isEinkMake(
                android.os.Build.MANUFACTURER,
                android.os.Build.BRAND,
                android.os.Build.MODEL,
                android.os.Build.DEVICE,
                android.os.Build.PRODUCT);
    }

    private boolean eyeNightNow() {
        int hour = java.util.Calendar.getInstance()
                .get(java.util.Calendar.HOUR_OF_DAY);
        return EyeCare.isNight(eyeNightMode, hour,
                eyeNightStart, eyeNightEnd);
    }

    /**
     * Apply eye-care colours to the text reading page and
     * its bottom bar only. Shelf and settings stay plain;
     * comic / PDF-original image pages stay plain so images
     * never change colour; known e-ink devices stay plain.
     * Colours never repaginate, so progress is untouched.
     */
    private void applyEyeCare() {
        boolean active = eyeCareEnabled && !isEinkDevice()
                && !isPagedImage();
        boolean night = active && eyeNightNow();
        int bg = EyeCare.bgArgb(active, eyeStrength, night);
        int fg = EyeCare.textArgb(active, eyeStrength, night);
        if (textView != null)
            textView.setEyeColors(bg, fg, night,
                    active && !night);
        if (readerRoot != null)
            readerRoot.setBackgroundColor(bg);
        if (bottomBar != null)
            bottomBar.setBackgroundColor(bg);
        if (footer != null)
            footer.setTextColor(active ? fg : Color.DKGRAY);
        if (progressBar != null) {
            progressBar.setProgressTintList(
                    ColorStateList.valueOf(fg));
            progressBar.setThumbTintList(
                    ColorStateList.valueOf(fg));
        }
    }

    /** Wake at the next auto-night boundary to flip colours;
     *  no polling, nothing scheduled when auto is unused. */
    private void scheduleEyeCareCheck() {
        readerTimerHandler.removeCallbacks(eyeCareTask);
        if (!eyeCareEnabled || isEinkDevice()
                || eyeNightMode != EyeCare.NIGHT_AUTO) return;
        long delay = EyeCare.msUntilNextBoundary(
                java.util.Calendar.getInstance(),
                eyeNightStart, eyeNightEnd) + 1000L;
        readerTimerHandler.postDelayed(eyeCareTask, delay);
    }

    // ---------- settings panel ----------
    /** Dashed divider between settings sections (v1.4): thick black dashes,
     *  clearly visible on e-ink, no animation. */
    private View dashedDivider() {
        View line = new View(this) {
            private final android.graphics.Paint paint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            {
                paint.setColor(Color.BLACK);
                paint.setStrokeWidth(dp(2));
                paint.setPathEffect(new android.graphics.DashPathEffect(
                        new float[]{dp(10), dp(7)}, 0));
            }
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                float y = getHeight() / 2f;
                canvas.drawLine(0, y, getWidth(), y, paint);
            }
        };
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6));
        lp.setMargins(0, dp(16), 0, dp(8));
        line.setLayoutParams(lp);
        return line;
    }

    /**
     * Settings section header (v1.4): dashed divider above a bold
     * white-on-black banner title like 【一、字體大小】, so sections are
     * easy to tell apart at a glance on e-ink.
     *
     * Section order convention: sync is ALWAYS the last section. Any
     * future section must be inserted before the sync section, never
     * after it (Kang's rule, v1.4).
     *
     * Marking convention (Kang, v1.5): only section titles use the
     * white-on-black banner. Option buttons are never inverted —
     * selected is ● (+ bold / thicker border), unselected is ○,
     * black on white (see styleOptionButton).
     */
    private void addSectionHeader(LinearLayout root, String title, boolean first) {
        if (!first) root.addView(dashedDivider());
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(17);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setTextColor(Color.WHITE);
        t.setBackgroundColor(Color.BLACK);
        t.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, first ? dp(4) : 0, 0, dp(8));
        root.addView(t, lp);
    }

    /** Small sub-heading inside a section (e.g. layout vs PDF in section 3). */
    private void addSubHeader(LinearLayout root, String title) {
        TextView t = label("▍" + title, 16);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(10), 0, dp(2));
        root.addView(t);
    }

    private LinearLayout buildSettingsPanel(boolean fromLibrary) {
        // Sticky header (close / sync / library / exit) above a scrollable
        // compact body, so common actions never need scrolling to reach.
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.WHITE);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(Color.WHITE);
        header.setPadding(dp(12), dp(8), dp(12), dp(6));
        TextView headerTitle = label("設定", 18);
        headerTitle.setPadding(0, 0, 0, dp(4));
        header.addView(headerTitle);
        Button closePanel = headerButton("關閉設定");
        closePanel.setOnClickListener(v -> {
            if (fromLibrary) showLibrary();
            else setSettingsVisible(false);
        });
        Button headerSync = headerButton("同步");
        headerSync.setOnClickListener(v -> runSyncUser());
        registerManualSyncButton(headerSync);
        Button backLibrary = headerButton("回書庫");
        backLibrary.setOnClickListener(v -> {
            if (fromLibrary) showLibrary();
            else closeBookToLibrary();
        });
        Button headerExit = headerButton("關閉軟體");
        headerExit.setOnClickListener(v -> exitApp());
        float widthDp = getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density;
        if (widthDp >= 600) {
            header.addView(row(closePanel, headerSync, backLibrary, headerExit));
        } else {
            header.addView(row(closePanel, headerSync));
            header.addView(row(backLibrary, headerExit));
        }
        // Obvious TOC/bookmark/highlight entry in the settings header
        // (in addition to the floating quick panel), so it is findable
        // from the center-tap settings. Only while reading a book.
        if (!fromLibrary) {
            Button headerToc = headerButton("目錄");
            Button headerBookmarks = headerButton("書籤");
            Button headerHighlights = headerButton("畫線");
            headerToc.setOnClickListener(v -> {
                setSettingsVisible(false);
                showTocDialog();
            });
            headerBookmarks.setOnClickListener(v -> {
                setSettingsVisible(false);
                showBookmarksDialog();
            });
            headerHighlights.setOnClickListener(v -> {
                setSettingsVisible(false);
                showHighlightsDialog();
            });
            header.addView(row(headerToc, headerBookmarks, headerHighlights));
            Button headerSearch = headerButton("書內搜尋");
            Button headerTts = headerButton("朗讀／停止");
            Button headerExport = headerButton("匯出筆記");
            headerSearch.setOnClickListener(v -> {
                setSettingsVisible(false);
                showBookSearchDialog();
            });
            headerTts.setOnClickListener(v -> {
                setSettingsVisible(false);
                toggleTts();
            });
            headerExport.setOnClickListener(v -> {
                setSettingsVisible(false);
                showExportNotesDialog();
            });
            header.addView(row(headerSearch, headerTts,
                    headerExport));
            // Mark the open book 收藏 / 已讀完 (v2.2) without
            // going back to the shelf.
            if (currentBook != null) {
                Button headerFav = headerButton("");
                Button headerFin = headerButton("");
                Runnable refreshHeaderMarks = () -> {
                    styleOptionButton(headerFav,
                            currentBook.favorite, "★收藏");
                    styleOptionButton(headerFin,
                            currentBook.finished, "已讀完");
                };
                refreshHeaderMarks.run();
                headerFav.setOnClickListener(v -> {
                    List<BookStore.Book> one =
                            new ArrayList<>();
                    one.add(currentBook);
                    setBookMarks(one, null,
                            !currentBook.favorite);
                    refreshHeaderMarks.run();
                });
                headerFin.setOnClickListener(v -> {
                    List<BookStore.Book> one =
                            new ArrayList<>();
                    one.add(currentBook);
                    setBookMarks(one,
                            !currentBook.finished, null);
                    refreshHeaderMarks.run();
                });
                header.addView(row(headerFav, headerFin));
            }
        }
        // Manual-sync progress in the sticky header too: pressing the
        // header 同步 button shows feedback without scrolling to the
        // sync section at the bottom.
        addSyncFeedbackStrip(header);
        panel.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        View divider = new View(this);
        divider.setBackgroundColor(Color.BLACK);
        panel.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(2)));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(6), dp(12), dp(16));
        scroll.addView(root);
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Section 1: font choice + size + spacing
        addSectionHeader(root, "【一、字體與間距】", true);
        addSubHeader(root, "字體選擇");
        root.addView(label("套用到文字格式與 PDF 重排（PDF 原版／漫畫是圖片，不適用）；"
                + "缺字自動以系統字體補上。匯入的字體只存這台裝置，"
                + "不同步雲端，其他裝置要各自匯入。", 14));
        final List<Button> fontChoiceBtns = new ArrayList<>();
        final List<String> fontChoiceIds = new ArrayList<>();
        final List<String> fontChoiceLabels = new ArrayList<>();
        Runnable refreshFontChoices = () -> {
            for (int i = 0; i < fontChoiceBtns.size(); i++)
                styleOptionButton(fontChoiceBtns.get(i),
                        fontChoiceId.equals(fontChoiceIds.get(i)),
                        fontChoiceLabels.get(i));
        };
        // Built-ins as compact 2x2 small buttons (Kang): four
        // full-width rows took too much settings height.
        Button[] builtinBtns = new Button[FontChoice.BUILTINS.length];
        for (int i = 0; i < FontChoice.BUILTINS.length; i++) {
            String[] b = FontChoice.BUILTINS[i];
            final String id = FontChoice.PREFIX_BUILTIN + b[0];
            Button btn = bigButton("");
            btn.setTextSize(14);
            btn.setMinHeight(dp(40));
            btn.setPadding(dp(4), dp(2), dp(4), dp(2));
            btn.setSingleLine(true);
            btn.setOnClickListener(v -> {
                applyFontChoice(id);
                refreshFontChoices.run();
            });
            fontChoiceBtns.add(btn);
            fontChoiceIds.add(id);
            fontChoiceLabels.add(b[1]);
            builtinBtns[i] = btn;
        }
        root.addView(row(builtinBtns[0], builtinBtns[1]));
        root.addView(row(builtinBtns[2], builtinBtns[3]));
        // Imported fonts keep a full row each, but compact.
        for (File f : importedFontFiles()) {
            final String id = FontChoice.PREFIX_FILE + f.getName();
            Button btn = bigButton("");
            btn.setTextSize(14);
            btn.setMinHeight(dp(40));
            btn.setPadding(dp(6), dp(2), dp(6), dp(2));
            btn.setSingleLine(true);
            btn.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            btn.setOnClickListener(v -> {
                applyFontChoice(id);
                refreshFontChoices.run();
            });
            fontChoiceBtns.add(btn);
            fontChoiceIds.add(id);
            fontChoiceLabels.add(f.getName());
            Button del = bigButton("刪除");
            del.setTextSize(14);
            del.setMinHeight(dp(40));
            del.setPadding(dp(4), dp(2), dp(4), dp(2));
            del.setOnClickListener(v -> confirmDeleteImportedFont(f));
            LinearLayout fRow = new LinearLayout(this);
            fRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            btnLp.setMargins(dp(2), dp(2), dp(2), dp(2));
            fRow.addView(btn, btnLp);
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                    dp(72), LinearLayout.LayoutParams.WRAP_CONTENT);
            delLp.setMargins(dp(2), dp(2), dp(2), dp(2));
            fRow.addView(del, delLp);
            root.addView(fRow);
        }
        refreshFontChoices.run();
        Button importFont = bigButton("匯入字體（TTF／OTF／TTC）");
        importFont.setOnClickListener(v -> pickFontFile());
        root.addView(importFont);
        root.addView(label("TTC 字體檔只用其中第一種字體。", 14));
        addSubHeader(root, "字體大小");
        final TextView fontLabel = label("", 15);
        Runnable refreshFontLabel = () ->
                fontLabel.setText("字體大小：" + (int) fontSp + " sp（文字格式與 PDF 重排適用）"
                        + (isComic() ? "\n目前是漫畫，字體大小不適用。" : ""));
        refreshFontLabel.run();
        settingsFontLabelRefresh = refreshFontLabel;
        root.addView(fontLabel);
        SeekBar fontBar = new SeekBar(this);
        settingsFontBar = fontBar;
        fontBar.setMax(26); // 14..40
        fontBar.setProgress((int) fontSp - 14);
        fontBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                fontSp = 14 + p;
                refreshFontLabel.run();
                saveSettings();
                if (textView != null && !isPdfOriginal()) textView.setFontSizePx(spToPx(fontSp));
            }
        });
        Button fontMinus = bigButton("字體 −");
        Button fontPlus = bigButton("字體 ＋");
        fontMinus.setOnClickListener(v -> fontBar.setProgress(Math.max(0, fontBar.getProgress() - 1)));
        fontPlus.setOnClickListener(v -> fontBar.setProgress(Math.min(26, fontBar.getProgress() + 1)));
        root.addView(fontBar);
        root.addView(row(fontMinus, fontPlus));
        if (isComic() || isPdfOriginal()) {
            fontBar.setEnabled(false);
            fontMinus.setEnabled(false);
            fontPlus.setEnabled(false);
            fontMinus.setTextColor(Color.GRAY);
            fontPlus.setTextColor(Color.GRAY);
            fontLabel.setTextColor(Color.GRAY);
        }

        // Live font-size preview: sample from the current page (or a fixed
        // sentence), updated while dragging, vertical-aware.
        final TextView fontPreview = new TextView(this);
        fontPreview.setTextColor(Color.BLACK);
        fontPreview.setPadding(dp(10), dp(6), dp(10), dp(6));
        fontPreview.setEllipsize(android.text.TextUtils.TruncateAt.END);
        fontPreview.setLineSpacing(0, 1.1f);
        android.graphics.drawable.GradientDrawable previewBg =
                new android.graphics.drawable.GradientDrawable();
        previewBg.setColor(Color.WHITE);
        previewBg.setStroke(dp(1), Color.BLACK);
        fontPreview.setBackground(previewBg);
        final Runnable refreshPreview = () -> {
            fontPreview.setTypeface(currentTypeface());
            fontPreview.setTextSize(fontSp);
            fontPreview.setLetterSpacing(letterSpacingEm);
            fontPreview.setLineSpacing(0,
                    lineSpacing / ReaderLayout.LINE_SPACING_DEFAULT * 1.1f);
            // Two lines when horizontal; vertical preview text is two
            // columns of three characters (three rendered rows).
            fontPreview.setMaxLines(vertical ? 3 : 2);
            fontPreview.setText(fontPreviewText());
        };
        refreshPreview.run();
        fontPreviewRefresh = refreshPreview;
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        previewLp.setMargins(dp(2), dp(4), dp(2), dp(4));
        root.addView(fontPreview, previewLp);
        // Hook preview refresh into the slider by wrapping its listener:
        fontBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                refreshFontLabel.run();
                refreshPreview.run();
                applyFontSp(14 + prog);
                refreshFontLabel.run();
            }
        });

        // v1.9 letter spacing / line spacing / margins. Letter and
        // line spacing apply to text formats (incl. PDF reflow);
        // margins apply everywhere (comic and PDF original pages are
        // inset too). All persist and keep the reading position.
        boolean paged = isPagedImage();
        final TextView letterLabel = label("", 15);
        Runnable refreshLetter = () -> letterLabel.setText(
                "字距（字與字間距）：" + String.format(Locale.TAIWAN,
                        "%.2f", letterSpacingEm) + " 字寬"
                        + (letterSpacingEm == 0 ? "（預設）" : "")
                        + (paged ? "\n目前是圖片模式，字距不適用。" : ""));
        refreshLetter.run();
        root.addView(letterLabel);
        SeekBar letterBar = new SeekBar(this);
        letterBar.setMax(25); // 0..0.50 em in 0.02 steps
        letterBar.setProgress(Math.round(letterSpacingEm / 0.02f));
        letterBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                letterSpacingEm = ReaderLayout.clampLetterSpacingEm(
                        prog * 0.02f);
                refreshLetter.run();
                refreshPreview.run();
                saveSettings();
                applyTextLayout();
            }
        });
        root.addView(letterBar);

        final TextView lineLabel = label("", 15);
        Runnable refreshLine = () -> lineLabel.setText(
                "行距（行與行間距；直排為欄距）："
                        + String.format(Locale.TAIWAN, "%.2f", lineSpacing)
                        + " 倍"
                        + (paged ? "\n目前是圖片模式，行距不適用。" : ""));
        refreshLine.run();
        root.addView(lineLabel);
        SeekBar lineBar = new SeekBar(this);
        lineBar.setMax(150); // 1.00..2.50 in 0.01 steps
        lineBar.setProgress(Math.round((lineSpacing - 1.0f) * 100));
        lineBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                lineSpacing = ReaderLayout.clampLineSpacing(
                        1.0f + prog / 100f);
                refreshLine.run();
                refreshPreview.run();
                saveSettings();
                applyTextLayout();
            }
        });
        root.addView(lineBar);
        if (paged) {
            letterBar.setEnabled(false);
            lineBar.setEnabled(false);
            letterLabel.setTextColor(Color.GRAY);
            lineLabel.setTextColor(Color.GRAY);
        }

        root.addView(label("邊界距離（上／左右設 0 時距邊仍留一點距離，"
                + "避免貼邊與懸浮按鈕重疊；下設 0 貼齊進度條上方。"
                + "點兩下邊界名稱可直接輸入數值）", 15));
        // Margins two per row to save space (Kang): top/bottom on one
        // row, left/right on the next, each column half width.
        String[] marginNames = {"上邊界", "下邊界", "左邊界", "右邊界"};
        final SeekBar[] marginBars = new SeekBar[4];
        settingsMarginBars = marginBars;
        int[] marginVals = {marginTopDp, marginBottomDp,
                marginLeftDp, marginRightDp};
        for (int pair = 0; pair < 2; pair++) {
            LinearLayout mRow = new LinearLayout(this);
            mRow.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 2; col++) {
                final int which = pair * 2 + col;
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                final TextView mLabel = label("", 13);
                mLabel.setPadding(0, dp(4), 0, 0);
                Runnable refreshMargin = () -> {
                    int v = which == 0 ? marginTopDp
                            : which == 1 ? marginBottomDp
                            : which == 2 ? marginLeftDp : marginRightDp;
                    mLabel.setText(marginNames[which] + " " + v
                            + "dp（實際"
                            + ReaderLayout.effectiveMarginDp(v,
                                    which == 1
                                            ? ReaderLayout.MARGIN_BOTTOM_BASE_DP
                                            : which == 0
                                                    ? ReaderLayout.MARGIN_TOP_BASE_DP
                                                    : ReaderLayout.MARGIN_SIDE_BASE_DP)
                            + "dp）");
                };
                refreshMargin.run();
                // v2.2: double-tap the margin name to type the
                // value directly (slider steps are hard to hit
                // precisely on small screens); slider and label
                // update together. Single tap does nothing.
                mLabel.setPadding(0, dp(8), 0, dp(8));
                final long[] lastMarginTapAt = {0};
                mLabel.setOnTouchListener((v, ev) -> {
                    if (ev.getAction() == MotionEvent.ACTION_UP) {
                        long now = System.currentTimeMillis();
                        if (now - lastMarginTapAt[0] < 400) {
                            lastMarginTapAt[0] = 0;
                            showMarginInputDialog(which,
                                    marginNames[which],
                                    refreshMargin);
                        } else {
                            lastMarginTapAt[0] = now;
                        }
                    }
                    return true;
                });
                cell.addView(mLabel);
                SeekBar mBar = new SeekBar(this);
                marginBars[which] = mBar;
                mBar.setPadding(dp(2), dp(4), dp(2), dp(4));
                mBar.setMax(ReaderLayout.MARGIN_MAX_DP / 2); // 0..128dp, 2dp steps
                mBar.setProgress(marginVals[which] / 2);
                mBar.setOnSeekBarChangeListener(new SimpleSeek() {
                    @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                        // Programmatic setProgress (typed value,
                        // v2.2) must not round an odd typed dp
                        // back to the slider's 2dp step.
                        if (!fromUser) return;
                        int v = ReaderLayout.clampMarginDp(prog * 2);
                        if (which == 0) marginTopDp = v;
                        else if (which == 1) marginBottomDp = v;
                        else if (which == 2) marginLeftDp = v;
                        else marginRightDp = v;
                        refreshMargin.run();
                        saveSettings();
                        applyTextLayout();
                        applyMarginsToPagedImage();
                    }
                });
                cell.addView(mBar);
                LinearLayout.LayoutParams cellLp =
                        new LinearLayout.LayoutParams(0,
                                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                cellLp.setMargins(col == 0 ? 0 : dp(6), 0,
                        col == 0 ? dp(6) : 0, 0);
                mRow.addView(cell, cellLp);
            }
            root.addView(mRow);
        }

        // Section 2: front light, dual channel (Kang final design):
        // warm row above cold row, sun=warm / moon=cold, aligned
        // fixed-width labels, small ON/OFF toggles on the same row
        // as each slider; sync-adjust row directly under the title.
        addSectionHeader(root, "【二、前光（暖光／冷光）與護眼】", false);
        addSubHeader(root, "前光（墨水屏用）");
        root.addView(label("墨水屏看書調整這裡："
                + "冷光、暖光的亮度與冷暖。", 14));
        final MiniToggle syncToggle = new MiniToggle(lightSyncAdjust);
        LinearLayout syncRow = new LinearLayout(this);
        syncRow.setOrientation(LinearLayout.HORIZONTAL);
        syncRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView syncLabel = label("同步調整（冷暖一起增減，保持冷暖光亮度差）", 14);
        syncRow.addView(syncLabel, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        syncRow.addView(syncToggle, new LinearLayout.LayoutParams(
                dp(76), LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(syncRow);
        syncToggle.setOnClickListener(v -> {
            lightSyncAdjust = !lightSyncAdjust;
            syncToggle.setOnState(lightSyncAdjust);
            saveSettings();
        });

        // Fixed-width aligned label group: icon | name | value,
        // so both sliders start at exactly the same x.
        java.util.function.Supplier<TextView[]> makeLightLabel = () -> {
            TextView[] parts = new TextView[3];
            for (int i = 0; i < 3; i++) {
                parts[i] = new TextView(this);
                parts[i].setTextSize(15);
                parts[i].setTextColor(Color.BLACK);
            }
            parts[0].setGravity(Gravity.CENTER);
            parts[2].setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            return parts;
        };
        final TextView[] warmParts = makeLightLabel.get();
        final TextView[] coldParts = makeLightLabel.get();
        warmParts[0].setText("☀");
        warmParts[1].setText("暖光");
        coldParts[0].setText("☾");
        coldParts[1].setText("冷光");
        // Display current sysfs actual values (read-only, no write-back,
        // not saved); fall back to stored values when unreadable.
        // Channel reading 0 = off, keep stored level for turning back on.
        if (!frontLightTouched) {
            int[] cur = frontLight.readCurrentLevels();
            if (cur[0] >= 0) { coldOn = cur[0] > 0; if (cur[0] > 0) coldLevel = cur[0]; }
            if (cur[1] >= 0) { warmOn = cur[1] > 0; if (cur[1] > 0) warmLevel = cur[1]; }
        }
        final MiniToggle warmToggle = new MiniToggle(warmOn);
        final MiniToggle coldToggle = new MiniToggle(coldOn);
        final SeekBar warmBar = new SeekBar(this);
        final SeekBar coldBar = new SeekBar(this);
        warmBar.setMax(100);
        coldBar.setMax(100);
        warmBar.setProgress(warmLevel);
        coldBar.setProgress(coldLevel);
        Runnable refreshLightLabels = () -> {
            warmParts[2].setText(String.valueOf(warmLevel));
            coldParts[2].setText(String.valueOf(coldLevel));
            warmToggle.setOnState(warmOn);
            coldToggle.setOnState(coldOn);
        };
        refreshLightLabels.run();
        final boolean[] lightBarGuard = {false};
        warmBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                if (lightBarGuard[0] || !fromUser) return;
                if (lightSyncAdjust) {
                    int[] r = FrontLightController.linkedAdjust(
                            coldLevel, warmLevel, 1, prog);
                    coldLevel = r[0];
                    warmLevel = r[1];
                    lightBarGuard[0] = true;
                    coldBar.setProgress(coldLevel);
                    warmBar.setProgress(warmLevel);
                    lightBarGuard[0] = false;
                } else {
                    warmLevel = prog;
                }
                refreshLightLabels.run();
                saveSettings();
                applyLight(true);
            }
        });
        coldBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                if (lightBarGuard[0] || !fromUser) return;
                if (lightSyncAdjust) {
                    int[] r = FrontLightController.linkedAdjust(
                            coldLevel, warmLevel, 0, prog);
                    coldLevel = r[0];
                    warmLevel = r[1];
                    lightBarGuard[0] = true;
                    coldBar.setProgress(coldLevel);
                    warmBar.setProgress(warmLevel);
                    lightBarGuard[0] = false;
                } else {
                    coldLevel = prog;
                }
                refreshLightLabels.run();
                saveSettings();
                applyLight(true);
            }
        });
        warmToggle.setOnClickListener(v -> {
            warmOn = !warmOn;
            refreshLightLabels.run();
            saveSettings();
            applyLight(true);
        });
        coldToggle.setOnClickListener(v -> {
            coldOn = !coldOn;
            refreshLightLabels.run();
            saveSettings();
            applyLight(true);
        });
        java.util.function.BiFunction<TextView[], SeekBar, LinearLayout> lightRow =
                (parts, bar) -> {
                    LinearLayout r = new LinearLayout(this);
                    r.setOrientation(LinearLayout.HORIZONTAL);
                    r.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout labelGroup = new LinearLayout(this);
                    labelGroup.setOrientation(LinearLayout.HORIZONTAL);
                    labelGroup.setGravity(Gravity.CENTER_VERTICAL);
                    labelGroup.addView(parts[0], new LinearLayout.LayoutParams(
                            dp(24), LinearLayout.LayoutParams.WRAP_CONTENT));
                    labelGroup.addView(parts[1], new LinearLayout.LayoutParams(
                            dp(38), LinearLayout.LayoutParams.WRAP_CONTENT));
                    labelGroup.addView(parts[2], new LinearLayout.LayoutParams(
                            dp(34), LinearLayout.LayoutParams.WRAP_CONTENT));
                    r.addView(labelGroup, new LinearLayout.LayoutParams(
                            dp(96), LinearLayout.LayoutParams.WRAP_CONTENT));
                    r.addView(bar, new LinearLayout.LayoutParams(0,
                            LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    return r;
                };
        LinearLayout warmRow = lightRow.apply(warmParts, warmBar);
        warmRow.addView(warmToggle, new LinearLayout.LayoutParams(
                dp(76), LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(warmRow);
        LinearLayout coldRow = lightRow.apply(coldParts, coldBar);
        coldRow.addView(coldToggle, new LinearLayout.LayoutParams(
                dp(76), LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(coldRow);
        frontLightStatusView = label(frontLightTouched
                ? "前光控制方式：" + frontLight.getStatus()
                : "前光：未調整前光，維持系統設定（拖動冷／暖滑桿或切換開關才套用）", 14);
        root.addView(frontLightStatusView);
        // WRITE_SETTINGS grant offered on every device (Pubook fix): system
        // brightness and Settings-key pathways need it.
        Button grant = bigButton(frontLight.canWriteSettings()
                ? "已授權修改系統設定（前光用）"
                : "授權修改系統設定（前光用，請先授權再拉滑桿）");
        grant.setOnClickListener(v -> {
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) { toast("無法開啟系統設定頁：" + e.getMessage()); }
        });
        root.addView(grant);
        // Front-light calibration (Pubook 2 Pro: App max dimmer than
        // built-in max). User sets built-in control to maximum first,
        // then records current raw values as full scale. Capturing must
        // NOT re-apply slider values, or the recorded maximum would be
        // overwritten immediately.
        root.addView(label("前光校準：先用閱讀器內建控制把冷光、暖光都調到最亮"
                + "（兩者都開啟），再按下面按鈕記錄下來；"
                + "之後冷／暖滑桿拉到 100，就是各自的內建最亮。", 14));
        final TextView calibLabel = label(frontLight.calibrationSummary(), 14);
        root.addView(calibLabel);
        Button calibBtn = bigButton("校準：先用內建調到最亮，再按此記錄為上限");
        calibBtn.setOnClickListener(v -> {
            String summary = frontLight.captureCalibration();
            calibLabel.setText(frontLight.calibrationSummary());
            toast(summary);
            if (frontLightDiagView != null && frontLightDiagExpanded)
                frontLightDiagView.setText(frontLight.diagnostics());
        });
        root.addView(calibBtn);
        Button calibClear = bigButton("清除前光校準");
        calibClear.setOnClickListener(v -> {
            frontLight.clearCalibration();
            calibLabel.setText(frontLight.calibrationSummary());
            toast("已清除前光校準");
        });
        root.addView(calibClear);
        // Expandable front-light diagnostics (default collapsed, like sync):
        // device model, per-pathway write results, scanned Settings keys,
        // sysfs nodes, vendor intent/service probes. For screenshot reports.
        frontLightDiagExpanded = false;
        Button diagBtn = bigButton("前光診斷 ▸");
        frontLightDiagView = label("", 13);
        frontLightDiagView.setVisibility(View.GONE);
        diagBtn.setOnClickListener(v -> {
            frontLightDiagExpanded = !frontLightDiagExpanded;
            diagBtn.setText(frontLightDiagExpanded ? "收合前光診斷 ▾" : "前光診斷 ▸");
            frontLightDiagView.setVisibility(
                    frontLightDiagExpanded ? View.VISIBLE : View.GONE);
            if (frontLightDiagExpanded)
                frontLightDiagView.setText(frontLight.diagnostics());
        });
        root.addView(diagBtn);
        root.addView(frontLightDiagView);

        // Eye care (v2.4 vc77, Kang): warm paper page +
        // optional night dark page for tablet/phone text
        // reading. E-ink needs none of it and never gets it
        // applied (make/model gate in applyEyeCare).
        addSubHeader(root, "護眼模式（平板／手機適用）");
        final boolean eyeEink = isEinkDevice();
        root.addView(label("平板／手機看書調整這裡："
                + "螢幕本身會發光，護眼讓文字頁變暖色、"
                + "減少藍光與刺眼。墨水屏本身不發光，"
                + "請用上面的前光調整，護眼開啟也不會套用。"
                + "漫畫與 PDF 原版是圖片，不套用以免變色，"
                + "書櫃與設定頁也不套用。"
                + (eyeEink
                        ? "\n這台是墨水屏，請用上面的前光調整。"
                        : ""), 14));
        final Button eyeOnBtn = bigButton("");
        final Button eyeOffBtn = bigButton("");
        final TextView eyeStrengthLabel = label("", 15);
        final SeekBar eyeStrengthBar = new SeekBar(this);
        final TextView eyePreview = new TextView(this);
        final Button[] eyeNightBtns = {
                bigButton(""), bigButton(""), bigButton("")};
        final String[] eyeNightLabels = {
                "夜間不用", "夜間現在用", "夜間依時間"};
        final TextView eyeStartLabel = label("", 15);
        final TextView eyeEndLabel = label("", 15);
        final SeekBar eyeStartBar = new SeekBar(this);
        final SeekBar eyeEndBar = new SeekBar(this);
        eyePreview.setText("夜色漸深，他推開書房的門，"
                + "桌上的燈還亮著。窗外雨聲細細，"
                + "像有人在遠處輕輕敲著玻璃。");
        eyePreview.setTextSize(16);
        eyePreview.setLineSpacing(0, 1.5f);
        eyePreview.setPadding(dp(12), dp(10), dp(12), dp(10));
        final Runnable refreshEye = () -> {
            styleOptionButton(eyeOnBtn, eyeCareEnabled, "開啟");
            styleOptionButton(eyeOffBtn, !eyeCareEnabled, "關閉");
            eyeStrengthLabel.setText("暖色強度："
                    + eyeStrength + "（左輕右強）");
            for (int i = 0; i < eyeNightBtns.length; i++)
                styleOptionButton(eyeNightBtns[i],
                        eyeNightMode == i, eyeNightLabels[i]);
            eyeStartLabel.setText("夜間開始："
                    + eyeNightStart + ":00");
            eyeEndLabel.setText("夜間結束："
                    + eyeNightEnd + ":00"
                    + (eyeNightMode == EyeCare.NIGHT_AUTO
                            && eyeNightStart == eyeNightEnd
                            ? "（開始與結束相同，夜間不自動開啟）"
                            : ""));
            boolean night = eyeCareEnabled && !eyeEink
                    && eyeNightNow();
            int bg = EyeCare.bgArgb(eyeCareEnabled && !eyeEink,
                    eyeStrength, night);
            int fg = EyeCare.textArgb(
                    eyeCareEnabled && !eyeEink,
                    eyeStrength, night);
            eyePreview.setBackground(PaperTexture.background(
                    getResources(), bg,
                    eyeCareEnabled && !eyeEink && !night));
            eyePreview.setTextColor(fg);
            boolean controls = eyeCareEnabled && !eyeEink;
            eyeStrengthBar.setEnabled(controls);
            eyeStrengthLabel.setTextColor(
                    controls ? Color.BLACK : Color.GRAY);
            for (Button b : eyeNightBtns)
                b.setEnabled(controls);
            boolean auto = controls
                    && eyeNightMode == EyeCare.NIGHT_AUTO;
            eyeStartBar.setEnabled(auto);
            eyeEndBar.setEnabled(auto);
            eyeStartLabel.setTextColor(
                    auto ? Color.BLACK : Color.GRAY);
            eyeEndLabel.setTextColor(
                    auto ? Color.BLACK : Color.GRAY);
        };
        Runnable eyeChanged = () -> {
            saveSettings();
            refreshEye.run();
            applyEyeCare();
            scheduleEyeCareCheck();
        };
        eyeOnBtn.setOnClickListener(v -> {
            eyeCareEnabled = true;
            eyeChanged.run();
        });
        eyeOffBtn.setOnClickListener(v -> {
            eyeCareEnabled = false;
            eyeChanged.run();
        });
        root.addView(row(eyeOnBtn, eyeOffBtn));
        root.addView(eyeStrengthLabel);
        eyeStrengthBar.setMax(100);
        eyeStrengthBar.setProgress(eyeStrength);
        eyeStrengthBar.setOnSeekBarChangeListener(
                new SimpleSeek() {
            @Override public void onProgressChanged(
                    SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                eyeStrength = EyeCare.clampStrength(prog);
                eyeChanged.run();
            }
        });
        root.addView(eyeStrengthBar);
        LinearLayout.LayoutParams eyePreviewLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        eyePreviewLp.setMargins(dp(2), dp(4), dp(2), dp(4));
        root.addView(eyePreview, eyePreviewLp);
        root.addView(label("夜間深色（關燈看書較不刺眼；"
                + "依時間預設 22:00 到隔天 07:00）", 15));
        for (int i = 0; i < eyeNightBtns.length; i++) {
            final int mode = i;
            eyeNightBtns[i].setOnClickListener(v -> {
                eyeNightMode = mode;
                eyeChanged.run();
            });
        }
        root.addView(row(eyeNightBtns[0], eyeNightBtns[1],
                eyeNightBtns[2]));
        root.addView(eyeStartLabel);
        eyeStartBar.setMax(23);
        eyeStartBar.setProgress(eyeNightStart);
        eyeStartBar.setOnSeekBarChangeListener(
                new SimpleSeek() {
            @Override public void onProgressChanged(
                    SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                eyeNightStart = EyeCare.clampHour(prog);
                eyeChanged.run();
            }
        });
        root.addView(eyeStartBar);
        root.addView(eyeEndLabel);
        eyeEndBar.setMax(23);
        eyeEndBar.setProgress(eyeNightEnd);
        eyeEndBar.setOnSeekBarChangeListener(
                new SimpleSeek() {
            @Override public void onProgressChanged(
                    SeekBar sb, int prog, boolean fromUser) {
                if (!fromUser) return;
                eyeNightEnd = EyeCare.clampHour(prog);
                eyeChanged.run();
            }
        });
        root.addView(eyeEndBar);
        refreshEye.run();

        // Section 3: layout direction + tap zones + PDF (merged in v1.4)
        addSectionHeader(root, "【三、排版方向、點擊區域與 PDF 功能】", false);
        addSubHeader(root, "排版方向與點擊區域");
        // Layout direction options (● = selected, v1.5)
        root.addView(label("排版", 15));
        final Button horizBtn = bigButton("");
        final Button vertBtn = bigButton("");
        Runnable refreshVertical = () -> {
            styleOptionButton(horizBtn, !vertical, "橫排");
            styleOptionButton(vertBtn, vertical, "直排");
        };
        refreshVertical.run();
        settingsVerticalRefresh = refreshVertical;
        View.OnClickListener verticalClick = v -> {
            applyVertical(v == vertBtn);
            refreshVertical.run();
        };
        horizBtn.setOnClickListener(verticalClick);
        vertBtn.setOnClickListener(verticalClick);
        root.addView(row(horizBtn, vertBtn));
        if (isComic()) {
            horizBtn.setEnabled(false);
            vertBtn.setEnabled(false);
            horizBtn.setTextColor(Color.GRAY);
            vertBtn.setTextColor(Color.GRAY);
            root.addView(label("目前是漫畫，直排/橫排不適用（點擊區域與螢幕方向仍可調整）。", 14));
        }
        // v1.9 simplified -> traditional (also in the floating quick
        // panel; both share applyS2tEnabled so they stay in sync).
        root.addView(label("簡體轉繁體（文字格式與 PDF 重排適用）", 15));
        final Button s2tOffBtn = bigButton("");
        final Button s2tOnBtn = bigButton("");
        Runnable refreshS2t = () -> {
            styleOptionButton(s2tOffBtn, !s2tEnabled, "關閉");
            styleOptionButton(s2tOnBtn, s2tEnabled, "開啟");
        };
        refreshS2t.run();
        settingsS2tRefresh = refreshS2t;
        s2tOffBtn.setOnClickListener(v -> applyS2tEnabled(false));
        s2tOnBtn.setOnClickListener(v -> applyS2tEnabled(true));
        root.addView(row(s2tOffBtn, s2tOnBtn));
        if (isPagedImage()) {
            s2tOffBtn.setEnabled(false);
            s2tOnBtn.setEnabled(false);
            s2tOffBtn.setTextColor(Color.GRAY);
            s2tOnBtn.setTextColor(Color.GRAY);
            root.addView(label("目前是" + (isComic() ? "漫畫" : "PDF 原版")
                    + "（圖片），簡轉繁無法套用"
                    + (isComic() ? "。" : "，請切換重排模式。"), 14));
        } else {
            root.addView(label("開啟後簡體字即時轉繁體顯示，"
                    + "不改動原始檔案與閱讀進度。", 14));
        }
        root.addView(label("螢幕方向", 15));
        final String[] orientNames = {"自動", "直向", "橫向"};
        final Button[] orientBtns = new Button[orientNames.length];
        Runnable refreshOrient = () -> {
            for (int i = 0; i < orientBtns.length; i++)
                styleOptionButton(orientBtns[i], orientationMode == i, orientNames[i]);
        };
        for (int i = 0; i < orientNames.length; i++) {
            final int mode = i;
            orientBtns[i] = bigButton("");
            orientBtns[i].setOnClickListener(v -> {
                if (orientationMode == mode) return;
                orientationMode = mode;
                saveSettings();
                refreshOrient.run();
                applyOrientation();
            });
        }
        refreshOrient.run();
        root.addView(row(orientBtns[0], orientBtns[1], orientBtns[2]));

        // Tap-to-turn-page zones (persisted; applies to EPUB, PDF reflow
        // and PDF original). Centre tap always opens/closes settings.
        root.addView(label("點擊翻頁區域（點中央開設定；選定側的對側為上一頁）", 15));
        final String[] tapModeNames = {
                "自動（依排版：橫排右下一頁／直排左下一頁）",
                "左右區：右＝下一頁",
                "左右區：左＝下一頁",
                "上下區：下＝下一頁",
                "上下區：上＝下一頁"};
        final Button[] tapBtns = new Button[tapModeNames.length];
        final Runnable refreshTapBtns = () -> {
            for (int i = 0; i < tapBtns.length; i++) {
                boolean selected = tapMode == i;
                styleOptionButton(tapBtns[i], selected, tapModeNames[i]);
            }
        };
        for (int i = 0; i < tapModeNames.length; i++) {
            final int mode = i;
            Button b = bigButton("");
            b.setTextSize(14);
            b.setMinHeight(dp(44));
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> {
                tapMode = mode;
                saveSettings();
                refreshTapBtns.run();
            });
            tapBtns[i] = b;
        }
        // Auto full-width, then left/right pair and top/bottom pair.
        LinearLayout.LayoutParams autoLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        autoLp.setMargins(dp(2), dp(2), dp(2), dp(2));
        root.addView(tapBtns[0], autoLp);
        root.addView(row(tapBtns[1], tapBtns[2]));
        root.addView(row(tapBtns[3], tapBtns[4]));
        refreshTapBtns.run();

        // Still section 3: PDF mode / direction / zoom as a sub-block.
        addSubHeader(root, "PDF 功能（重排／放大縮小）");
        if (currentBook != null && currentBook.format.equals("pdf")) {
            root.addView(label("PDF 模式（● 為目前模式；重排會保留插圖並依圖文位置插入）", 15));
            final Button originalBtn = bigButton("");
            final Button reflowBtn = bigButton("");
            Runnable refreshModeBtns = () -> {
                boolean reflow = currentBook.pdfReflow;
                styleOptionButton(originalBtn, !reflow, "原版");
                styleOptionButton(reflowBtn, reflow, "重排");
            };
            refreshModeBtns.run();
            View.OnClickListener modeClick = v -> {
                boolean toReflow = v == reflowBtn;
                if (toReflow == currentBook.pdfReflow) return;
                saveProgress();
                // v1.12: convert the position between pdfPage and
                // char offset so both modes land at the same
                // percentage instead of a stale field from the
                // other mode (72% original vs 38% reflow).
                double frac = currentBook.percent();
                currentBook.pdfReflow = toReflow;
                if (toReflow && currentBook.textLen > 0)
                    currentBook.offset = ProgressCore
                            .offsetForFraction(frac,
                                    currentBook.textLen);
                if (!toReflow && currentBook.pdfTotal > 0)
                    currentBook.pdfPage = ProgressCore
                            .pageForFraction(frac,
                                    currentBook.pdfTotal);
                // Mode change is not a progress change: do not stamp
                // updatedAt (v1.10), or this device's possibly older
                // progress would win the next sync merge.
                store.upsert(currentBook);
                openBook(currentBook);
            };
            originalBtn.setOnClickListener(modeClick);
            reflowBtn.setOnClickListener(modeClick);
            root.addView(row(originalBtn, reflowBtn));
            String detected = currentBook.pdfDetected == 1 ? "直式"
                    : currentBook.pdfDetected == 2 ? "橫式" : "尚未偵測";
            root.addView(label("PDF 原文方向（自動偵測：" + detected + "）", 15));
            final String[] dirNames = {"自動", "直式", "橫式"};
            final Button[] dirBtns = new Button[dirNames.length];
            Runnable refreshDir = () -> {
                for (int i = 0; i < dirBtns.length; i++)
                    styleOptionButton(dirBtns[i],
                            currentBook.pdfDirection == i, dirNames[i]);
            };
            for (int i = 0; i < dirNames.length; i++) {
                final int dir = i;
                dirBtns[i] = bigButton("");
                dirBtns[i].setOnClickListener(v -> {
                    if (currentBook.pdfDirection == dir) return;
                    currentBook.pdfDirection = dir;
                    // Not a progress change: no updatedAt stamp (v1.10).
                    store.upsert(currentBook);
                    clearPdfCaches(currentBook);
                    refreshDir.run();
                    if (currentBook.pdfReflow) {
                        toast("重新擷取 PDF 文字…");
                        openBook(currentBook);
                    } else {
                        toast("切換到重新排版模式時生效");
                    }
                });
            }
            refreshDir.run();
            root.addView(row(dirBtns[0], dirBtns[1], dirBtns[2]));
            root.addView(label("原文是直式排版（欄由右至左）卻重排錯亂時，"
                    + "把方向切到「直式」；橫式書籍切到「橫式」。", 14));
            Button zoomOut = bigButton("PDF 縮小");
            Button zoomFit = bigButton("PDF 適合寬度");
            Button zoomIn = bigButton("PDF 放大");
            zoomOut.setOnClickListener(v -> { pdfZoom = Math.max(1f, pdfZoom - 0.5f); clampPagePan(); renderPdfPage(); });
            zoomFit.setOnClickListener(v -> { pdfZoom = 1f; pagePanX = 0f; pagePanY = 0f; renderPdfPage(); });
            zoomIn.setOnClickListener(v -> { pdfZoom = Math.min(ZoomMath.MAX_ZOOM, pdfZoom + 0.5f); clampPagePan(); renderPdfPage(); });
            if (currentBook.pdfReflow) {
                // Zoom only applies to the original-page mode; grey it out.
                for (Button zb : new Button[]{zoomOut, zoomFit, zoomIn}) {
                    zb.setTextColor(Color.GRAY);
                    zb.setOnClickListener(v ->
                            toast("放大縮小只適用於 PDF 原版模式"));
                }
            }
            root.addView(row(zoomOut, zoomFit));
            root.addView(row(zoomIn));
            root.addView(label("PDF 原版可雙指縮放（1–5 倍）、放大後單指拖動、雙擊還原；漫畫頁同樣支援。換頁保留倍率並置中。要調整字體請切換重新排版模式。", 14));
        } else if (isComic()) {
            root.addView(label("目前書籍是漫畫（"
                    + BookFormats.label(currentBook.format)
                    + "），PDF 功能不適用。", 15));
        } else {
            root.addView(label("目前書籍不是 PDF，PDF 功能不適用。", 15));
        }
        // Still section 3: comic options. Always shown (not only
        // while reading a comic) so spread splitting can be set up
        // from the library settings page too; sync stays last.
        {
            addSubHeader(root, "漫畫功能");
            root.addView(label("漫畫顯示方式（● 為目前方式）", 15));
            final Button fitWidthBtn = bigButton("");
            final Button fitHeightBtn = bigButton("");
            Runnable refreshComicFit = () -> {
                styleOptionButton(fitWidthBtn, comicFit == 0, "適應寬度");
                styleOptionButton(fitHeightBtn, comicFit == 1, "適應高度");
            };
            refreshComicFit.run();
            View.OnClickListener fitClick = v -> {
                int to = v == fitHeightBtn ? 1 : 0;
                if (to == comicFit) return;
                comicFit = to;
                saveSettings();
                refreshComicFit.run();
                if (isComic()) renderComicPage();
            };
            fitWidthBtn.setOnClickListener(fitClick);
            fitHeightBtn.setOnClickListener(fitClick);
            root.addView(row(fitWidthBtn, fitHeightBtn));
            // Spread auto-split (v1.18): clearly two-page-wide
            // images become two logical half-pages.
            root.addView(label("跨頁自動拆分（兩頁一起掃描的圖片拆成單頁顯示）", 15));
            final Button splitOffBtn = bigButton("");
            final Button splitOnBtn = bigButton("");
            final Button rightFirstBtn = bigButton("");
            final Button leftFirstBtn = bigButton("");
            Runnable refreshSplit = () -> {
                styleOptionButton(splitOffBtn, !comicSplitSpread, "關閉");
                styleOptionButton(splitOnBtn, comicSplitSpread, "開啟");
                styleOptionButton(rightFirstBtn, comicSplitRightFirst,
                        "右半先（日漫）");
                styleOptionButton(leftFirstBtn, !comicSplitRightFirst,
                        "左半先");
                rightFirstBtn.setEnabled(comicSplitSpread);
                leftFirstBtn.setEnabled(comicSplitSpread);
                rightFirstBtn.setTextColor(
                        comicSplitSpread ? Color.BLACK : Color.GRAY);
                leftFirstBtn.setTextColor(
                        comicSplitSpread ? Color.BLACK : Color.GRAY);
            };
            refreshSplit.run();
            splitOffBtn.setOnClickListener(v -> {
                applyComicSplitSetting(false, comicSplitRightFirst);
                refreshSplit.run();
            });
            splitOnBtn.setOnClickListener(v -> {
                applyComicSplitSetting(true, comicSplitRightFirst);
                refreshSplit.run();
            });
            rightFirstBtn.setOnClickListener(v -> {
                applyComicSplitSetting(comicSplitSpread, true);
                refreshSplit.run();
            });
            leftFirstBtn.setOnClickListener(v -> {
                applyComicSplitSetting(comicSplitSpread, false);
                refreshSplit.run();
            });
            root.addView(row(splitOffBtn, splitOnBtn));
            root.addView(label("跨頁閱讀順序", 15));
            root.addView(row(rightFirstBtn, leftFirstBtn));
            String splitNote = "開啟後，兩頁一起掃描的橫向圖片會拆成左右"
                    + "兩半依序顯示，小螢幕上字圖更大；橫幅插圖不會拆。"
                    + "頁數與同步進度都以拆分後計算。";
            if (isComic() && comicSpreadMap != null)
                splitNote += "目前這本偵測到 "
                        + comicSpreadMap.spreadCount() + " 張跨頁圖（共 "
                        + comicSpreadMap.physicalCount() + " 張圖、拆分後 "
                        + comicSpreadMap.total() + " 頁）。";
            root.addView(label(splitNote, 14));
            root.addView(label("漫畫以頁碼記錄進度並跨裝置同步；"
                    + "點擊區域、音量鍵、進度條跳頁都可翻頁。雙指縮放、放大後單指拖動、雙擊還原。", 14));
        }

        // Still section 3: book series on the shelf (Kang).
        // Default on; turning it off restores the flat book
        // list. The comic shelf always groups either way.
        {
            addSubHeader(root, "書櫃");
            root.addView(label("同資料夾的書排成系列（書籍櫃與全部）", 15));
            final Button seriesOffBtn = bigButton("");
            final Button seriesOnBtn = bigButton("");
            Runnable refreshBookSeries = () -> {
                styleOptionButton(seriesOffBtn,
                        !bookSeriesEnabled, "關閉");
                styleOptionButton(seriesOnBtn,
                        bookSeriesEnabled, "開啟");
            };
            refreshBookSeries.run();
            View.OnClickListener seriesClick = v -> {
                boolean on = v == seriesOnBtn;
                if (on == bookSeriesEnabled) return;
                bookSeriesEnabled = on;
                if (!on) librarySeriesKey = null;
                saveSettings();
                refreshBookSeries.run();
            };
            seriesOffBtn.setOnClickListener(seriesClick);
            seriesOnBtn.setOnClickListener(seriesClick);
            root.addView(row(seriesOffBtn, seriesOnBtn));
            root.addView(label("放在同一個資料夾的書會合併成一個"
                    + "系列，點進去看各本；只有一本的照原樣顯示。"
                    + "漫畫櫃不受影響。", 14));
        }

        // Still section 3: dictionary (v2.2). The intro text
        // is Kang's approved wording, verbatim.
        {
            addSubHeader(root, "查字典");
            root.addView(label("查字典：長按選字查釋義", 15));
            final Button dictOnlineBtn = bigButton("");
            final Button dictOfflineBtn = bigButton("");
            dictOnlineBtn.setTextSize(14);
            dictOfflineBtn.setTextSize(14);
            dictOnlineBtn.setMinHeight(dp(48));
            dictOfflineBtn.setMinHeight(dp(48));
            final TextView dictStatus =
                    label(dictStatusText(), 14);
            Runnable refreshDict = () -> {
                styleOptionButton(dictOnlineBtn, dictMode == 0,
                        "線上查（中文萌典、英文 Wiktionary "
                        + "英文釋義，只送選的詞）");
                styleOptionButton(dictOfflineBtn, dictMode == 1,
                        "離線查（下載字典包，含英翻中，不連網）");
                dictStatus.setText(dictStatusText());
            };
            refreshDict.run();
            dictOnlineBtn.setOnClickListener(v -> {
                dictMode = 0;
                saveSettings();
                refreshDict.run();
            });
            dictOfflineBtn.setOnClickListener(v -> {
                dictMode = 1;
                saveSettings();
                refreshDict.run();
                if (!Dictionary.isPackReady(dictPackDir())
                        && !dictDownloading)
                    promptDictDownload(refreshDict);
            });
            root.addView(dictOnlineBtn, new LinearLayout
                    .LayoutParams(LinearLayout.LayoutParams
                            .MATCH_PARENT,
                            LinearLayout.LayoutParams
                                    .WRAP_CONTENT));
            root.addView(dictOfflineBtn, new LinearLayout
                    .LayoutParams(LinearLayout.LayoutParams
                            .MATCH_PARENT,
                            LinearLayout.LayoutParams
                                    .WRAP_CONTENT));
            root.addView(dictStatus);
            Button dictDownloadBtn = bigButton(
                    "下載／重新下載離線字典包");
            dictDownloadBtn.setTextSize(14);
            dictDownloadBtn.setOnClickListener(v -> {
                if (dictDownloading) {
                    toast("離線字典包下載中："
                            + dictDownloadStage);
                    refreshDict.run();
                    return;
                }
                promptDictDownload(refreshDict);
            });
            Button dictDeleteBtn = bigButton("刪除離線字典包");
            dictDeleteBtn.setTextSize(14);
            dictDeleteBtn.setOnClickListener(v -> {
                if (dictDownloading) {
                    toast("下載中，無法刪除");
                    return;
                }
                if (!Dictionary.isPackReady(dictPackDir())) {
                    toast("離線字典包尚未下載");
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("刪除離線字典包？")
                        .setMessage("刪除後離線查需要重新下載；"
                                + "線上查不受影響。")
                        .setPositiveButton("刪除", (d, w) -> {
                            toast("刪除離線字典包中…");
                            new Thread(() -> {
                                Dictionary.deletePack(
                                        dictPackDir());
                                runOnUiThread(() -> {
                                    if (isFinishing())
                                        return;
                                    toast("已刪除離線字典包");
                                    refreshDict.run();
                                });
                            }).start();
                        })
                        .setNegativeButton("取消", null)
                        .show();
            });
            root.addView(row(dictDownloadBtn, dictDeleteBtn));
            root.addView(label("閱讀時長按文字拖選，按「查字典」。"
                    + "線上查只把選的詞送到萌典／Wiktionary"
                    + "（查不到時試較短前綴或英文變化形），"
                    + "不送書名、進度或裝置資訊。離線字典包"
                    + "只在你選擇下載時才下載，不含在軟體裡；"
                    + "中文來源為教育部《重編國語辭典修訂本》"
                    + "（CC BY-ND 3.0 TW），英漢來源為 ECDICT"
                    + "（MIT）。", 14));
        }

        // Still section 3: auto page turn + sleep timer
        // (v2.2). Choices are option buttons; auto-turn only
        // runs while reading, sleep counts from opening a book.
        {
            addSubHeader(root, "自動翻頁與睡眠定時");
            root.addView(label("自動翻頁（閱讀時每隔幾秒翻一頁；"
                    + "手動翻頁會重新計時，開設定或朗讀時暫停，"
                    + "到最後一頁自動停止）", 15));
            final int[] autoChoices =
                    {0, 5, 10, 15, 20, 30, 45, 60};
            final Button[] autoBtns =
                    new Button[autoChoices.length];
            Runnable refreshAuto = () -> {
                for (int i = 0; i < autoChoices.length; i++)
                    styleOptionButton(autoBtns[i],
                            autoPageSeconds == autoChoices[i],
                            autoChoices[i] == 0 ? "關閉"
                                    : autoChoices[i] + " 秒");
            };
            for (int i = 0; i < autoChoices.length; i++) {
                final int secs = autoChoices[i];
                Button b = bigButton("");
                b.setTextSize(14);
                b.setMinHeight(dp(44));
                fitSingleLine(b, 14);
                b.setOnClickListener(v -> {
                    setAutoPageSeconds(secs);
                    refreshAuto.run();
                });
                autoBtns[i] = b;
            }
            refreshAuto.run();
            root.addView(row(autoBtns[0], autoBtns[1],
                    autoBtns[2], autoBtns[3]));
            root.addView(row(autoBtns[4], autoBtns[5],
                    autoBtns[6], autoBtns[7]));
            root.addView(label("睡眠定時（開始閱讀後計時，時間到"
                    + "自動關閉軟體，進度會先保存）", 15));
            final int[] sleepChoices =
                    {0, 15, 30, 45, 60, 90, 120};
            final Button[] sleepBtns =
                    new Button[sleepChoices.length];
            Runnable refreshSleep = () -> {
                for (int i = 0; i < sleepChoices.length; i++)
                    styleOptionButton(sleepBtns[i],
                            sleepMinutes == sleepChoices[i],
                            sleepChoices[i] == 0 ? "關閉"
                                    : sleepChoices[i] + " 分");
            };
            for (int i = 0; i < sleepChoices.length; i++) {
                final int mins = sleepChoices[i];
                Button b = bigButton("");
                b.setTextSize(14);
                b.setMinHeight(dp(44));
                fitSingleLine(b, 14);
                b.setOnClickListener(v -> {
                    setSleepMinutes(mins);
                    refreshSleep.run();
                });
                sleepBtns[i] = b;
            }
            refreshSleep.run();
            root.addView(row(sleepBtns[0], sleepBtns[1],
                    sleepBtns[2], sleepBtns[3]));
            // Second row padded to the same 4-column geometry.
            LinearLayout sleepRow2 = new LinearLayout(this);
            sleepRow2.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 4; i < sleepChoices.length; i++)
                sleepRow2.addView(sleepBtns[i],
                        new LinearLayout.LayoutParams(0,
                                LinearLayout.LayoutParams
                                        .WRAP_CONTENT, 1f));
            sleepRow2.addView(new View(this),
                    new LinearLayout.LayoutParams(0, 1, 1f));
            root.addView(sleepRow2);
        }

        // Section 4: local directories (v1.8 original library vs local
        // sync directory, inserted before sync).
        addSectionHeader(root, "【四、本地目錄】", false);
        buildLocalDirSection(root);

        // Section 5 (LAST): cloud sync. Convention (Kang, v1.4): the sync
        // section is always the final settings section; any future
        // section goes before this one, never after it.
        addSectionHeader(root, "【五、同步設定】", false);
        buildSyncSection(root);

        return panel;
    }

    private abstract static class SimpleSeek implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar s) {}
        @Override public void onStopTrackingTouch(SeekBar s) {}
    }
}

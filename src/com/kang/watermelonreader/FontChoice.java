package com.kang.watermelonreader;

import java.util.Locale;

/**
 * Font selection model (settings section 1, 字體選擇): built-in
 * system families plus user-imported font files copied into the
 * app-internal fonts/ directory. Imported fonts are NOT synced to
 * the cloud (each device imports its own) and are never written to
 * the read-only original library directory.
 *
 * A choice id is "builtin:<family>" or "file:<filename in fonts/>".
 * Pure logic only, JVM-tested in tests/FontChoiceTest.java; actual
 * Typeface loading lives in MainActivity.
 */
public class FontChoice {
    public static final String PREFIX_BUILTIN = "builtin:";
    public static final String PREFIX_FILE = "file:";
    public static final String DEFAULT_ID = PREFIX_BUILTIN + "default";

    /** Built-in families offered on every device: {family, label}.
     *  These are the standard Android generic families; CJK glyphs
     *  may fall back to the device CJK font where a family has none. */
    public static final String[][] BUILTINS = {
            {"default", "系統預設"},
            {"serif", "襯線 SERIF"},
            {"sans-serif", "無襯線 SANS"},
            {"monospace", "等寬 MONO"},
    };

    public static boolean isBuiltin(String id) {
        return id != null && id.startsWith(PREFIX_BUILTIN);
    }

    public static boolean isImported(String id) {
        return id != null && id.startsWith(PREFIX_FILE)
                && id.length() > PREFIX_FILE.length();
    }

    /** Family name for a builtin id, or null. */
    public static String builtinFamily(String id) {
        if (!isBuiltin(id)) return null;
        String fam = id.substring(PREFIX_BUILTIN.length());
        for (String[] b : BUILTINS) if (b[0].equals(fam)) return fam;
        return null;
    }

    /** Filename inside fonts/ for an imported id, or null. Rejects
     *  path separators so a stored id can never escape fonts/. */
    public static String importedFileName(String id) {
        if (!isImported(id)) return null;
        String name = id.substring(PREFIX_FILE.length());
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.equals(".") || name.equals("..")) return null;
        return name;
    }

    /** Supported import extensions: TTF / OTF / TTC. A TTC loads its
     *  first face only (Typeface.createFromFile behaviour). */
    public static boolean isSupportedFontFileName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".ttf") || n.endsWith(".otf")
                || n.endsWith(".ttc");
    }

    /**
     * Magic-byte check so a renamed non-font file is rejected before
     * it enters the list: TTF 00 01 00 00 or 'true'/'typ1', OTF
     * 'OTTO', TTC 'ttcf'.
     */
    public static boolean hasFontMagic(byte[] head) {
        if (head == null || head.length < 4) return false;
        if (head[0] == 0 && head[1] == 1 && head[2] == 0 && head[3] == 0)
            return true;
        String tag = new String(head, 0, 4,
                java.nio.charset.StandardCharsets.US_ASCII);
        return tag.equals("true") || tag.equals("typ1")
                || tag.equals("OTTO") || tag.equals("ttcf");
    }

    /**
     * Safe filename for storage inside fonts/: strips any path,
     * replaces characters that are awkward on filesystems, keeps
     * the extension. Returns null when nothing usable remains or
     * the extension is unsupported.
     */
    public static String sanitizeFileName(String displayName) {
        if (displayName == null) return null;
        String name = displayName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.trim();
        if (!isSupportedFontFileName(name)) return null;
        int dot = name.lastIndexOf('.');
        String base = name.substring(0, dot);
        String ext = name.substring(dot).toLowerCase(Locale.US);
        base = base.replaceAll("[\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (base.isEmpty() || base.equals(".") || base.equals(".."))
            base = "font";
        if (base.length() > 80) base = base.substring(0, 80);
        return base + ext;
    }

    /** "name.ttf" -> "name (1).ttf" style de-duplication. */
    public static String dedupeFileName(String name,
                                        java.util.Set<String> existing) {
        if (!existing.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            String cand = base + " (" + i + ")" + ext;
            if (!existing.contains(cand)) return cand;
        }
    }
}

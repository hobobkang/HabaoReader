package com.kang.watermelonreader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.HashMap;
import java.util.Map;

/**
 * Simplified -> Traditional Chinese conversion (v1.9), pure Java so it
 * can be unit-tested on the desktop JVM.
 *
 * Data comes from assets/s2t.txt, derived from the OpenCC dictionaries
 * STCharacters.txt + STPhrases.txt (https://github.com/BYVoid/OpenCC,
 * Apache License 2.0; see README and tools/make_s2t_data.py). Phrases
 * whose conversion equals the per-character conversion were dropped at
 * generation time, so the remaining phrase entries are exactly the
 * ones that disambiguate one-to-many characters:
 *   头发 -> 頭髮 (发 = 髮) but 发现 -> 發現 (发 = 發)
 *   干杯 -> 乾杯 (干 = 乾) but 干部 -> 幹部 (干 = 幹)
 *   皇后 -> 皇后 (后 stays 后) but 以后 -> 以後 (后 = 後)
 *
 * Conversion is longest-match: at each position the longest phrase
 * starting there wins, otherwise the single-character mapping applies.
 * Every mapping preserves length (verified at data generation), so
 * character offsets — and therefore reading-progress anchors — are
 * identical in the original and converted text. The original file is
 * never modified; conversion only affects what is displayed.
 */
public class S2TConverter {
    private final Map<String, String> phrases = new HashMap<>();
    private final Map<String, String> chars = new HashMap<>();
    /** Longest phrase (in UTF-16 units) starting with each first char,
     *  so positions that cannot start a phrase skip phrase probing. */
    private final Map<Character, Integer> maxPhraseLenByFirst =
            new HashMap<>();

    /** Parses "key<TAB>value" lines; '#' comments and blanks ignored.
     *  Keys of length 1 code point go to the character table, longer
     *  keys to the phrase table. */
    public static S2TConverter parse(Reader reader) throws IOException {
        S2TConverter c = new S2TConverter();
        BufferedReader br = reader instanceof BufferedReader
                ? (BufferedReader) reader : new BufferedReader(reader);
        String line;
        while ((line = br.readLine()) != null) {
            if (line.isEmpty() || line.charAt(0) == '#') continue;
            int tab = line.indexOf('\t');
            if (tab <= 0 || tab == line.length() - 1) continue;
            String key = line.substring(0, tab);
            String value = line.substring(tab + 1).trim();
            int sp = value.indexOf(' ');
            if (sp > 0) value = value.substring(0, sp);
            if (key.codePointCount(0, key.length()) == 1) {
                c.chars.put(key, value);
            } else {
                c.phrases.put(key, value);
                char first = key.charAt(0);
                Integer cur = c.maxPhraseLenByFirst.get(first);
                if (cur == null || key.length() > cur)
                    c.maxPhraseLenByFirst.put(first, key.length());
            }
        }
        return c;
    }

    public int charCount() { return chars.size(); }
    public int phraseCount() { return phrases.size(); }

    /** Converts a whole book text. Null/empty pass through. */
    public String convert(String text) {
        if (text == null || text.isEmpty()) return text;
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, len = text.length();
        while (i < len) {
            char c = text.charAt(i);
            // Fast path: ASCII / punctuation / whitespace never convert
            // and never start a phrase (all keys are CJK).
            if (c < 0x2E80) {
                out.append(c);
                i++;
                continue;
            }
            String replaced = null;
            int consumed = 0;
            Integer maxLen = maxPhraseLenByFirst.get(c);
            if (maxLen != null) {
                int limit = Math.min(maxLen, len - i);
                for (int n = limit; n >= 2; n--) {
                    String hit = phrases.get(text.substring(i, i + n));
                    if (hit != null) {
                        replaced = hit;
                        consumed = n;
                        break;
                    }
                }
            }
            if (replaced == null) {
                int cpLen = Character.charCount(text.codePointAt(i));
                String single = text.substring(i, i + cpLen);
                replaced = chars.get(single);
                consumed = cpLen;
                if (replaced == null) replaced = single;
            }
            out.append(replaced);
            i += consumed;
        }
        return out.toString();
    }
}

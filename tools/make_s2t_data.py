#!/usr/bin/env python3
"""Generate assets/s2t.txt (Simplified -> Traditional) from OpenCC dicts.

Source data: OpenCC STCharacters.txt + STPhrases.txt
  https://github.com/BYVoid/OpenCC  (Apache-2.0, see README)
Download those two files, then run:
  python3 tools/make_s2t_data.py STCharacters.txt STPhrases.txt assets/s2t.txt

Compaction: character entries that map to themselves are dropped, and
phrase entries whose value equals the character-by-character conversion
are dropped (the converter falls back to per-character conversion), which
keeps only phrases that disambiguate one-to-many characters
(e.g. 头发->頭髮 but 干杯->乾杯, 皇后->皇后).
Output format: one "key<TAB>value" per line, '#' comments allowed.
"""
import sys

def load(path):
    d = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.startswith("#") or "\t" not in line:
                continue
            k, v = line.rstrip("\n").split("\t")
            d[k] = v.split(" ")[0]  # first candidate only
    return d

def main():
    chars = load(sys.argv[1])
    phrases = load(sys.argv[2])
    out = sys.argv[3]
    charwise = lambda s: "".join(chars.get(c, c) for c in s)
    keep_chars = {k: v for k, v in chars.items() if k != v}
    keep_phrases = {k: v for k, v in phrases.items() if v != charwise(k)}
    with open(out, "w", encoding="utf-8") as f:
        f.write("# Simplified -> Traditional conversion data for HabaoReader.\n")
        f.write("# Derived from OpenCC STCharacters.txt + STPhrases.txt\n")
        f.write("# (https://github.com/BYVoid/OpenCC), Apache License 2.0.\n")
        f.write("# Phrases equal to per-character conversion were dropped;\n")
        f.write("# regenerate with tools/make_s2t_data.py.\n")
        for k in sorted(keep_phrases):
            f.write("%s\t%s\n" % (k, keep_phrases[k]))
        for k in sorted(keep_chars):
            f.write("%s\t%s\n" % (k, keep_chars[k]))
    print("chars kept", len(keep_chars), "phrases kept", len(keep_phrases))

if __name__ == "__main__":
    main()

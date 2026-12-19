package com.kang.watermelonreader;

/**
* Vertical-mode (直排) punctuation placement, pure Java so the
* mapping is desktop-testable. Display layer only: the book text
* and every character offset stay untouched, and horizontal mode
* never consults this class.
*
* Kang 2026-12-19: vertical columns drew punctuation in its
* horizontal form (「分寸」 with the corner brackets facing the
* wrong way). Traditional vertical typesetting wants:
*
* - Brackets / quotes / book-title marks / dashes / ellipsis:
* the horizontal glyph rotated 90 degrees clockwise, which is
* exactly the vertical form (「 -> ﹁ shape, （ -> ︵ shape,
* 《 -> ︽ shape, — -> vertical bar, … -> vertical dots).
* Rotating the original glyph avoids depending on the rare
* U+FE30-FE4F presentation-form glyphs, which e-ink system
* fonts and imported fonts may not carry.
* - Sentence punctuation 。，、：；？！: upright, moved to the
* upper-right of the character cell (教育部直式標點位置).
* The shift differs by where the ink sits in the horizontal
* glyph: 。，、 ink is bottom-left, so it needs a larger
* shift than the already-centred ：；？！.
* - Everything else (including already-vertical forms such as
* ﹁﹂︵︶ and centred dots ·・): drawn as-is, centred.
*/
public final class VerticalPunct {
private VerticalPunct() {}

/** Draw centred, unchanged. */
public static final int CENTER = 0;
/** Rotate the glyph 90 degrees clockwise about the cell centre. */
public static final int ROTATE = 1;
/** Upright, shifted to the cell's upper-right. */
public static final int UPPER_RIGHT = 2;

/** Placement kind for one character in vertical mode. */
public static int placement(char c) {
switch (c) {
// Corner brackets, quotes, parentheses and friends.
case '「': case '」': case '『': case '』':
case '｢': case '｣':
case '（': case '）': case '(': case ')':
case '〔': case '〕': case '\u3010': case '\u3011':
case '《': case '》': case '〈': case '〉':
case '［': case '］': case '[': case ']':
case '｛': case '｝': case '{': case '}':
case '〖': case '〗': case '〘': case '〙':
case '〚': case '〛':
case '“': case '”': case '‘': case '’':
case '«': case '»': case '‹': case '›':
// Dashes and leaders become vertical strokes / dots.
case '—': case '–': case '―': case '－':
case '…': case '‥': case '～': case '〜':
return ROTATE;
// Sentence punctuation: upper-right of the cell.
case '。': case '，': case '、':
case '：': case '；': case '？': case '！':
case ',': case '.': case ':': case ';':
case '?': case '!':
return UPPER_RIGHT;
default:
return CENTER;
}
}

/**
* Horizontal shift, in em, for UPPER_RIGHT punctuation.
* 。，、 ink sits bottom-left in the horizontal glyph, so it
* travels further right than the centred ：；？！.
*/
public static float shiftXEm(char c) {
switch (c) {
case '。': case '，': case '、':
return 0.42f;
default:
return 0.30f;
}
}

/** Vertical shift, in em (negative = up), for UPPER_RIGHT. */
public static float shiftYEm(char c) {
switch (c) {
case '。': case '，': case '、':
case ',': case '.':
return -0.42f;
default:
return -0.30f;
}
}
}

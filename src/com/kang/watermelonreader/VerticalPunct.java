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
* - Sentence punctuation 。，、：；？！ (and ASCII ,.:;?!):
* drawn as-is, centred and aligned with the column, exactly
* as before vc72. Kang 2026-12-19 device-tested the
* upper-right shift and asked for the centred alignment back;
* only brackets/quotes change direction.
* - Everything else (including already-vertical forms such as
* ﹁﹂︵︶ and centred dots ·・): drawn as-is, centred.
*/
public final class VerticalPunct {
private VerticalPunct() {}

/** Draw centred, unchanged. */
public static final int CENTER = 0;
/** Rotate the glyph 90 degrees clockwise about the cell centre. */
public static final int ROTATE = 1;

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
// Sentence punctuation 。，、：；？！ and ASCII ,.:;?! fall
// through to CENTER: no shift, aligned with the column
// (Kang 2026-12-19, reverting the vc72 upper-right shift).
default:
return CENTER;
}
}
}

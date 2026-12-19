package com.kang.watermelonreader;

/**
* Pure-JVM tests for vertical-mode punctuation placement
* (Kang 2026-12-19: 「分寸」 corner brackets faced the
* horizontal way in vertical columns).
* Run: javac -encoding UTF-8 -d /tmp/t \
* src/com/kang/watermelonreader/VerticalPunct.java \
* tests/VerticalPunctTest.java
* java -cp /tmp/t com.kang.watermelonreader.VerticalPunctTest
*/
public class VerticalPunctTest {
static int checks = 0;

static void check(boolean cond, String msg) {
checks++;
if (!cond) throw new AssertionError(msg);
System.out.println("ok - " + msg);
}

static void rotates(String chars, String label) {
for (int i = 0; i < chars.length(); i++) {
char c = chars.charAt(i);
check(VerticalPunct.placement(c)
== VerticalPunct.ROTATE,
label + " rotates: " + c);
}
}

static void centred(String chars, String label) {
for (int i = 0; i < chars.length(); i++) {
char c = chars.charAt(i);
check(VerticalPunct.placement(c)
== VerticalPunct.CENTER,
label + " centred: " + c);
}
}

public static void main(String[] args) {
// The reported case: corner brackets around 分寸.
rotates("「」『』｢｣", "corner brackets");
rotates("（）()〔〕\u3010\u3011《》〈〉［］[]｛｝{}〖〗〘〙〚〛",
"brackets and book-title marks");
rotates("“”‘’«»‹›", "curly quotes");
rotates("—–―－…‥～〜", "dashes and leaders");

// Sentence punctuation stays centred and aligned with the
// column, as before vc72 (Kang 2026-12-19 device test: the
// upper-right shift broke the alignment; only brackets and
// quotes change direction).
centred("。，、：；？！", "sentence punctuation");
centred(",.:;?!", "ascii sentence punctuation");

// Ordinary text, digits, latin: untouched.
centred("分寸管理其實越簡單越好AaZz0123456789", "plain text");
// Already-vertical presentation forms stay as they are.
centred("﹁﹂﹃﹄︵︶︽︾︿﹀﹇﹈︱︙", "vertical forms");
// Centred dots and misc symbols stay centred.
centred("·・／＼％＠＃＄＆＊＋＝", "centred symbols");

System.out.println("VerticalPunctTest: " + checks
+ " checks passed");
}
}

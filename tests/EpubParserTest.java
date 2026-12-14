import com.kang.watermelonreader.EpubParser;
import java.io.FileInputStream;
public class EpubParserTest {
    public static void main(String[] args) throws Exception {
        EpubParser.Result r = EpubParser.parse(new FileInputStream(args[0]));
        System.out.println("title=" + r.title);
        System.out.println("chapters=" + r.chapters);
        System.out.println("textLength=" + r.text.length());
        System.out.println("----");
        System.out.println(r.text);
        String[] must = {"西瓜測試書", "第一章 直排測試", "電子墨水閱讀器", "第二章", "音量鍵可以翻頁", "[圖片]"};
        for (String m : must) {
            if (!r.text.contains(m)) throw new AssertionError("missing: " + m);
        }
        if (r.chapters != 2) throw new AssertionError("chapters != 2");
        System.out.println("EPUB TEST PASS");
    }
}

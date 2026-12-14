import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import java.io.File;
public class PdfTextTest {
    public static void main(String[] args) throws Exception {
        PDDocument doc = PDDocument.load(new File(args[0]));
        PDFTextStripper s = new PDFTextStripper();
        s.setSortByPosition(true);
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= doc.getNumberOfPages(); i++) {
            s.setStartPage(i); s.setEndPage(i);
            sb.append(s.getText(doc));
        }
        doc.close();
        System.out.println(sb.toString());
        if (!sb.toString().contains("Watermelon Reader")) throw new AssertionError("pdf text missing");
        System.out.println("PDF TEST PASS");
    }
}

package com.kang.watermelonreader;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/**
 * Pure-Java parsers for the v1.7 text formats: TXT, MOBI/AZW3, FB2,
 * DOCX, HTML, Markdown and RTF. No Android dependencies, so every
 * parser is JVM-testable. Extracted images are returned as bytes keyed
 * by id and referenced from the text with [[IMG:id]] marker lines
 * (the same convention as PDF reflow figures).
 */
public class TextBookParser {
    public static class Result {
        public String title = "";
        public String text = "";
        public String note = ""; // e.g. detected TXT encoding
        public final Map<String, byte[]> images = new LinkedHashMap<>();
    }

    /** Thrown for formats we recognise but cannot read (DRM, HUFF...).
     *  The message is user-facing and shown as-is. */
    public static class UnsupportedBookException extends IOException {
        public UnsupportedBookException(String msg) { super(msg); }
    }

    public static Result parse(String format, InputStream in) throws Exception {
        byte[] data = readAll(in);
        switch (format) {
            case "txt": return parseTxt(data);
            case "md": case "markdown": return parseMarkdown(data);
            case "html": case "htm": return parseHtml(data);
            case "rtf": return parseRtf(data);
            case "fb2": return parseFb2(data);
            case "docx": return parseDocx(data);
            case "mobi": case "azw": case "azw3": return parseMobi(data);
            case "doc":
                throw new UnsupportedBookException(
                        "舊版 DOC（Word 97-2003 二進位格式）尚未支援。\n\n"
                        + "請先用 Word 或 LibreOffice 另存為 DOCX、EPUB 或 PDF 再開啟。");
            default:
                throw new UnsupportedBookException("不支援的格式：" + format);
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        InputStream src = in instanceof BufferedInputStream
                ? in : new BufferedInputStream(in);
        while ((n = src.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ---------- encoding detection (TXT / HTML / MD) ----------

    public static class Decoded {
        public String text;
        public String encoding;
    }

    /**
     * Detect UTF-8 / UTF-16 (BOM), otherwise choose between Big5 and
     * GB18030 by strict decoding + character scoring. Falls back to
     * UTF-8 with replacement characters.
     */
    public static Decoded decodeText(byte[] data) {
        Decoded d = new Decoded();
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF
                && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
            d.text = new String(data, 3, data.length - 3, StandardCharsets.UTF_8);
            d.encoding = "UTF-8";
            return d;
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            d.text = new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
            d.encoding = "UTF-16LE";
            return d;
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            d.text = new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
            d.encoding = "UTF-16BE";
            return d;
        }
        String utf8 = decodeStrict(data, StandardCharsets.UTF_8);
        if (utf8 != null) {
            d.text = utf8;
            d.encoding = "UTF-8";
            return d;
        }
        Charset big5 = Charset.forName("Big5");
        Charset gb = Charset.forName("GB18030");
        String big5Text = decodeStrict(data, big5);
        String gbText = decodeStrict(data, gb);
        if (big5Text == null && gbText == null) {
            d.text = new String(data, StandardCharsets.UTF_8);
            d.encoding = "UTF-8（偵測失敗，可能有亂碼）";
            return d;
        }
        if (gbText == null || (big5Text != null
                && scoreCjk(big5Text, true) >= scoreCjk(gbText, false))) {
            d.text = big5Text;
            d.encoding = "Big5";
        } else {
            d.text = gbText;
            d.encoding = "GB18030";
        }
        return d;
    }

    private static String decodeStrict(byte[] data, Charset cs) {
        try {
            return cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // Traditional-only vs simplified-only indicator characters plus
    // common function words; used only to pick Big5 vs GB18030.
    private static final String TRAD = "這裡麼為國書讀寫聽說話語認讓過還進遠運邊達選連週麼點開關門問間聞閱圖團圓園場壞塊堅壇壓夢夠頭實寶寬將專尋導層屬島嶺巖幣幫幹幾庫應廣慶廟廠廢開張強彈彌彎錄徹從復徵德憶懷戀戰戲戶拋擔據擴擺攝敵數斂斃斷時晝暈書會朧條來楊極構槍樂樁樹橋機橫檔檢歡歐歲歷歸殘殼毀氣沒沖決況泉法波泰洋洗洞津活派流淨淺混添清減渡測港遊湖滿滾漢漸漁潔潛潤潮濕濟濤澇澤燈燒燙營爺爾牆獲獨獸獻環現產畫當疊療發盜盡監盤盧眾睜瞞矚礦礙禮禍禪秋種稱積穩窮竊窯競筆節範築簡簽糧紀約紅紋納紐純紙級紛素索紫細紹終結絕給統絲經綜綠緊緒線緣編緩緯練縣縫總績繞繪繩繼續纏纖罵羅習翹聖聞聯聰聲肅脅脈腦臉臟臨舉舊莊莖萬葉著葦蒼蓋蓮蔣蔥蔦蕩營蕭薩藍藝藥蘇蘆蘭蘿處虛號虧蛻蠟蠶衛衝補裝裡製複襲見規視親覺覽觀觸計訊討訓記訪設許訴診詞試詩話該詳認語誠誤說誰課調談請論諜謙講謝謠證識譯議護譽讀變讓讒豈豐豎負財責賢敗貨質販貪貧貨責賢敗貨質販貪貧購貫貯貼貴買貸費賀賓賦賞賠賢賣賤賦質賬賭賴賺賽贊贈贍贏趙趕趨跡踐躍車軌軍軒軟軸較載輕輛輝輩輪輯輸轄轅轉轍轎轟轡辯辭農邊遼達遷遙遜遞遠適選遺遼邁還邊邏鄒鄧鄭鄰醫醬釋里鑒針釘釣鈔鈴鉛銀銅銘銳鋒鋪鋁銷鎖鋸鋼錄錘錨錫錯鍋鍛鍍鍵鎂鎮鎳鏟鏡鐘鐵鑄鑒鑽鑰鑷鑼鑾長門閃閉開閏閑間閔閘閣閥閱閩閹閻閼閾闊闋闌闍闐闒闓闔闕闖關闞闢阪阮阱防阮阱防阱阱陽陰陣階際陸陳陘陝陞陡院陣除陰陽隆隊階際隨隱隸隻雙雜雞離難雲電霧靈靜非靠面革韌韓韜韻響頁頂頃項順須頌預頑頒頓頗領頜頸頻顆題額顏願顛類顧顫顯風飛飯飲飾餅養餌餐餓館餡餵餾饅饑饒饗馬馭馮馴馳驅駁駐駑駕駘駛駙駟駢駭駱駿騁騂騅騏騖騫騰騷騸騾驀驁驂驃驄驅驆驇驈驉驊驋驌驍驎驏驐驑驒驓驔驕驖驗驘驙驚驛驟驢驣驤驥驦驧驨驩驪骫骬骭骮骯骰骱骲骳骴骵骶骷骸骹骺骻骼骽骾骿髀髁髂髃髄髅髆髇髈髉髊髋髌髍髎髏髐髑髒髓體髕髖髗高髙髚髛髜髝髞髟髠髡髢髣髤髥髦髧髨髩髪髫髬髭髮髯髰髱髲髳髴髵髶髷髸髹髺髻髼髽髾髿鬀鬁鬂鬃鬄鬅鬆鬇鬈鬉鬊鬋鬌鬍鬎鬏鬐鬑鬒鬓鬔鬕鬖鬗鬘鬙鬚鬛鬜鬝鬞鬟鬠鬡鬢鬣鬤鬥鬦鬧鬨鬩鬪鬫鬬鬭鬮鬯鬱鬰鬱鬲鬳鬴鬵鬶鬷鬸鬹鬺鬻鬼鬽鬾鬿魀魁魂魃魄魅魆魇魈魉魊魋魌魍魎魏魐魑魒魓魔魕魖魗魘魙魚魛魜魝魞魟魠魡魢魣魤魥魦魧魨魩魪魫魬魭魮魯魰魱魲魳魴魵魶魷魸魹魺魻魼魽魾魿鮀鮁鮂鮃鮄鮅鮆鮇鮈鮉鮊鮋鮌鮍鮎鮏鮐鮑鮒鮓鮔鮕鮖鮗鮘鮙鮚鮛鮜鮝鮞鮟鮠鮡鮢鮣鮤鮥鮦鮧鮨鮩鮪鮫鮬鮭鮮鮯鮰鮱鮲鮳鮴鮵鮶鮷鮸鮹鮺鮻鮼鮽鮾鮿鯀鯁鯂鯃鯄鯅鯆鯇鯈鯉鯊鯋鯌鯍鯎鯏鯐鯑鯒鯓鯔鯕鯖鯗鯘鯙鯚鯛鯜鯝鯞鯟鯠鯡鯢鯣鯤鯥鯦鯧鯨鯩鯪鯫鯬鯭鯮鯯鯰鯱鯲鯳鯴鯵鯶鯷鯸鯹鯺鯻鯼鯽鯾鯿鰀鰁鰂鰃鰄鰅鰆鰇鰈鰉鰊鰋鰌鰍鰎鰏鰐鰑鰒鰓鰔鰕鰖鰗鰘鰙鰚鰛鰜鰝鰞鰟鰠鰡鰢鰣鰤鰥鰦鰧鰨鰩鰪鰫鰬鰭鰮鰯鰰鰱鰲鰳鰴鰵鰶鰷鰸鰹鰺鰻鰼鰽鰾鰿鱀鱁鱂鱃鱄鱅鱆鱇鱈鱉鱊鱋鱌鱍鱎鱏鱐鱑鱒鱓鱔鱕鱖鱗鱘鱙鱚鱛鱜鱝鱞鱟鱠鱡鱢鱣鱤鱥鱦鱧鱨鱩鱪鱫鱬鱭鱮鱯鱰鱱鱲鱳鱴鱵鱶鱷鱸鱹鱺鱻鱼鱽鱾鱿鲀鲁鲂鲃鲄鲅鲆鲇鲈鲉鲊鲋鲌鲍鲎鲏鲐鲑鲒鲓鲔鲕鲖鲗鲘鲙鲚鲛鲜鲝鲞鲟鲠鲡鲢鲣鲤鲥鲦鲧鲨鲩鲪鲫鲬鲭鲮鲯鲰鲱鲲鲳鲴鲵鲶鲷鲸鲹鲺鲻鲼鲽鲾鲿鳀鳁鳂鳃鳄鳅鳆鳇鳈鳉鳊鳋鳌鳍鳎鳏鳐鳑鳒鳓鳔鳕鳖鳗鳘鳙鳚鳛鳜鳝鳞鳟鳠鳡鳢鳣鳤鳥鳦鳧鳨鳩鳪鳫鳬鳭鳮鳯鳰鳱鳲鳳鳴鳵鳶鳷鳸鳹鳺鳻鳼鳽鳾鳿鴀鴁鴂鴃鴄鴅鴆鴇鴈鴉鴊鴋鴌鴍鴎鴏鴐鴑鴒鴓鴔鴕鴖鴗鴘鴙鴚鴛鴜鴝鴞鴟鴠鴡鴢鴣鴤鴥鴦鴧鴨鴩鴪鴫鴬鴭鴮鴯鴰鴱鴲鴳鴴鴵鴶鴷鴸鴹鴺鴻鴼鴽鴾鴿鵀鵁鵂鵃鵄鵅鵆鵇鵈鵉鵊鵋鵌鵍鵎鵏鵐鵑鵒鵓鵔鵕鵖鵗鵘鵙鵚鵛鵜鵝鵞鵟鵠鵡鵢鵣鵤鵥鵦鵧鵨鵩鵪鵫鵬鵭鵮鵯鵰鵱鵲鵳鵴鵵鵶鵷鵸鵹鵺鵻鵼鵽鵾鵿鶀鶁鶂鶃鶄鶅鶆鶇鶈鶉鶊鶋鶌鶍鶎鶏鶐鶑鶒鶓鶔鶕鶖鶗鶘鶙鶚鶛鶜鶝鶞鶟鶠鶡鶢鶣鶤鶥鶦鶧鶨鶩鶪鶫鶬鶭鶮鶯鶰鶱鶲鶳鶴鶵鶶鶷鶸鶹鶺鶻鶼鶽鶾鶿鷀鷁鷂鷃鷄鷅鷆鷇鷈鷉鷊鷋鷌鷍鷎鷏鷐鷑鷒鷓鷔鷕鷖鷗鷘鷙鷚鷛鷜鷝鷞鷟鷠鷡鷢鷣鷤鷥鷦鷧鷨鷩鷪鷫鷬鷭鷮鷯鷰鷱鷲鷳鷴鷵鷶鷷鷸鷹鷺鷻鷼鷽鷾鷿鸀鸁鸂鸃鸄鸅鸆鸇鸈鸉鸊鸋鸌鸍鸎鸏鸐鸑鸒鸓鸔鸕鸖鸗鸘鸙鸚鸛鸜鸝鸞鸟鸠鸡鸢鸣鸤鸥鸦鸧鸨鸩鸪鸫鸬鸭鸮鸯鸰鸱鸲鸳鸴鸵鸶鸷鸸鸹鸺鸻鸼鸽鸾鸿鹀鹁鹂鹃鹄鹅鹆鹇鹈鹉鹊鹋鹌鹍鹎鹏鹐鹑鹒鹓鹔鹕鹖鹗鹘鹙鹚鹛鹜鹝鹞鹟鹠鹡鹢鹣鹤鹥鹦鹧鹨鹩鹪鹫鹬鹭鹮鹯鹰鹱鹲鹳鹴鹵鹶鹷鹸鹹鹺鹻鹼鹽鹾鹿麀麁麂麃麄麅麆麇麈麉麊麋麌麍麎麏麐麑麒麓麔麕麖麗麘麙麚麛麜麝麞麟麠麡麢麣麤麥麦麧麨麩麪麫麬麭麮麯麰麱麲麳麴麵麶麷麸麹麺麻麼麽麾麿黀黁黂黃黄黅黆黇黈黉黊黋黌黍黎黏黐黑黒黓黔黕黖黗默黙黚黛黜黝點黟黠黡黢黣黤黥黦黧黨黩黪黫黬黭黮黯黰黱黲黳黴黵黶黷黸黹黺黻黼黽黾黿鼀鼁鼂鼃鼄鼅鼆鼇鼈鼉鼊鼋鼌鼍鼎鼏鼐鼑鼒鼓鼔鼕鼖鼗鼘鼙鼚鼛鼜鼝鼞鼟鼠鼡鼢鼣鼤鼥鼦鼧鼨鼩鼪鼫鼬鼭鼮鼯鼰鼱鼲鼳鼴鼵鼶鼷鼸鼹鼺鼻鼼鼽鼾鼿齀齁齂齃齄齅齆齇齈齉齊齋齌齍齎齏齐齑齒齓齔齕齖齗齘齙齚齛齜齝齞齟齠齡齣齤齥齦齧齨齩齪齫齬齭齮齯齰齱齲齳齴齵齶齷齸齹齺齻齼齽齾齿龀龁龂龃龄龅龆龇龈龉龊龋龌龍龎龏龐龑龒龓龔龕龖龗龘龙龚龛龜龝龞龟龠龡龢龣龤龥";
    private static final String SIMP = "这里么为国书读写听说话语认让过还进远运边达选连周么点开关门问间闻阅图团圆园场坏块坚坛压梦够头实宝宽将专寻导层属岛岭岩币帮干几库应广庆庙厂废开张强弹弥弯录彻从复征德忆怀恋战戏户抛担据扩摆摄敌数敛毙断时昼晕书会胧条来杨极构枪乐桩树桥机横档检欢欧岁历归残壳毁气没冲决况泉法波泰洋洗洞津活派流净浅混添清减渡测港游湖满滚汉渐渔洁潜润潮湿济涛涝泽灯烧烫营爷尔墙获独兽献环现产画当叠疗发盗尽监盘卢众睁瞒瞩矿碍礼祸禅秋种称积稳穷窃窑竞笔节范筑简签粮纪约红纹纳纽纯纸级纷素索紫细绍终结绝给统丝经综绿紧绪线缘编缓纬练县缝总绩绕绘绳继继续缠纤骂罗习翘圣闻联聪声肃胁脉脑脸脏临举旧庄茎万叶著苇苍盖莲蒋葱茑荡营萧萨蓝艺药苏芦兰萝处虚号亏蜕蜡蚕卫冲补装里制复袭见规视亲觉览观触计讯讨训记访设许诉诊词试诗话该详认语诚误说谁课调谈请论谍谦讲谢谣证识别译议护誉读变让谗岂丰竖负财责贤败货质贩贪贫货责贤败货质贩贪贫购贯贮贴贵买贷费贺宾赋赏赔贤卖贱赋质账赌赖赚赛赞赠赡赢赵赶趋迹践跃车轨军轩软轴较载轻辆辉辈轮辑输辖辕转辙轿轰辔辩辞农边辽达迁遥逊递远适选遗辽迈还边逻邹邓郑邻医酱释里鉴针钉钓钞铃铅银铜铭锐锋铺铝销锁锯钢录锤锚锡错锅锻镀键镁镇镍铲镜钟铁铸鉴钻钥镊锣銮长门闪闭开闰闲间闵闸阁阀阅闽阉阎阏阈阔阙阑阇阗阒阓阖阕闯关阚辟阪阮阱防阮阱防阱阱阳阴阵阶际陆陈陉陕升陡院阵除阴阳隆队阶际随隐隶只双杂鸡离难云电雾灵静非靠面革韧韩韬韵响页顶顷项顺须颂预顽颁顿颇领颌颈频颗题额颜愿颠类顾颤显风飞饭饮饰饼养饵餐饿馆馅喂馏馒饥饶飨马御冯驯驰驱驳驻驽驾骀驶驸驷骈骇骆骏骋骂骃骐骛骞腾骚骟骡骜骢骣骥骦骧骨骪骫骬骭骮骯骰骱骲骳骴骵骶骷骸骹骺骻骼骽骾骿髀髁髂髃髄髅髆髇髈髉髊髋髌髍髎髏髐髑髒髓体髕髖髗高髙髚髛髜髝髞髟髠髡髢髣髤髥髦髧髨髩髪髫髬髭髮髯髰髱髲髳髴髵髶髷髸髹髺髻髼髽髾髿鬀鬁鬂鬃鬄鬅鬆鬇鬈鬉鬊鬋鬌鬍鬎鬏鬐鬑鬒鬓鬔鬕鬖鬗鬘鬙鬚鬛鬜鬝鬞鬟鬠鬡鬢鬣鬤鬥鬦鬧鬨鬩鬪鬫鬬鬭鬮鬯鬱鬰鬱鬲鬳鬴鬵鬶鬷鬸鬹鬺鬻鬼鬽鬾鬿魀魁魂魃魄魅魆魇魈魉魊魋魌魍魎魏魐魑魒魓魔魕魖魗魘魙魚魛魜魝魞魟魠魡魢魣魤魥魦魧魨魩魪魫魬魭魮魯魰魱魲魳魴魵魶魷魸魹魺魻魼魽魾魿鮀鮁鮂鮃鮄鮅鮆鮇鮈鮉鮊鮋鮌鮍鮎鮏鮐鮑鮒鮓鮔鮕鮖鮗鮘鮙鮚鮛鮜鮝鮞鮟鮠鮡鮢鮣鮤鮥鮦鮧鮨鮩鮪鮫鮬鮭鮮鮯鮰鮱鮲鮳鮴鮵鮶鮷鮸鮹鮺鮻鮼鮽鮾鮿鯀鯁鯂鯃鯄鯅鯆鯇鯈鯉鯊鯋鯌鯍鯎鯏鯐鯑鯒鯓鯔鯕鯖鯗鯘鯙鯚鯛鯜鯝鯞鯟鯠鯡鯢鯣鯤鯥鯦鯧鯨鯩鯪鯫鯬鯭鯮鯯鯰鯱鯲鯳鯴鯵鯶鯷鯸鯹鯺鯻鯼鯽鯾鯿鰀鰁鰂鰃鰄鰅鰆鰇鰈鰉鰊鰋鰌鰍鰎鰏鰐鰑鰒鰓鰔鰕鰖鰗鰘鰙鰚鰛鰜鰝鰞鰟鰠鰡鰢鰣鰤鰥鰦鰧鰨鰩鰪鰫鰬鰭鰮鰯鰰鰱鰲鰳鰴鰵鰶鰷鰸鰹鰺鰻鰼鰽鰾鰿鱀鱁鱂鱃鱄鱅鱆鱇鱈鱉鱊鱋鱌鱍鱎鱏鱐鱑鱒鱓鱔鱕鱖鱗鱘鱙鱚鱛鱜鱝鱞鱟鱠鱡鱢鱣鱤鱥鱦鱧鱨鱩鱪鱫鱬鱭鱮鱯鱰鱱鱲鱳鱴鱵鱶鱷鱸鱹鱺鱻鱼鱽鱾鱿鲀鲁鲂鲃鲄鲅鲆鲇鲈鲉鲊鲋鲌鲍鲎鲏鲐鲑鲒鲓鲔鲕鲖鲗鲘鲙鲚鲛鲜鲝鲞鲟鲠鲡鲢鲣鲤鲥鲦鲧鲨鲩鲪鲫鲬鲭鲮鲯鲰鲱鲲鲳鲴鲵鲶鲷鲸鲹鲺鲻鲼鲽鲾鲿鳀鳁鳂鳃鳄鳅鳆鳇鳈鳉鳊鳋鳌鳍鳎鳏鳐鳑鳒鳓鳔鳕鳖鳗鳘鳙鳚鳛鳜鳝鳞鳟鳠鳡鳢鳣鳤鳥鳦鳧鳨鳩鳪鳫鳬鳭鳮鳯鳰鳱鳲鳳鳴鳵鳶鳷鳸鳹鳺鳻鳼鳽鳾鳿鴀鴁鴂鴃鴄鴅鴆鴇鴈鴉鴊鴋鴌鴍鴎鴏鴐鴑鴒鴓鴔鴕鴖鴗鴘鴙鴚鴛鴜鴝鴞鴟鴠鴡鴢鴣鴤鴥鴦鴧鴨鴩鴪鴫鴬鴭鴮鴯鴰鴱鴲鴳鴴鴵鴶鴷鴸鴹鴺鴻鴼鴽鴾鴿鵀鵁鵂鵃鵄鵅鵆鵇鵈鵉鵊鵋鵌鵍鵎鵏鵐鵑鵒鵓鵔鵕鵖鵗鵘鵙鵚鵛鵜鵝鵞鵟鵠鵡鵢鵣鵤鵥鵦鵧鵨鵩鵪鵫鵬鵭鵮鵯鵰鵱鵲鵳鵴鵵鵶鵷鵸鵹鵺鵻鵼鵽鵾鵿鶀鶁鶂鶃鶄鶅鶆鶇鶈鶉鶊鶋鶌鶍鶎鶏鶐鶑鶒鶓鶔鶕鶖鶗鶘鶙鶚鶛鶜鶝鶞鶟鶠鶡鶢鶣鶤鶥鶦鶧鶨鶩鶪鶫鶬鶭鶮鶯鶰鶱鶲鶳鶴鶵鶶鶷鶸鶹鶺鶻鶼鶽鶾鶿鷀鷁鷂鷃鷄鷅鷆鷇鷈鷉鷊鷋鷌鷍鷎鷏鷐鷑鷒鷓鷔鷕鷖鷗鷘鷙鷚鷛鷜鷝鷞鷟鷠鷡鷢鷣鷤鷥鷦鷧鷨鷩鷪鷫鷬鷭鷮鷯鷰鷱鷲鷳鷴鷵鷶鷷鷸鷹鷺鷻鷼鷽鷾鷿鸀鸁鸂鸃鸄鸅鸆鸇鸈鸉鸊鸋鸌鸍鸎鸏鸐鸑鸒鸓鸔鸕鸖鸗鸘鸙鸚鸛鸜鸝鸞鸟鸠鸡鸢鸣鸤鸥鸦鸧鸨鸩鸪鸫鸬鸭鸮鸯鸰鸱鸲鸳鸴鸵鸶鸷鸸鸹鸺鸻鸼鸽鸾鸿鹀鹁鹂鹃鹄鹅鹆鹇鹈鹉鹊鹋鹌鹍鹎鹏鹐鹑鹒鹓鹔鹕鹖鹗鹘鹙鹚鹛鹜鹝鹞鹟鹠鹡鹢鹣鹤鹥鹦鹧鹨鹩鹪鹫鹬鹭鹮鹯鹰鹱鹲鹳鹴鹵鹶鹷鹸鹹鹺鹻鹼鹽鹾鹿麀麁麂麃麄麅麆麇麈麉麊麋麌麍麎麏麐麑麒麓麔麕麖麗麘麙麚麛麜麝麞麟麠麡麢麣麤麥麦麧麨麩麪麫麬麭麮麯麰麱麲麳麴麵麶麷麸麹麺麻麼麽麾麿黀黁黂黃黄黅黆黇黈黉黊黋黌黍黎黏黐黑黒黓黔黕黖黗默黙黚黛黜黝點黟黠黡黢黣黤黥黦黧黨黩黪黫黬黭黮黯黰黱黲黳黴黵黶黷黸黹黺黻黼黽黾黿鼀鼁鼂鼃鼄鼅鼆鼇鼈鼉鼊鼋鼌鼍鼎鼏鼐鼑鼒鼓鼔鼕鼖鼗鼘鼙鼚鼛鼜鼝鼞鼟鼠鼡鼢鼣鼤鼥鼦鼧鼨鼩鼪鼫鼬鼭鼮鼯鼰鼱鼲鼳鼴鼵鼶鼷鼸鼹鼺鼻鼼鼽鼾鼿齀齁齂齃齄齅齆齇齈齉齊齋齌齍齎齏齐齑齒齓齔齕齖齗齘齙齚齛齜齝齞齟齠齡齣齤齥齦齧齨齩齪齫齬齭齮齯齰齱齲齳齴齵齶齷齸齹齺齻齼齽齾齿龀龁龂龃龄龅龆龇龈龉龊龋龌龍龎龏龐龑龒龓龔龕龖龗龘龙龚龛龜龝龞龟龠龡龢龣龤龥";

    private static int scoreCjk(String text, boolean traditional) {
        String indicators = traditional ? TRAD : SIMP;
        String other = traditional ? SIMP : TRAD;
        int score = 0;
        int limit = Math.min(text.length(), 20000);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c == '�') score -= 20;
            else if (c >= '\uE000' && c <= '\uF8FF') score -= 5; // private use
            else if (indicators.indexOf(c) >= 0) score += 3;
            else if (other.indexOf(c) >= 0) score -= 1;
            else if (c >= '\u4E00' && c <= '\u9FFF') score += 1;
        }
        return score;
    }

    private static String normalizeParagraphs(String text) {
        String s = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder();
        int blank = 0;
        for (String line : lines) {
            String t = line.replaceAll("[ \\t\\u00A0]+$", "");
            if (t.trim().isEmpty()) {
                if (++blank <= 1 && out.length() > 0) out.append("\n");
            } else {
                blank = 0;
                out.append(t).append("\n");
            }
        }
        return out.toString().trim() + "\n";
    }

    // ---------- TXT / MD / HTML ----------

    private static Result parseTxt(byte[] data) {
        Decoded d = decodeText(data);
        Result r = new Result();
        r.text = normalizeParagraphs(d.text);
        r.note = "編碼：" + d.encoding;
        if (r.text.trim().isEmpty())
            throw new IllegalArgumentException("TXT 檔案沒有文字內容");
        return r;
    }

    private static Result parseMarkdown(byte[] data) {
        Decoded d = decodeText(data);
        String s = d.text;
        // Images become placeholders; links keep their text; heading
        // lines are kept as-is (Kang: 標題行保留).
        s = Pattern.compile("!\\[[^]]*]\\([^)]*\\)").matcher(s)
                .replaceAll("\n[圖片]\n");
        s = Pattern.compile("\\[([^]]+)]\\([^)]*\\)").matcher(s)
                .replaceAll("$1");
        Result r = new Result();
        r.text = normalizeParagraphs(s);
        r.note = "編碼：" + d.encoding;
        Matcher m = Pattern.compile("(?m)^#\\s+(.+)$").matcher(s);
        if (m.find()) r.title = m.group(1).trim();
        return r;
    }

    private static Result parseHtml(byte[] data) {
        // Honour a declared charset when present, else auto-detect.
        String head = new String(data, 0, Math.min(data.length, 2048),
                StandardCharsets.ISO_8859_1);
        Matcher cm = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([a-z0-9_-]+)")
                .matcher(head);
        String html;
        String enc;
        if (cm.find() && Charset.isSupported(cm.group(1))) {
            Charset cs = Charset.forName(cm.group(1));
            html = new String(data, cs);
            enc = cs.name();
        } else {
            Decoded d = decodeText(data);
            html = d.text;
            enc = d.encoding;
        }
        Result r = new Result();
        Matcher tm = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
        if (tm.find()) r.title = EpubParser.decodeEntities(
                tm.group(1).replaceAll("<[^>]+>", "")).trim();
        r.text = EpubParser.htmlToText(html).trim() + "\n";
        r.note = "編碼：" + enc;
        if (r.text.trim().isEmpty())
            throw new IllegalArgumentException("HTML 檔案解析不到文字內容");
        return r;
    }

    // ---------- RTF (basic text extraction) ----------

    private static final String[] RTF_SKIP_DESTINATIONS = {
            "fonttbl", "colortbl", "stylesheet", "info", "pict",
            "object", "header", "footer", "footnote", "annotation",
            "themedata", "colorschememapping", "datastore", "generator",
            "filetbl", "listtable", "listoverridetable", "rsidtbl",
            "mmathPr"};

    private static Result parseRtf(byte[] data) throws Exception {
        String s = new String(data, StandardCharsets.ISO_8859_1);
        if (!s.startsWith("{\\rtf"))
            throw new UnsupportedBookException("不是有效的 RTF 檔案");
        int codePage = 950; // Taiwan default; \ansicpg overrides
        Matcher cpm = Pattern.compile("\\\\ansicpg(\\d+)").matcher(s);
        if (cpm.find()) codePage = Integer.parseInt(cpm.group(1));
        Charset cs;
        try {
            cs = Charset.forName("windows-" + codePage);
        } catch (Exception e) {
            cs = Charset.forName("Big5");
        }
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream pending = new ByteArrayOutputStream();
        Deque<Boolean> skipStack = new ArrayDeque<>();
        boolean skip = false;
        int i = 0, len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c == '{') {
                skipStack.push(skip);
                i++;
                // Destination groups whose content is not body text.
                String rest = s.substring(i, Math.min(len, i + 40));
                for (String dest : RTF_SKIP_DESTINATIONS) {
                    if (rest.startsWith("\\" + dest)
                            || rest.startsWith("\\*\\" + dest)) {
                        skip = true;
                        break;
                    }
                }
            } else if (c == '}') {
                skip = skipStack.isEmpty() ? false : skipStack.pop();
                i++;
            } else if (c == '\\' && i + 1 < len) {
                char next = s.charAt(i + 1);
                if (next == '\'') {
                    if (i + 3 < len && !skip) {
                        try {
                            pending.write(Integer.parseInt(
                                    s.substring(i + 2, i + 4), 16));
                        } catch (NumberFormatException ignored) {}
                    }
                    i += 4;
                } else if (Character.isLetter(next)) {
                    int j = i + 1;
                    while (j < len && Character.isLetter(s.charAt(j))) j++;
                    String word = s.substring(i + 1, j);
                    int k = j;
                    if (k < len && (s.charAt(k) == '-' || Character.isDigit(s.charAt(k)))) {
                        if (s.charAt(k) == '-') k++;
                        while (k < len && Character.isDigit(s.charAt(k))) k++;
                    }
                    String num = s.substring(j, k);
                    if (k < len && s.charAt(k) == ' ') k++; // delimiter
                    if (!skip) {
                        flushRtfBytes(out, pending, cs);
                        switch (word) {
                            case "par": case "sect": case "page":
                                out.append("\n\n"); break;
                            case "line": out.append("\n"); break;
                            case "tab": out.append("\t"); break;
                            case "u":
                                try {
                                    int code = Integer.parseInt(num);
                                    if (code < 0) code += 65536;
                                    out.append((char) code);
                                } catch (NumberFormatException ignored) {}
                                // Skip the fallback character(s) (ucN count).
                                // defaults to 1; skip one plain char or \'xx.
                                if (k < len && s.charAt(k) != '\\'
                                        && s.charAt(k) != '{' && s.charAt(k) != '}')
                                    k++;
                                break;
                            default: break;
                        }
                    }
                    i = k;
                } else {
                    if (!skip && (next == '\\' || next == '{' || next == '}')) {
                        flushRtfBytes(out, pending, cs);
                        out.append(next);
                    } else if (!skip && next == '~') {
                        flushRtfBytes(out, pending, cs);
                        out.append(' ');
                    }
                    i += 2;
                }
            } else {
                if (!skip && c != '\r' && c != '\n') {
                    if (c < 128) {
                        flushRtfBytes(out, pending, cs);
                        out.append(c);
                    } else {
                        pending.write(c);
                    }
                }
                i++;
            }
        }
        flushRtfBytes(out, pending, cs);
        Result r = new Result();
        r.text = normalizeParagraphs(out.toString());
        if (r.text.trim().isEmpty())
            throw new UnsupportedBookException("RTF 檔案解析不到文字內容");
        return r;
    }

    private static void flushRtfBytes(StringBuilder out,
                                      ByteArrayOutputStream pending, Charset cs) {
        if (pending.size() == 0) return;
        out.append(new String(pending.toByteArray(), cs));
        pending.reset();
    }

    // ---------- FB2 ----------

    private static Result parseFb2(byte[] data) throws Exception {
        // .fb2.zip: unwrap the first .fb2 entry.
        if (data.length > 4 && data[0] == 'P' && data[1] == 'K') {
            Map<String, byte[]> entries = unzip(data);
            byte[] inner = null;
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (e.getKey().toLowerCase(Locale.ROOT).endsWith(".fb2")) {
                    inner = e.getValue();
                    break;
                }
            }
            if (inner == null)
                throw new UnsupportedBookException("ZIP 內找不到 FB2 檔案");
            data = inner;
        }
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try {
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        } catch (Exception ignored) {}
        Document doc = f.newDocumentBuilder().parse(new ByteArrayInputStream(data));
        Result r = new Result();
        NodeList titles = doc.getElementsByTagNameNS("*", "book-title");
        if (titles.getLength() > 0)
            r.title = titles.item(0).getTextContent().trim();
        // Embedded base64 images: <binary id=".." content-type="..">..</binary>
        NodeList binaries = doc.getElementsByTagNameNS("*", "binary");
        for (int i = 0; i < binaries.getLength(); i++) {
            Element el = (Element) binaries.item(i);
            String id = el.getAttribute("id");
            if (id.isEmpty()) continue;
            try {
                byte[] img = base64Decode(el.getTextContent());
                if (img.length > 0) r.images.put("fb2-" + sanitizeId(id), img);
            } catch (Exception ignored) {}
        }
        StringBuilder sb = new StringBuilder();
        if (!r.title.isEmpty()) sb.append(r.title).append("\n\n");
        NodeList bodies = doc.getElementsByTagNameNS("*", "body");
        for (int i = 0; i < bodies.getLength(); i++) {
            Element body = (Element) bodies.item(i);
            if ("notes".equals(body.getAttribute("name"))) continue;
            fb2Walk(body, sb, r);
        }
        r.text = normalizeParagraphs(sb.toString());
        if (r.text.trim().isEmpty())
            throw new UnsupportedBookException("FB2 解析不到文字內容");
        return r;
    }

    private static void fb2Walk(Node node, StringBuilder sb, Result r) {
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE) continue;
            String tag = child.getLocalName() != null
                    ? child.getLocalName() : child.getNodeName();
            switch (tag) {
                case "title": case "subtitle": case "p": case "v":
                case "text-author": case "date": case "epigraph":
                    String t = fb2Inline(child, r).trim();
                    if (!t.isEmpty()) sb.append(t).append("\n\n");
                    break;
                case "empty-line":
                    sb.append("\n");
                    break;
                case "image": {
                    String href = fb2Href((Element) child);
                    appendImageMarker(sb, r, "fb2-" + sanitizeId(href));
                    break;
                }
                case "section": case "body": case "poem": case "stanza":
                case "cite": case "annotation":
                    fb2Walk(child, sb, r);
                    break;
                default:
                    fb2Walk(child, sb, r);
                    break;
            }
        }
    }

    private static String fb2Inline(Node node, Result r) {
        StringBuilder sb = new StringBuilder();
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE) {
                sb.append(child.getTextContent());
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                String tag = child.getLocalName() != null
                        ? child.getLocalName() : child.getNodeName();
                if ("image".equals(tag)) {
                    String href = fb2Href((Element) child);
                    String id = "fb2-" + sanitizeId(href);
                    if (r.images.containsKey(id))
                        sb.append("\n[[IMG:").append(id).append("]]\n");
                } else {
                    sb.append(fb2Inline(child, r));
                }
            }
        }
        return sb.toString().replaceAll("[ \\t]+", " ");
    }

    private static String fb2Href(Element el) {
        String href = el.getAttributeNS(
                "http://www.w3.org/1999/xlink", "href");
        if (href == null || href.isEmpty()) href = el.getAttribute("l:href");
        if (href == null || href.isEmpty()) href = el.getAttribute("href");
        if (href != null && href.startsWith("#")) href = href.substring(1);
        return href == null ? "" : href;
    }

    // ---------- DOCX ----------

    private static Result parseDocx(byte[] data) throws Exception {
        Map<String, byte[]> entries = unzip(data);
        byte[] docXml = entries.get("word/document.xml");
        if (docXml == null)
            throw new UnsupportedBookException(
                    "不是有效的 DOCX：缺少 word/document.xml");
        // Relationship id -> image part path.
        Map<String, String> relImages = new HashMap<>();
        byte[] rels = entries.get("word/_rels/document.xml.rels");
        if (rels != null) {
            Matcher m = Pattern.compile(
                    "Id=\"([^\"]+)\"[^>]*Target=\"([^\"]+)\"")
                    .matcher(new String(rels, StandardCharsets.UTF_8));
            while (m.find()) {
                String target = m.group(2).replace('\\', '/');
                if (!target.startsWith("word/"))
                    target = EpubParser.resolve("word/", target);
                relImages.put(m.group(1), target);
            }
        }
        Result r = new Result();
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        Document doc = f.newDocumentBuilder()
                .parse(new ByteArrayInputStream(docXml));
        StringBuilder sb = new StringBuilder();
        NodeList paras = doc.getElementsByTagNameNS("*", "p");
        int imgSeq = 0;
        for (int i = 0; i < paras.getLength(); i++) {
            Element p = (Element) paras.item(i);
            StringBuilder line = new StringBuilder();
            NodeList texts = p.getElementsByTagNameNS("*", "t");
            for (int j = 0; j < texts.getLength(); j++)
                line.append(texts.item(j).getTextContent());
            String t = line.toString().trim();
            if (!t.isEmpty()) sb.append(t).append("\n\n");
            NodeList blips = p.getElementsByTagNameNS("*", "blip");
            for (int j = 0; j < blips.getLength(); j++) {
                Element blip = (Element) blips.item(j);
                String embed = blip.getAttributeNS(
                        "http://schemas.openxmlformats.org/officeDocument"
                        + "/2006/relationships", "embed");
                if (embed == null || embed.isEmpty())
                    embed = blip.getAttribute("r:embed");
                String path = relImages.get(embed);
                byte[] img = path != null ? entries.get(path) : null;
                if (img != null && img.length > 0) {
                    String id = "docx-" + (++imgSeq);
                    r.images.put(id, img);
                    sb.append("[[IMG:").append(id).append("]]\n\n");
                }
            }
        }
        r.text = normalizeParagraphs(sb.toString());
        if (r.text.trim().isEmpty() && r.images.isEmpty())
            throw new UnsupportedBookException("DOCX 解析不到文字內容");
        return r;
    }

    // ---------- MOBI / AZW3 ----------

    private static Result parseMobi(byte[] data) throws Exception {
        if (data.length < 78)
            throw new UnsupportedBookException("不是有效的 MOBI 檔案（檔案太小）");
        String type = new String(data, 60, 8, StandardCharsets.ISO_8859_1);
        if (!type.startsWith("BOOKMOBI") && !type.startsWith("TEXtREAd")
                && !type.contains("MOBI")) {
            // Some AZW3 files still carry BOOKMOBI; anything else is not MOBI.
            throw new UnsupportedBookException(
                    "不是有效的 MOBI/AZW3 檔案（缺少 BOOKMOBI 標記）");
        }
        int recordCount = u16(data, 76);
        if (recordCount <= 0 || 78 + recordCount * 8 > data.length)
            throw new UnsupportedBookException("MOBI 檔案結構損壞");
        int[] offsets = new int[recordCount + 1];
        for (int i = 0; i < recordCount; i++)
            offsets[i] = (int) u32(data, 78 + i * 8);
        offsets[recordCount] = data.length;

        byte[] rec0 = slice(data, offsets[0], offsets[1]);
        if (rec0.length < 16)
            throw new UnsupportedBookException("MOBI 檔案結構損壞");
        int compression = u16(rec0, 0);
        int textRecordCount = u16(rec0, 8);
        int encryption = u16(rec0, 12);
        if (encryption != 0)
            throw new UnsupportedBookException(
                    "這本 MOBI/AZW3 有 DRM 加密，無法開啟。\n\n"
                    + "請改用無加密的 EPUB/PDF 版本。");
        if (compression == 17480)
            throw new UnsupportedBookException(
                    "此 MOBI 使用 HUFF/CDIC 壓縮，目前尚未支援，無法開啟。\n\n"
                    + "請先用 Calibre 轉成 EPUB 或無壓縮/PalmDOC 壓縮的 MOBI 再開啟。");
        if (compression != 1 && compression != 2)
            throw new UnsupportedBookException(
                    "此 MOBI 壓縮格式（" + compression + "）尚未支援");

        // MOBI header fields (offsets relative to record 0).
        int encoding = 1252;
        int firstImageIndex = -1;
        int extraDataFlags = 0;
        String title = "";
        if (rec0.length >= 20 && "MOBI".equals(
                new String(rec0, 16, 4, StandardCharsets.ISO_8859_1))) {
            int headerLen = (int) u32(rec0, 20);
            if (rec0.length >= 32) encoding = (int) u32(rec0, 28);
            if (rec0.length >= 0x70) firstImageIndex = (int) u32(rec0, 0x6C);
            if (headerLen >= 0xE4 && rec0.length >= 0xF4)
                extraDataFlags = u16(rec0, 0xF2);
            if (rec0.length >= 0x5C) {
                int nameOff = (int) u32(rec0, 0x54);
                int nameLen = (int) u32(rec0, 0x58);
                if (nameOff > 0 && nameLen > 0
                        && nameOff + nameLen <= rec0.length) {
                    title = new String(rec0, nameOff, nameLen,
                            encoding == 65001 ? StandardCharsets.UTF_8
                                    : Charset.forName("windows-1252")).trim();
                }
            }
        }
        Charset textCharset = encoding == 65001
                ? StandardCharsets.UTF_8 : Charset.forName("windows-1252");

        // Decompress text records 1..textRecordCount.
        ByteArrayOutputStream htmlBytes = new ByteArrayOutputStream();
        int lastText = Math.min(textRecordCount, recordCount - 1);
        for (int i = 1; i <= lastText; i++) {
            byte[] rec = slice(data, offsets[i], offsets[i + 1]);
            rec = stripMobiExtraData(rec, extraDataFlags);
            byte[] plain = compression == 1 ? rec : palmdocDecompress(rec);
            htmlBytes.write(plain);
        }
        String html = new String(htmlBytes.toByteArray(), textCharset);
        if (html.trim().isEmpty())
            throw new UnsupportedBookException("MOBI 解析不到文字內容");

        Result r = new Result();
        r.title = title;
        // Images: records from firstImageIndex that look like images.
        // HTML references them with recindex="00001" (1-based).
        if (firstImageIndex > 0 && firstImageIndex < recordCount) {
            for (int i = firstImageIndex; i < recordCount; i++) {
                byte[] rec = slice(data, offsets[i], offsets[i + 1]);
                if (looksLikeImage(rec)) {
                    int idx = i - firstImageIndex + 1;
                    r.images.put("mobi-" + idx, rec);
                }
            }
        }
        // Turn <img recindex="n"> into our marker before tag stripping.
        Matcher im = Pattern.compile(
                "(?i)<img[^>]*recindex\\s*=\\s*\"?0*(\\d+)\"?[^>]*>")
                .matcher(html);
        StringBuffer buf = new StringBuffer();
        while (im.find()) {
            String id = "mobi-" + Integer.parseInt(im.group(1));
            String replacement = r.images.containsKey(id)
                    ? "\n[[IMG:" + id + "]]\n" : "\n[圖片]\n";
            im.appendReplacement(buf, Matcher.quoteReplacement(replacement));
        }
        im.appendTail(buf);
        String text = EpubParser.htmlToText(buf.toString());
        StringBuilder sb = new StringBuilder();
        if (!title.isEmpty()) sb.append(title).append("\n\n");
        sb.append(text);
        r.text = normalizeParagraphs(sb.toString());
        if (r.text.trim().isEmpty())
            throw new UnsupportedBookException("MOBI 解析不到文字內容");
        return r;
    }

    private static boolean looksLikeImage(byte[] b) {
        if (b.length < 4) return false;
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return true; // JPEG
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N') return true;
        if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return true;
        if (b[0] == 'B' && b[1] == 'M') return true; // BMP
        return b.length > 12 && b[0] == 'R' && b[1] == 'I'
                && b[8] == 'W' && b[9] == 'E'; // WebP
    }

    /** Remove MOBI trailing extra-data entries from a text record. */
    static byte[] stripMobiExtraData(byte[] rec, int extraDataFlags) {
        int end = rec.length;
        int flags = extraDataFlags >> 1;
        while (flags != 0) {
            if ((flags & 1) != 0) {
                // Variable-length integer stored at the very end,
                // 7 bits per byte, high bit marks the last byte.
                int size = 0;
                int pos = end - 1;
                int shift = 0;
                while (pos >= 0) {
                    int b = rec[pos] & 0xFF;
                    size |= (b & 0x7F) << shift;
                    shift += 7;
                    pos--;
                    if ((b & 0x80) != 0) break;
                }
                end -= size;
                if (end < 0) return new byte[0];
            }
            flags >>= 1;
        }
        if ((extraDataFlags & 1) != 0 && end > 0) {
            end -= (rec[end - 1] & 0x03) + 1; // multibyte overlap bytes
            if (end < 0) end = 0;
        }
        return Arrays.copyOf(rec, end);
    }

    /** PalmDOC LZ77 decompression. */
    static byte[] palmdocDecompress(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 2);
        int i = 0;
        while (i < in.length) {
            int c = in[i++] & 0xFF;
            if (c == 0) {
                out.write(0);
            } else if (c >= 1 && c <= 8) {
                for (int j = 0; j < c && i < in.length; j++)
                    out.write(in[i++]);
            } else if (c <= 0x7F) {
                out.write(c);
            } else if (c <= 0xBF) {
                if (i >= in.length) break;
                int c2 = in[i++] & 0xFF;
                int distance = ((c << 8) | c2) >> 3 & 0x7FF;
                int length = (c2 & 0x07) + 3;
                if (distance == 0) continue;
                // Copy from already-output bytes; may overlap itself.
                for (int j = 0; j < length; j++) {
                    byte[] cur = out.toByteArray();
                    int idx = cur.length - distance;
                    if (idx < 0 || idx >= cur.length) break;
                    out.write(cur[idx]);
                }
            } else {
                out.write(' ');
                out.write(c ^ 0x80);
            }
        }
        return out.toByteArray();
    }

    // ---------- helpers ----------

    static Map<String, byte[]> unzip(byte[] data) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new ByteArrayInputStream(data)));
        ZipEntry e;
        byte[] buf = new byte[16384];
        while ((e = zis.getNextEntry()) != null) {
            if (e.isDirectory()) continue;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            int n;
            while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
            entries.put(EpubParser.normalize(e.getName()), bos.toByteArray());
        }
        zis.close();
        return entries;
    }

    private static void appendImageMarker(StringBuilder sb, Result r, String id) {
        if (r.images.containsKey(id))
            sb.append("[[IMG:").append(id).append("]]\n\n");
        else
            sb.append("[圖片]\n\n");
    }

    static String sanitizeId(String id) {
        return id == null ? "" : id.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    static byte[] base64Decode(String s) {
        String clean = s.replaceAll("\\s+", "");
        // java.util.Base64 exists on Android API 26+ and desktop JVM;
        // minSdk is 24, so fall back to a tiny decoder when needed.
        try {
            return java.util.Base64.getDecoder().decode(clean);
        } catch (Throwable t) {
            return base64DecodeManual(clean);
        }
    }

    private static byte[] base64DecodeManual(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                + "abcdefghijklmnopqrstuvwxyz0123456789+/";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int v = alphabet.indexOf(c);
            if (v < 0) continue;
            buffer = (buffer << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static byte[] slice(byte[] data, int from, int to) {
        from = Math.max(0, Math.min(from, data.length));
        to = Math.max(from, Math.min(to, data.length));
        return Arrays.copyOfRange(data, from, to);
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }
}

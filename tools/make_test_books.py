import zipfile, pathlib
out = pathlib.Path(__file__).parent.parent / "tests"
out.mkdir(exist_ok=True)
epub = out / "test-book.epub"
with zipfile.ZipFile(epub, "w") as z:
    z.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
    z.writestr("META-INF/container.xml", '''<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>''')
    z.writestr("OEBPS/content.opf", '''<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">test-1</dc:identifier>
<dc:title>西瓜測試書</dc:title><dc:language>zh-TW</dc:language></metadata>
<manifest>
<item id="c1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
<item id="c2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
</manifest>
<spine><itemref idref="c1"/><itemref idref="c2"/></spine>
</package>''')
    z.writestr("OEBPS/ch1.xhtml", '''<html xmlns="http://www.w3.org/1999/xhtml"><head><title>第一章</title></head>
<body><h1>第一章 直排測試</h1>
<p>這是一本用來測試直排的書。電子墨水閱讀器適合長時間閱讀，字體大小可以調整，冷光與暖光也可以調整。</p>
<p>第二段：標點符號測試，。！？「引號」與 &amp; 符號。</p></body></html>''')
    z.writestr("OEBPS/ch2.xhtml", '''<html xmlns="http://www.w3.org/1999/xhtml"><head><title>第二章</title></head>
<body><h1>第二章</h1><p>音量鍵可以翻頁，閱讀進度可以透過雲端資料夾同步。</p>
<p><img src="x.png" alt="圖"/></p></body></html>''')
print("epub", epub, epub.stat().st_size)

# Minimal 2-page PDF with a text layer (latin; CJK needs an embedded font)
def page(text):
    stream = f"BT /F1 24 Tf 72 720 Td ({text}) Tj ET".encode()
    return stream
objs = []
objs.append(b"<< /Type /Catalog /Pages 2 0 R >>")
objs.append(b"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>")
for i, txt in enumerate(["Watermelon Reader PDF reflow test page one.",
                          "Second page: volume keys turn pages."]):
    s = page(txt)
    objs.append(b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                b"/Contents %d 0 R /Resources << /Font << /F1 7 0 R >> >> >>" % (5 + i))
for txt in ["Watermelon Reader PDF reflow test page one.",
            "Second page: volume keys turn pages."]:
    s = page(txt)
    objs.append(b"<< /Length %d >>\nstream\n%s\nendstream" % (len(s), s))
objs.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
pdf = bytearray(b"%PDF-1.4\n")
offsets = []
for i, o in enumerate(objs, 1):
    offsets.append(len(pdf))
    pdf += b"%d 0 obj\n%s\nendobj\n" % (i, o)
xref = len(pdf)
pdf += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
for off in offsets:
    pdf += b"%010d 00000 n \n" % off
pdf += b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, xref)
p = out / "test-book.pdf"
p.write_bytes(pdf)
print("pdf", p, len(pdf))

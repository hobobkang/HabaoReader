#!/usr/bin/env python3
"""Generate v1.7 format test fixtures into tests/fixtures/.

Covers TXT (Big5/UTF-8/UTF-16/GB18030), HTML, Markdown, RTF, FB2,
DOCX, MOBI (PalmDOC-compressed + DRM + HUFF variants), AZW3-shaped
MOBI, and a comic CBZ/ZIP with subfolders and mixed image formats.
The .7z fixture is created by the Java test tool (commons-compress),
RAR cannot be created without a RAR archiver.
"""
import base64
import io
import os
import struct
import zipfile

from PIL import Image

OUT = os.path.join(os.path.dirname(__file__), "..", "tests", "fixtures")
os.makedirs(OUT, exist_ok=True)


def write(name, data):
    if isinstance(data, str):
        data = data.encode("utf-8")
    with open(os.path.join(OUT, name), "wb") as f:
        f.write(data)
    print("wrote", name, len(data))


def png_bytes(color=(200, 30, 30), size=(60, 80)):
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, "PNG")
    return buf.getvalue()


def image_bytes(fmt, color=(30, 30, 200), size=(60, 80)):
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, fmt)
    return buf.getvalue()


# ---------- TXT ----------
trad = "第一章 開始\n\n這是繁體中文測試，哈寶寶閱讀器支援 TXT。\n第二段：直排與字體大小都要能調整。\n"
write("test-big5.txt", trad.encode("big5"))
write("test-utf8.txt", trad.encode("utf-8"))
write("test-utf16.txt", b"\xff\xfe" + trad.encode("utf-16-le"))
simp = "第一章 开始\n\n这是简体中文测试，阅读器要能自动侦测编码。\n第二段：这里么为国书读写。\n"
write("test-gb18030.txt", simp.encode("gb18030"))

# ---------- HTML / MD / RTF ----------
html = ("<html><head><title>HTML 測試書</title>"
        "<meta charset=\"big5\"></head><body>"
        "<h1>第一章</h1><p>這是 HTML 段落。</p>"
        "<p>第二段有<b>粗體</b>與&amp;符號。</p></body></html>")
write("test.html", html.encode("big5"))
write("test.md", "# Markdown 標題\n\n這是 Markdown 段落，[連結文字](https://example.com)。\n\n## 第二節\n\n內容繼續。\n")
rtf_body = "這是 RTF 測試".encode("big5")
rtf_esc = "".join("\\'%02x" % b for b in rtf_body)
rtf = ("{\\rtf1\\ansi\\ansicpg950\\deff0"
       "{\\fonttbl{\\f0\\fnil SimSun;}}"
       "\\f0\\fs24 " + rtf_esc + "\\par "
       "Second paragraph \\u28204?\\u35430? done.\\par}")
write("test.rtf", rtf.encode("ascii"))

# ---------- FB2 ----------
fb2_img = base64.b64encode(png_bytes()).decode()
fb2 = f"""<?xml version="1.0" encoding="utf-8"?>
<FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"
             xmlns:l="http://www.w3.org/1999/xlink">
<description><title-info><book-title>FB2 測試書</book-title></title-info></description>
<body>
<section><title><p>第一章</p></title>
<p>這是 FB2 第一段。</p>
<image l:href="#cover.png"/>
<p>圖片之後的段落。</p>
</section>
</body>
<binary id="cover.png" content-type="image/png">{fb2_img}</binary>
</FictionBook>"""
write("test.fb2", fb2)

# ---------- DOCX ----------
document_xml = """<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
 xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
<w:body>
<w:p><w:r><w:t>DOCX 第一章</w:t></w:r></w:p>
<w:p><w:r><w:t>這是 DOCX 段落文字。</w:t></w:r></w:p>
<w:p><w:r><w:drawing><a:blip r:embed="rId5"/></w:drawing></w:r></w:p>
<w:p><w:r><w:t>圖片之後的段落。</w:t></w:r></w:p>
</w:body></w:document>"""
rels_xml = """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId5" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/image1.png"/>
</Relationships>"""
buf = io.BytesIO()
with zipfile.ZipFile(buf, "w") as z:
    z.writestr("[Content_Types].xml", "<Types/>")
    z.writestr("word/document.xml", document_xml)
    z.writestr("word/_rels/document.xml.rels", rels_xml)
    z.writestr("word/media/image1.png", png_bytes((30, 200, 30)))
write("test.docx", buf.getvalue())

# ---------- MOBI / AZW3 ----------

def palmdoc_compress(data: bytes) -> bytes:
    out = bytearray()
    i = 0
    while i < len(data):
        # Find longest match within previous 2047 bytes, length 3..10.
        best_len, best_dist = 0, 0
        start = max(0, i - 2047)
        for j in range(start, i):
            length = 0
            while (length < 10 and i + length < len(data)
                   and data[j + length] == data[i + length]):
                length += 1
            if length > best_len:
                best_len, best_dist = length, i - j
                if best_len == 10:
                    break
        if best_len >= 3:
            value = (best_dist << 3) | (best_len - 3)
            out.append(0x80 | (value >> 8))
            out.append(value & 0xFF)
            i += best_len
            continue
        c = data[i]
        if c == 0x20 and i + 1 < len(data) and 0x40 <= data[i + 1] <= 0x7F:
            out.append(data[i + 1] | 0x80)
            i += 2
            continue
        if 0x09 <= c <= 0x7F:
            out.append(c)
            i += 1
            continue
        # Literal run of up to 8 bytes needing escaping.
        run = bytearray()
        while (i < len(data) and len(run) < 8
               and not (0x09 <= data[i] <= 0x7F)):
            run.append(data[i])
            i += 1
        out.append(len(run))
        out.extend(run)
    return bytes(out)


def make_mobi(title, html, compression=2, encryption=0, image=None):
    html_bytes = html.encode("utf-8")
    chunks = [html_bytes[i:i + 4096]
              for i in range(0, len(html_bytes), 4096)] or [b""]
    if compression == 2:
        text_records = [palmdoc_compress(c) for c in chunks]
    else:
        text_records = chunks
    first_image = 1 + len(text_records) if image else 0xFFFFFFFF
    # Record 0: PalmDOC header + MOBI header + full name.
    name = title.encode("utf-8")
    header_len = 264
    rec0 = bytearray(16 + header_len + len(name))
    struct.pack_into(">H", rec0, 0, compression)
    struct.pack_into(">I", rec0, 4, len(html_bytes))
    struct.pack_into(">H", rec0, 8, len(text_records))
    struct.pack_into(">H", rec0, 10, 4096)
    struct.pack_into(">H", rec0, 12, encryption)
    rec0[16:20] = b"MOBI"
    struct.pack_into(">I", rec0, 20, header_len)
    struct.pack_into(">I", rec0, 24, 2)        # MOBI type: book
    struct.pack_into(">I", rec0, 28, 65001)    # UTF-8
    struct.pack_into(">I", rec0, 0x54, 16 + header_len)  # full name offset
    struct.pack_into(">I", rec0, 0x58, len(name))        # full name length
    struct.pack_into(">I", rec0, 0x6C, first_image)      # first image index
    struct.pack_into(">H", rec0, 0xF2, 0)      # extra data flags
    rec0[16 + header_len:] = name

    records = [bytes(rec0)] + text_records
    if image:
        records.append(image)
    # PalmDB header.
    header = bytearray(78)
    db_name = title.encode("utf-8")[:31]
    header[0:len(db_name)] = db_name
    header[60:68] = b"BOOKMOBI"
    struct.pack_into(">H", header, 76, len(records))
    offset = 78 + len(records) * 8 + 2
    info = bytearray()
    for idx, rec in enumerate(records):
        info += struct.pack(">I", offset) + bytes([0]) + idx.to_bytes(3, "big")
        offset += len(rec)
    return bytes(header) + bytes(info) + b"\x00\x00" + b"".join(records)


mobi_html = ("<html><body><h1>第一章</h1>"
             "<p>這是 MOBI 測試內容，PalmDOC 壓縮也要能正確解開，"
             "這是 MOBI 測試內容，重複文字幫助壓縮比對。</p>"
             "<p><img recindex=\"00001\"/></p>"
             "<p>圖片之後的 MOBI 段落。</p></body></html>")
write("test.mobi", make_mobi("MOBI 測試書", mobi_html,
                             image=image_bytes("JPEG")))
write("test.azw3", make_mobi("AZW3 測試書",
                             "<html><body><p>這是 AZW3 內文測試。</p></body></html>"))
write("test-drm.mobi", make_mobi("DRM 書", mobi_html, encryption=2))
write("test-huff.mobi", make_mobi("HUFF 書", mobi_html, compression=17480))

# ---------- Comic CBZ / ZIP ----------
buf = io.BytesIO()
with zipfile.ZipFile(buf, "w") as z:
    z.writestr("__MACOSX/._page1.jpg", b"junk")
    z.writestr("ch1/.DS_Store", b"junk")
    z.writestr("ch1/Thumbs.db", b"junk")
    # Deliberately unordered; natural sort must give 1,2,10 then ch2.
    z.writestr("ch1/page10.png", image_bytes("PNG", (10, 10, 10)))
    z.writestr("ch1/page2.jpg", image_bytes("JPEG", (20, 20, 20)))
    z.writestr("ch1/page1.jpg", image_bytes("JPEG", (30, 30, 30)))
    z.writestr("ch2/page1.gif", image_bytes("GIF", (40, 40, 40)))
    z.writestr("ch2/page2.webp", image_bytes("WEBP", (50, 50, 50)))
    z.writestr("ch2/page3.bmp", image_bytes("BMP", (60, 60, 60)))
    z.writestr("ch2/page4.tiff", image_bytes("TIFF", (70, 70, 70)))
write("test-comic.cbz", buf.getvalue())
write("test-comic.zip", buf.getvalue())

# ZIP containing an ebook instead of images.
buf = io.BytesIO()
with zipfile.ZipFile(buf, "w") as z:
    z.writestr("inner-book.epub", b"PK\x03\x04 fake")
write("test-inner-book.zip", buf.getvalue())

print("done ->", os.path.abspath(OUT))

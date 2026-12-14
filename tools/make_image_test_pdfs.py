#!/usr/bin/env python3
"""Generate synthetic PDFs with figures for v1.3 image-reflow verification.

Horizontal book (2 pages): paragraph, figure, caption, paragraph; plus a
full-page scan background, a tiny decoration and a logo repeated on page 2
(same XObject, so the duplicate filter must drop the second copy).
Vertical book (1 page): right columns, figure, left columns.
Text uses the same Type0 Identity-H + ToUnicode trick as make_test_pdfs.py.
Images are raw FlateDecode RGB XObjects placed with cm + Do.
"""
import pathlib, random, zlib

OUT = pathlib.Path(__file__).parent.parent / "tests"

def image_obj(w, h, rgb):
    raw = bytes(rgb) * (w * h)
    comp = zlib.compress(raw)
    return (f"<< /Type /XObject /Subtype /Image /Width {w} /Height {h} "
            f"/ColorSpace /DeviceRGB /BitsPerComponent 8 "
            f"/Filter /FlateDecode /Length {len(comp)} >>\nstream\n").encode() \
        + comp + b"\nendstream"

def build_pdf(pages, page_w, page_h, images):
    """pages: list of dicts {glyphs:[(char,x,ytop)], draws:[(img_name,x,ytop,w,h)]}
    images: dict name -> (w,h,rgb)"""
    chars = sorted({c for page in pages for c, _, _ in page["glyphs"]})
    touni = ["/CIDInit /ProcSet findresource begin", "12 dict begin", "begincmap",
             "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def",
             "/CMapName /Adobe-Identity-UCS def", "/CMapType 2 def",
             "1 begincodespacerange", "<0000> <FFFF>", "endcodespacerange"]
    for i in range(0, len(chars), 100):
        chunk = chars[i:i + 100]
        touni.append(f"{len(chunk)} beginbfchar")
        for c in chunk:
            touni.append(f"<{ord(c):04X}> <{ord(c):04X}>")
        touni.append("endbfchar")
    touni += ["endcmap", "CMapName currentdict /CMap defineresource pop", "end", "end"]
    touni_b = "\n".join(touni).encode()

    # Object layout: 1 catalog, 2 pages, 3 font, 4 descendant, 5 descriptor,
    # 6 tounicode, 7.. images, then page/content pairs.
    img_names = sorted(images)
    img_id = {name: 7 + i for i, name in enumerate(img_names)}
    first_page_id = 7 + len(img_names)
    kids = " ".join(f"{first_page_id + i * 2} 0 R" for i in range(len(pages)))
    objs = []
    objs.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    objs.append(f"<< /Type /Pages /Kids [{kids}] /Count {len(pages)} >>".encode())
    objs.append(b"<< /Type /Font /Subtype /Type0 /BaseFont /TestCJK "
                b"/Encoding /Identity-H /DescendantFonts [4 0 R] /ToUnicode 6 0 R >>")
    widths = " ".join(f"{ord(c)} [{550 if ord(c) < 128 else 1000}]" for c in chars)
    objs.append(("<< /Type /Font /Subtype /CIDFontType2 /BaseFont /TestCJK "
                "/CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> "
                f"/FontDescriptor 5 0 R /DW 1000 /W [{widths}] >>").encode())
    objs.append(b"<< /Type /FontDescriptor /FontName /TestCJK /Flags 4 "
                b"/FontBBox [0 -200 1000 900] /Ascent 800 /Descent -200 "
                b"/CapHeight 700 /StemV 80 >>")
    objs.append(b"<< /Length %d >>\nstream\n%s\nendstream" % (len(touni_b), touni_b))
    for name in img_names:
        w, h, rgb = images[name]
        objs.append(image_obj(w, h, rgb))
    xobject_res = " ".join(f"/{name} {img_id[name]} 0 R" for name in img_names)
    for i, page in enumerate(pages):
        content_id = first_page_id + i * 2 + 1
        objs.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {page_w} {page_h}] "
            f"/Contents {content_id} 0 R /Resources << /Font << /F1 3 0 R >> "
            f"/XObject << {xobject_res} >> >> >>".encode())
        lines = []
        for name, x, ytop, w, h in page["draws"]:
            y = page_h - ytop - h
            lines.append(f"q {w} 0 0 {h} {x} {y} cm /{name} Do Q")
        glyphs = list(page["glyphs"])
        random.Random(99 + i).shuffle(glyphs)
        for c, x, ytop in glyphs:
            y = page_h - ytop
            lines.append(f"BT /F1 10 Tf 1 0 0 1 {x:.1f} {y:.1f} Tm <{ord(c):04X}> Tj ET")
        stream = "\n".join(lines).encode()
        objs.append(b"<< /Length %d >>\nstream\n%s\nendstream" % (len(stream), stream))

    pdf = bytearray(b"%PDF-1.5\n")
    offsets = []
    for i, o in enumerate(objs, 1):
        offsets.append(len(pdf))
        pdf += b"%d 0 obj\n%s\nendobj\n" % (i, o)
    xref = len(pdf)
    pdf += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    for off in offsets:
        pdf += b"%010d 00000 n \n" % off
    pdf += (b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n"
            % (len(objs) + 1, xref))
    return bytes(pdf)

def row(gs, left, y, text):
    x = left
    for c in text:
        w = 10 if ord(c) > 0x2E80 else 5.5
        if c != " ":
            gs.append((c, x, y))
        x += 5 if c == " " else w

def column(gs, x, top, text):
    for i, c in enumerate(text):
        gs.append((c, x, top + i * 11.7))

# Horizontal: para / figure / caption / para + scan bg + tiny + logo x2 pages
h1 = {"glyphs": [], "draws": [
    ("Scan", 0, 0, 595, 842),
    ("Fig", 150, 150, 300, 160),
    ("Dot", 72, 60, 10, 10),
    ("Logo", 480, 40, 60, 40),
]}
row(h1["glyphs"], 72, 100, "第一段文字在圖片之前出現繼續寫下去")
row(h1["glyphs"], 72, 116, "第一段的第二行把句子說完然後結束。")
row(h1["glyphs"], 72, 340, "圖一 這是圖片說明文字")
row(h1["glyphs"], 92, 380, "第二段在圖片之後開始繼續寫下去")
row(h1["glyphs"], 72, 396, "第二段的第二行把句子說完然後結束。")
h2 = {"glyphs": [], "draws": [("Logo", 480, 40, 60, 40)]}
row(h2["glyphs"], 72, 100, "第二頁的文字內容繼續寫下去直到結束。")
h_images = {
    "Scan": (170, 240, (240, 240, 240)),
    "Fig": (90, 48, (200, 60, 60)),
    "Dot": (3, 3, (0, 0, 0)),
    "Logo": (18, 12, (60, 60, 200)),
}
(OUT / "test-horizontal-images.pdf").write_bytes(
    build_pdf([h1, h2], 595, 842, h_images))

# Vertical: right columns / figure / left columns
v1 = {"glyphs": [], "draws": [("Fig", 210, 180, 90, 200)]}
column(v1["glyphs"], 352, 136, "右邊第一欄的文字內容繼續寫下去直到欄位底部")
column(v1["glyphs"], 332, 136, "右邊第二欄接著繼續把句子說完然後結束。")
column(v1["glyphs"], 172, 159, "左邊段落縮排開始這一欄寫滿到接近底部位置")
column(v1["glyphs"], 152, 136, "左邊段落結束。")
(OUT / "test-vertical-images.pdf").write_bytes(
    build_pdf([v1], 420, 595, {"Fig": (27, 60, (60, 180, 60))}))

print("wrote", OUT / "test-horizontal-images.pdf",
      OUT / "test-vertical-images.pdf")

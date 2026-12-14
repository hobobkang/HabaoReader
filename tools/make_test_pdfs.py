#!/usr/bin/env python3
"""Generate synthetic vertical/horizontal Chinese test PDFs.

Raw PDF with a Type0 Identity-H font and a ToUnicode CMap (glyph code =
Unicode code point), each glyph placed individually with Tm, content-stream
order deliberately scrambled. This mimics OCR-produced books (e.g. ABBYY)
where glyphs are placed one by one. No embedded font file: text extraction
works via ToUnicode, rendering may substitute a font.
"""
import pathlib, random

OUT = pathlib.Path(__file__).parent.parent / "tests"

def build_pdf(pages, page_w, page_h):
    """pages: list of list of (char, x, y_from_top)"""
    chars = sorted({c for page in pages for c, _, _ in page})
    touni = ["/CIDInit /ProcSet findresource begin",
             "12 dict begin", "begincmap",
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

    objs = []
    # 1 catalog, 2 pages, 3 font Type0, 4 descendant, 5 descriptor, 6 tounicode
    kids = " ".join(f"{7 + i * 2} 0 R" for i in range(len(pages)))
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
    for i, glyphs in enumerate(pages):
        content_id = 8 + i * 2
        objs.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {page_w} {page_h}] "
            f"/Contents {content_id} 0 R /Resources << /Font << /F1 3 0 R >> >> >>".encode())
        lines = []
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

def vertical_pages():
    pages = []
    for num in range(1, 5):
        gs = []
        # running header (horizontal row at top)
        for i, c in enumerate("測試書的書名頁首"):
            gs.append((c, 280 + i * 10, 50))
        def column(x, top, text):
            for i, c in enumerate(text):
                gs.append((c, x, top + i * 11.7))
        column(352, 136, "第一段的第一欄文字內容繼續寫下去直到欄位底部為止啊")
        column(332, 136, "第一段的第二欄接著上一欄繼續把句子說完然後結束。")
        column(312, 159, "第二段縮排開始這一欄的內容也寫滿到接近底部的位置")
        column(292, 136, "第二段結束。")
        for i, c in enumerate(str(num)):
            gs.append((c, 380 + i * 6, 566))
        random.Random(42 + num).shuffle(gs)  # scramble content-stream order
        pages.append(gs)
    return pages

def horizontal_pages():
    gs = []
    def row(left, y, text):
        x = left
        for c in text:
            w = 10 if ord(c) > 0x2E80 else 5.5
            if c != " ":
                gs.append((c, x, y))
            x += 5 if c == " " else w
    row(72, 100, "這是橫式排版的第一行文字內容繼續寫下去")
    row(72, 116, "第二行接著上一行把句子說完然後結束。")
    row(92, 148, "新段落縮排開始，包含 English words 測試")
    row(72, 164, "這一行繼續補充說明內容讓段落更完整一點。")
    random.Random(7).shuffle(gs)
    return [gs]

(OUT / "test-vertical.pdf").write_bytes(build_pdf(vertical_pages(), 420, 595))
(OUT / "test-horizontal.pdf").write_bytes(build_pdf(horizontal_pages(), 595, 842))
print("wrote", OUT / "test-vertical.pdf", OUT / "test-horizontal.pdf")

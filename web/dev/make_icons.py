"""Render the PNG app icons (no dependencies). Run: python3 web/dev/make_icons.py"""
import math, struct, zlib, pathlib

OUT = pathlib.Path(__file__).resolve().parent.parent / "icons"

def lerp(a, b, t): return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))

def render(n):
    c1, c2, dark, white = (0x4f, 0x8c, 0xff), (0x8b, 0x5c, 0xf6), (0x0e, 0x11, 0x16), (255, 255, 255)
    s = n / 512.0
    rows = []
    for y in range(n):
        row = bytearray([0])
        for x in range(n):
            X, Y = x / s, y / s
            px = lerp(c1, c2, (X + Y) / 1024)
            # remote body: rounded rect 186..326 x 96..416, r=54
            cx = min(max(X, 186 + 54), 326 - 54); cy = min(max(Y, 96 + 54), 416 - 54)
            if (X - cx) ** 2 + (Y - cy) ** 2 <= 54 ** 2:
                px = lerp(px, dark, 0.9)
            for (bx, by, r, a) in ((256, 190, 40, 1.0), (256, 300, 14, .8), (256, 350, 14, .8)):
                if (X - bx) ** 2 + (Y - by) ** 2 <= r * r:
                    px = lerp(px, white, a)
            row += bytes(px)
        rows.append(bytes(row))
    raw = b"".join(rows)
    def chunk(t, d): return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", n, n, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")

for name, n in (("apple-touch-icon.png", 180), ("icon-192.png", 192), ("icon-512.png", 512)):
    (OUT / name).write_bytes(render(n))
    print("wrote", OUT / name)

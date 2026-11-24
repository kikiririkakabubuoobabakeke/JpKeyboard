"""フォントの文字の対応表（cmap）を英字の範囲だけにした TTF を作る（グリフはそのまま）。

Android は字ごとに、並べたフォントの先頭から「その字を持っているもの」を使う。英字用と日本語用で別のフォントを
選べるようにするため、英字用のフォントは英字しか持っていないことにする（かな・漢字は次の日本語用フォントへ回る）。
fontTools は使わず、cmap 表だけを書き換える。M+ FONTS は SIL Open Font License 1.1（予約フォント名なし）で、改変してよい。

    python3 -I tools/fonts/latin_only.py 元.ttf 出力.ttf
"""
import struct
import sys

# 英字として扱う範囲：ASCII の印字可能文字、Latin-1 補助、ラテン文字拡張 A・B
RANGES = [(0x20, 0x7E), (0xA0, 0x24F)]


def checksum(data):
    data += b"\0" * (-len(data) % 4)
    return sum(struct.unpack(f">{len(data) // 4}I", data)) & 0xFFFFFFFF


def read_cmap(cmap):
    """Unicode の対応（(3,10) 形式 12 か (3,1) 形式 4）を {字: グリフ番号} で返す"""
    n = struct.unpack_from(">H", cmap, 2)[0]
    subs = {}
    for i in range(n):
        plat, enc, off = struct.unpack_from(">HHI", cmap, 4 + 8 * i)
        subs[(plat, enc)] = off
    out = {}
    if (3, 10) in subs:
        off = subs[(3, 10)]
        assert struct.unpack_from(">H", cmap, off)[0] == 12
        groups = struct.unpack_from(">I", cmap, off + 12)[0]
        for g in range(groups):
            start, end, gid = struct.unpack_from(">III", cmap, off + 16 + 12 * g)
            for c in range(start, end + 1):
                out[c] = gid + (c - start)
        return out
    off = subs[(3, 1)]
    assert struct.unpack_from(">H", cmap, off)[0] == 4
    seg2 = struct.unpack_from(">H", cmap, off + 6)[0]
    seg = seg2 // 2
    ends = struct.unpack_from(f">{seg}H", cmap, off + 14)
    starts = struct.unpack_from(f">{seg}H", cmap, off + 16 + seg2)
    deltas = struct.unpack_from(f">{seg}h", cmap, off + 16 + 2 * seg2)
    ro_pos = off + 16 + 3 * seg2
    ros = struct.unpack_from(f">{seg}H", cmap, ro_pos)
    for i in range(seg):
        for c in range(starts[i], ends[i] + 1):
            if c == 0xFFFF:
                continue
            if ros[i] == 0:
                gid = (c + deltas[i]) & 0xFFFF
            else:
                p = ro_pos + 2 * i + ros[i] + 2 * (c - starts[i])
                gid = struct.unpack_from(">H", cmap, p)[0]
                if gid:
                    gid = (gid + deltas[i]) & 0xFFFF
            if gid:
                out[c] = gid
    return out


def format4(mapping):
    """{字: グリフ番号}（BMP の字だけ）から形式 4 の表を作る。字ごとに1区間（数百字なので十分小さい）"""
    codes = sorted(mapping)
    segs = [(c, c, mapping[c]) for c in codes] + [(0xFFFF, 0xFFFF, 0)]
    n = len(segs)
    ends = [e for _s, e, _g in segs]
    starts = [s for s, _e, _g in segs]
    deltas = [((g - s) & 0xFFFF) if s != 0xFFFF else 1 for s, _e, g in segs]
    search = 2 * (1 << (n.bit_length() - 1))
    body = struct.pack(">HHHH", 2 * n, search, (search // 2).bit_length() - 1, 2 * n - search)
    body += struct.pack(f">{n}H", *ends) + b"\0\0" + struct.pack(f">{n}H", *starts)
    body += struct.pack(f">{n}H", *deltas) + struct.pack(f">{n}H", *([0] * n))
    head = struct.pack(">HHH", 4, 6 + len(body), 0)
    return head + body


def main(src, dst):
    data = open(src, "rb").read()
    sfnt, num = struct.unpack_from(">IH", data, 0)
    tables = {}
    for i in range(num):
        tag, _cs, off, length = struct.unpack_from(">4sIII", data, 12 + 16 * i)
        tables[tag] = data[off:off + length]
    full = read_cmap(tables[b"cmap"])
    keep = {c: g for c, g in full.items() if any(a <= c <= b for a, b in RANGES)}
    sub = format4(keep)
    # (0,3) と (3,1) の2つの見出しから、同じ形式 4 の表を指す
    tables[b"cmap"] = struct.pack(">HH", 0, 2) + struct.pack(">HHI", 0, 3, 20) + struct.pack(">HHI", 3, 1, 20) + sub
    # head の checkSumAdjustment は最後に入れ直す
    head = bytearray(tables[b"head"])
    head[8:12] = b"\0\0\0\0"
    tables[b"head"] = bytes(head)
    tags = sorted(tables)
    n = len(tags)
    search = 16 * (1 << (n.bit_length() - 1))
    out = bytearray(struct.pack(">IHHHH", sfnt, n, search, (search // 16).bit_length() - 1, 16 * n - search))
    offset = 12 + 16 * n
    blobs = []
    for tag in tags:
        t = tables[tag]
        out += struct.pack(">4sIII", tag, checksum(t), offset, len(t))
        padded = t + b"\0" * (-len(t) % 4)
        blobs.append(padded)
        offset += len(padded)
    for b in blobs:
        out += b
    adj = (0xB1B0AFBA - checksum(bytes(out))) & 0xFFFFFFFF
    hpos = out.find(b"head", 12, 12 + 16 * n)
    hoff = struct.unpack_from(">I", out, hpos + 8)[0]
    out[hoff + 8:hoff + 12] = struct.pack(">I", adj)
    open(dst, "wb").write(out)
    print(f"{dst}: 字 {len(full)} → {len(keep)}")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])

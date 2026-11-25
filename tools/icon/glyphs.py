"""TTF から文字の輪郭を SVG のパスにする（TrueType の単純な字だけ。fontTools は使わない）"""
import struct, sys

class Font:
    def __init__(self, path):
        d = self.d = open(path, "rb").read()
        n = struct.unpack_from(">H", d, 4)[0]
        self.t = {}
        for i in range(n):
            tag, _c, off, ln = struct.unpack_from(">4sIII", d, 12 + 16 * i)
            self.t[tag.decode()] = (off, ln)
        ho = self.t["head"][0]
        self.upem = struct.unpack_from(">H", d, ho + 18)[0]
        self.loca_long = struct.unpack_from(">h", d, ho + 50)[0] == 1
        mo = self.t["maxp"][0]
        self.nglyphs = struct.unpack_from(">H", d, mo + 4)[0]
        hh = self.t["hhea"][0]
        self.nhm = struct.unpack_from(">H", d, hh + 34)[0]
        self.cmap = self._cmap()

    def _cmap(self):
        d = self.d; co = self.t["cmap"][0]
        n = struct.unpack_from(">H", d, co + 2)[0]
        subs = {}
        for i in range(n):
            p, e, off = struct.unpack_from(">HHI", d, co + 4 + 8 * i)
            subs[(p, e)] = co + off
        off = subs.get((3, 10)) or subs.get((3, 1))
        fmt = struct.unpack_from(">H", d, off)[0]
        out = {}
        if fmt == 12:
            g = struct.unpack_from(">I", d, off + 12)[0]
            for i in range(g):
                s, e, gid = struct.unpack_from(">III", d, off + 16 + 12 * i)
                for c in range(s, e + 1): out[c] = gid + c - s
        else:
            seg2 = struct.unpack_from(">H", d, off + 6)[0]; seg = seg2 // 2
            ends = struct.unpack_from(f">{seg}H", d, off + 14)
            starts = struct.unpack_from(f">{seg}H", d, off + 16 + seg2)
            deltas = struct.unpack_from(f">{seg}h", d, off + 16 + 2 * seg2)
            rp = off + 16 + 3 * seg2
            ros = struct.unpack_from(f">{seg}H", d, rp)
            for i in range(seg):
                for c in range(starts[i], ends[i] + 1):
                    if ros[i] == 0: g = (c + deltas[i]) & 0xFFFF
                    else:
                        g = struct.unpack_from(">H", d, rp + 2 * i + ros[i] + 2 * (c - starts[i]))[0]
                        if g: g = (g + deltas[i]) & 0xFFFF
                    out[c] = g
        return out

    def advance(self, gid):
        ho = self.t["hmtx"][0]
        i = min(gid, self.nhm - 1)
        return struct.unpack_from(">H", self.d, ho + 4 * i)[0]

    def contours(self, gid):
        d = self.d; lo = self.t["loca"][0]; go = self.t["glyf"][0]
        if self.loca_long:
            a, b = struct.unpack_from(">II", d, lo + 4 * gid)
        else:
            a, b = (x * 2 for x in struct.unpack_from(">HH", d, lo + 2 * gid))
        if a == b: return []
        p = go + a
        nc = struct.unpack_from(">h", d, p)[0]
        if nc < 0: raise ValueError("composite glyph")
        p += 10
        ends = struct.unpack_from(f">{nc}H", d, p); p += 2 * nc
        il = struct.unpack_from(">H", d, p)[0]; p += 2 + il
        npts = ends[-1] + 1
        flags = []
        while len(flags) < npts:
            f = d[p]; p += 1; flags.append(f)
            if f & 8:
                r = d[p]; p += 1; flags += [f] * r
        def coords(short, same):
            vals, v = [], 0
            nonlocal p
            for f in flags:
                if f & short:
                    dv = d[p]; p += 1
                    v += dv if f & same else -dv
                elif not f & same:
                    v += struct.unpack_from(">h", d, p)[0]; p += 2
                vals.append(v)
            return vals
        xs = coords(2, 16); ys = coords(4, 32)
        out, s = [], 0
        for e in ends:
            out.append([(xs[i], ys[i], bool(flags[i] & 1)) for i in range(s, e + 1)]); s = e + 1
        return out

def contour_path(pts, tx):
    """TrueType の輪郭（2次）を SVG のパスに。tx は座標の変換"""
    n = len(pts)
    # 始まりは曲線上の点。なければ、最初の2点の中点
    start = next((i for i in range(n) if pts[i][2]), None)
    if start is None:
        a, b = pts[0], pts[1]
        pts = [((a[0]+b[0])/2, (a[1]+b[1])/2, True)] + pts
        n += 1; start = 0
    seq = pts[start:] + pts[:start] + [pts[start]]
    x, y = tx(seq[0][0], seq[0][1])
    d = f"M{x:.2f},{y:.2f}"
    ctrl = None
    for q in seq[1:]:
        if q[2]:
            X, Y = tx(q[0], q[1])
            if ctrl: d += f" Q{ctrl[0]:.2f},{ctrl[1]:.2f} {X:.2f},{Y:.2f}"
            else: d += f" L{X:.2f},{Y:.2f}"
            ctrl = None
        else:
            c = tx(q[0], q[1])
            if ctrl:
                mid = ((ctrl[0]+c[0])/2, (ctrl[1]+c[1])/2)
                d += f" Q{ctrl[0]:.2f},{ctrl[1]:.2f} {mid[0]:.2f},{mid[1]:.2f}"
            ctrl = c
    return d + " Z"

def text_path(font, text, size):
    """文字列を、左下が (0,0)（y は下向き）のパスに。幅も返す"""
    k = size / font.upem
    x0, parts = 0.0, []
    for ch in text:
        g = font.cmap.get(ord(ch), 0)
        for c in font.contours(g):
            parts.append(contour_path(c, lambda x, y, x0=x0: (x0 + x * k, -y * k)))
        x0 += font.advance(g) * k
    return " ".join(parts), x0

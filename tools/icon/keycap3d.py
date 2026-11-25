"""簡単なキーキャップの 3D モデルを、1つのカメラで透視投影して線画にする。

モデル：上の面と底は角の丸い長方形（底のほうが少し大きい＝末広がり）。側面はその間をつなぐ斜めの面。
形は凸なので、投影した輪郭は「上の面の縁と底の縁を投影した点の凸包」になる。
線は (1) 外の輪郭（上の面の縁と重なる所は除く）と (2) 上の面の縁（平らな上面と斜めの側面の境目）。
文字は上の面の上に置いた 3D の点として、同じカメラで投影する。
"""
import math, os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from glyphs import Font

# ---- モデル（単位は任意。x 右、y 奥、z 上） ----
TOP_W, TOP_D, TOP_R = 2.40, 1.10, 0.20     # 上の面の幅・奥行き・角の丸み
BASE_W, BASE_D, BASE_R = 2.56, 1.26, 0.24  # 底（少し広い）
HEIGHT = 0.34                               # 高さ

# ---- カメラ ----
# FLIP=1 なら、同じ角度で向きを反対にした絵（上の面が右下を向き、上と左に厚みが見える）。
# 投影した形を中心で点対称に返し、文字は上の面の上で 180 度回して置く（返したあとで正立する）
# FLIP=h なら左右だけ返した絵（上の面が右上を向き、左と下に厚みが見える）。文字は上の面の上で左右を返して置く
FLIP = os.environ.get("FLIP") == "1"
FLIP_H = os.environ.get("FLIP") == "h"
AZ = math.radians(float(os.environ.get("AZ", 0)))    # 正面から右へ回る角度
EL = math.radians(float(os.environ.get("EL", 78)))    # 見下ろす角度
DIST = float(os.environ.get("DIST", 6.0))             # 遠いほど透視がゆるい

def v_sub(a, b): return (a[0]-b[0], a[1]-b[1], a[2]-b[2])
def v_dot(a, b): return a[0]*b[0] + a[1]*b[1] + a[2]*b[2]
def v_cross(a, b): return (a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0])
def v_norm(a):
    n = math.sqrt(v_dot(a, a)); return (a[0]/n, a[1]/n, a[2]/n)

# カメラを向きは変えずに右へずらす（前の縁を水平に保ったまま、右の側面が見える）
SHIFT = float(os.environ.get("SHIFT", 1.4))
target = (SHIFT, 0.0, HEIGHT * 0.5)
cam = (target[0] + DIST * math.sin(AZ) * math.cos(EL),
       target[1] - DIST * math.cos(AZ) * math.cos(EL),
       target[2] + DIST * math.sin(EL))
fwd = v_norm(v_sub(target, cam))
right = v_norm(v_cross(fwd, (0, 0, 1)))
up = v_cross(right, fwd)

def project(p):
    d = v_sub(p, cam)
    x, y, z = v_dot(d, right), v_dot(d, up), v_dot(d, fwd)
    if FLIP:
        return (-x / z, y / z)
    if FLIP_H:
        return (-x / z, -y / z)
    return (x / z, -y / z)          # 画面：x 右、y 下

def rounded_rect(w, d, r, z, per_corner=48, per_edge=24):
    """角の丸い長方形の縁（反時計回り）"""
    hw, hd = w / 2 - r, d / 2 - r
    pts = []
    corners = [(hw, hd, 0), (-hw, hd, 90), (-hw, -hd, 180), (hw, -hd, 270)]
    for i, (cx, cy, a0) in enumerate(corners):
        for k in range(per_corner + 1):
            a = math.radians(a0 + 90 * k / per_corner)
            pts.append((cx + r * math.cos(a), cy + r * math.sin(a), z))
        nx, ny, _ = corners[(i + 1) % 4]
        end = (cx + r * math.cos(math.radians(a0 + 90)), cy + r * math.sin(math.radians(a0 + 90)))
        start_next = (nx + r * math.cos(math.radians(a0 + 90)), ny + r * math.sin(math.radians(a0 + 90)))
        for k in range(1, per_edge):
            t = k / per_edge
            pts.append((end[0] + (start_next[0]-end[0]) * t, end[1] + (start_next[1]-end[1]) * t, z))
    return pts

top3 = rounded_rect(TOP_W, TOP_D, TOP_R, HEIGHT)
base3 = rounded_rect(BASE_W, BASE_D, BASE_R, 0.0)
top2 = [project(p) for p in top3]
base2 = [project(p) for p in base3]

def hull(points):
    pts = sorted(set(points))
    def cross(o, a, b): return (a[0]-o[0])*(b[1]-o[1]) - (a[1]-o[1])*(b[0]-o[0])
    lower, upper = [], []
    for p in pts:
        while len(lower) >= 2 and cross(lower[-2], lower[-1], p) <= 0: lower.pop()
        lower.append(p)
    for p in reversed(pts):
        while len(upper) >= 2 and cross(upper[-2], upper[-1], p) <= 0: upper.pop()
        upper.append(p)
    return lower[:-1] + upper[:-1]

outline = hull(top2 + base2)
base_set = set(base2)

# ---- 文字：上の面の上に置く ----
# 字は M+ 1 Code の Regular（アプリと同じファイル）。FONT で変えられる（同じフォルダの SemiBold など）
font = Font(os.environ.get("FONT", os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../app/src/main/res/font/mplus1code_regular.ttf")))
TEXT = "LiConve"
TEXT_W = TOP_W * float(os.environ.get("TEXT_SCALE", 0.72))   # 文字の幅（上の面の幅に対する割合）
k = TEXT_W / sum(font.advance(font.cmap[ord(c)]) for c in TEXT)   # フォントの単位 → モデルの単位
CAP = 730 * k                                                     # 大文字の高さ（だいたい）

def flatten(contour, steps=10):
    """TrueType の輪郭（2次）を折れ線に"""
    pts = contour
    n = len(pts)
    start = next((i for i in range(n) if pts[i][2]), None)
    if start is None:
        a, b = pts[0], pts[1]
        pts = [((a[0]+b[0])/2, (a[1]+b[1])/2, True)] + pts; start = 0
    seq = pts[start:] + pts[:start] + [pts[start]]
    out = [(seq[0][0], seq[0][1])]
    ctrl = None
    def quad(p0, c, p1):
        for s in range(1, steps + 1):
            t = s / steps
            out.append(((1-t)**2*p0[0] + 2*(1-t)*t*c[0] + t*t*p1[0], (1-t)**2*p0[1] + 2*(1-t)*t*c[1] + t*t*p1[1]))
    for q in seq[1:]:
        if q[2]:
            if ctrl: quad(out[-1], ctrl, (q[0], q[1]))
            else: out.append((q[0], q[1]))
            ctrl = None
        else:
            if ctrl:
                mid = ((ctrl[0]+q[0])/2, (ctrl[1]+q[1])/2)
                quad(out[-1], ctrl, mid)
            ctrl = (q[0], q[1])
    return out

text_polys = []
x0 = -TEXT_W / 2
for ch in TEXT:
    g = font.cmap[ord(ch)]
    for c in font.contours(g):
        poly = [(x0 + x * k, y * k - CAP / 2) for x, y in flatten(c)]
        # 文字の上は奥（+y）。上の面の高さに置いて投影する
        text_polys.append([project((-u, -v, HEIGHT) if FLIP else (-u, v, HEIGHT) if FLIP_H else (u, v, HEIGHT)) for u, v in poly])
    x0 += font.advance(g) * k

# ---- 画面に合わせる ----
xs = [p[0] for p in outline]; ys = [p[1] for p in outline]
bw, bh = max(xs) - min(xs), max(ys) - min(ys)
bcx, bcy = (min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2

# 外の輪郭：上の面の縁と重なる区間は描かない（裾と、上の面から裾へのつなぎだけ）
n = len(outline)
is_base = [p in base_set for p in outline]
draw = [is_base[i] or is_base[(i + 1) % n] for i in range(n)]
runs, cur = [], []
start = next(i for i in range(n) if not draw[i - 1] and draw[i])
for j in range(n):
    i = (start + j) % n
    if draw[i]:
        if not cur: cur = [outline[i]]
        cur.append(outline[(i + 1) % n])
    elif cur:
        runs.append(cur); cur = []
if cur: runs.append(cur)

def paths(canvas, fit_w):
    """canvas 四方の真ん中に、幅 fit_w で置いたときの (線のパス, 文字のパス)"""
    scale = fit_w / bw
    def S(p): return ((p[0] - bcx) * scale + canvas / 2, (p[1] - bcy) * scale + canvas / 2)
    def poly_d(pts, close):
        q = [S(p) for p in pts]
        return "M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in q) + (" Z" if close else "")
    lines = " ".join(poly_d(r, False) for r in runs) + " " + poly_d(top2, True)
    text = " ".join(poly_d(p, True) for p in text_polys)
    return lines, text

COLOR = "#3D3D3D"
SIZE = 512
SW = float(os.environ.get("SW", 5))
lines, text = paths(SIZE, SIZE - 2 * 64)
svg = f'''<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {SIZE} {SIZE}" width="{SIZE}" height="{SIZE}">
  <path d="{lines}" fill="none" stroke="{COLOR}" stroke-width="{SW}" stroke-linejoin="round" stroke-linecap="round"/>
  <path fill="{COLOR}" d="{text}"/>
</svg>
'''
open(sys.argv[1], "w").write(svg)

# アプリのアイコン（アダプティブアイコンの前景）。108dp の中で、見える丸（直径 66dp）に収まる幅にする
if len(sys.argv) > 2:
    VSIZE = 108
    fit = 66 * math.cos(math.atan2(bh, bw)) * 0.94
    vlines, vtext = paths(VSIZE, fit)
    vsw = float(os.environ.get("VSW", 1.1))
    xml = f'''<?xml version="1.0" encoding="utf-8"?>
<!-- アプリのアイコンの前景。tools/icon/keycap3d.py で作る（手で直さない） -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <path android:pathData="{vlines}" android:strokeColor="{COLOR}" android:strokeWidth="{vsw}"
        android:strokeLineJoin="round" android:strokeLineCap="round" android:fillColor="#00000000" />
    <path android:pathData="{vtext}" android:fillColor="{COLOR}" />
</vector>
'''
    open(sys.argv[2], "w").write(xml)
# 設定画面の見出しに置く絵（余白なしで切り詰めたもの。高さ 36dp）
if len(sys.argv) > 3:
    H = 36.0
    pad = 1.2
    sc = (H - 2 * pad) / bh
    LW = bw * sc + 2 * pad
    def L(p): return ((p[0] - min(xs)) * sc + pad, (p[1] - min(ys)) * sc + pad)
    def ld(pts, close):
        q = [L(p) for p in pts]
        return "M" + " L".join(f"{x:.2f},{y:.2f}" for x, y in q) + (" Z" if close else "")
    llines = " ".join(ld(r, False) for r in runs) + " " + ld(top2, True)
    ltext = " ".join(ld(t, True) for t in text_polys)
    xml = f'''<?xml version="1.0" encoding="utf-8"?>
<!-- 設定画面の見出しの絵。tools/icon/keycap3d.py で作る（手で直さない）。色は見出しの文字の色で塗り直す -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{LW:.1f}dp" android:height="{H:.0f}dp" android:viewportWidth="{LW:.2f}" android:viewportHeight="{H:.0f}">
    <path android:pathData="{llines}" android:strokeColor="#FF3D3D3D" android:strokeWidth="0.75"
        android:strokeLineJoin="round" android:strokeLineCap="round" android:fillColor="#00000000" />
    <path android:pathData="{ltext}" android:fillColor="#FF3D3D3D" />
</vector>
'''
    open(sys.argv[3], "w").write(xml)
print("ok", len(outline), len(text_polys))

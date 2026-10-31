#!/usr/bin/env python3
"""azooKey の辞書を、変換の中核（core/src/dict.cpp）が読む1つのファイルにまとめる。

辞書は https://github.com/ensan-hcl/azooKey_dictionary_storage （Apache-2.0）の Dictionary フォルダ。

    git clone --depth 1 https://github.com/ensan-hcl/azooKey_dictionary_storage
    python tools/pack_dictionary.py azooKey_dictionary_storage/Dictionary models/azookey-dict.jpdict

Android では数千個の小さいファイルを assets から書き出すと遅いので、1つにまとめる。
予測変換用のデータ（p/）は使わないので入れない。

形式：「JPDICT1\\0」、ファイル数(u32)、[名前の長さ(u16)、名前(UTF-8)、位置(u64)、大きさ(u64)]…、中身（8バイト境界）。数値はリトルエンディアン。
"""
import struct
import sys
from pathlib import Path


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    src, dest = Path(sys.argv[1]), Path(sys.argv[2])
    paths = [src / "mm.binary"]
    paths += sorted((src / "cb").glob("*.binary"))
    paths += sorted(p for p in (src / "louds").iterdir() if p.suffix in (".louds", ".loudschars2", ".loudstxt3", ".chid"))
    names = [p.relative_to(src).as_posix().encode("utf-8") for p in paths]

    header_size = 12 + sum(2 + len(n) + 16 for n in names)
    offset = (header_size + 7) // 8 * 8
    index = bytearray(b"JPDICT1\0" + struct.pack("<I", len(paths)))
    blobs = []
    for path, name in zip(paths, names):
        data = path.read_bytes()
        index += struct.pack("<H", len(name)) + name + struct.pack("<QQ", offset, len(data))
        blobs.append((offset, data))
        offset = (offset + len(data) + 7) // 8 * 8

    dest.parent.mkdir(parents=True, exist_ok=True)
    with open(dest, "wb") as f:
        f.write(index)
        for pos, data in blobs:
            f.write(b"\0" * (pos - f.tell()))
            f.write(data)
    print(f"{len(paths)} files -> {dest} ({dest.stat().st_size / 1e6:.1f} MB)")


if __name__ == "__main__":
    main()

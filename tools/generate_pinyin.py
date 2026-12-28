#!/usr/bin/env python3
"""Regenerate the offline pinyin asset. Python 3.9+, standard library only.

Normal builds use the checked in data. --input-dir can point to a checkout
containing the two pinned upstream files to regenerate without network access.
"""
import argparse
import hashlib
from pathlib import Path
import re
import unicodedata
import urllib.request

REV = "243a758f24ad7d9a900235c580d3ac97de8668e8"
BASE = "https://raw.githubusercontent.com/unicode-org/unicodetools/" + REV + "/"
ASSETS = Path(__file__).resolve().parents[1] / "app/src/main/assets"
DATA = "unicodetools/data/ucd/16.0.0/Unihan/kMandarin.txt"
BLOBS = {
    DATA: "431c13a8604737f7e1ffbb13018091c1ba33821e",
    "LICENSE": "d7e7973c2fd6f2586a8999a69dc21e39af26be0f",
}


def read(path, folder):
    if folder:
        data = (folder / path).read_bytes()
    else:
        with urllib.request.urlopen(BASE + path, timeout=60) as r:
            data = r.read()
    # Match the blob id reported by the upstream Git tree.
    header = f"blob {len(data)}\0".encode("ascii")
    if hashlib.sha1(header + data).hexdigest() != BLOBS[path]:
        raise ValueError("unexpected upstream content for " + path)
    return data.decode("utf-8")


def generate(data):
    grouped = {}
    for row in data.splitlines():
        code, first, *_ = row.split()
        # kMandarin puts the mainland reading first. Keep ü distinct as v.
        decomposed = unicodedata.normalize("NFD", first).replace("u\u0308", "v")
        reading = "".join(c for c in decomposed if not unicodedata.category(c).startswith("M"))
        if not re.fullmatch("[a-z]+", reading):
            raise ValueError("unexpected reading for " + code)
        parts = code.split("..")
        for cp in range(int(parts[0], 16), int(parts[-1], 16) + 1):
            grouped.setdefault(reading, []).append(chr(cp))
    if len(grouped) != 419 or sum(map(len, grouped.values())) != 41692:
        raise ValueError("unexpected Unihan coverage")
    return "".join(p + " " + "".join(grouped[p]) + "\n" for p in sorted(grouped))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input-dir", type=Path)
    parser.add_argument("--check", action="store_true")
    opts = parser.parse_args()
    for name, value in (
        ("pinyin.txt", generate(read(DATA, opts.input_dir))),
        ("licenses/Unicode-3.0.txt", read("LICENSE", opts.input_dir)),
    ):
        dest = ASSETS / name
        data = value.encode("utf-8")
        if opts.check:
            if dest.read_bytes() != data:
                raise SystemExit("regeneration mismatch for " + name)
        else:
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
        print(f"{hashlib.sha256(data).hexdigest()}  {name}")

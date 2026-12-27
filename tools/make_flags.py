#!/usr/bin/env python3
"""Regenerates the pre-rendered flag PNGs in res/drawable-nodpi from the
flag-icons 7.5.0 SVG set (MIT, see tools/LICENSE-flag-icons).

Usage: pip install cairosvg && python3 tools/make_flags.py <svg-dir>
Only two-letter country codes are rendered, at 192x144.
"""
import glob
import os
import re
import sys

import cairosvg

def main() -> int:
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    src = sys.argv[1]
    dst = os.path.join(
        os.path.dirname(__file__), "..", "app", "src", "main", "res", "drawable-nodpi"
    )
    os.makedirs(dst, exist_ok=True)
    count = 0
    for path in sorted(glob.glob(os.path.join(src, "*.svg"))):
        code = os.path.basename(path)[:-4]
        if not re.fullmatch(r"[a-z]{2}", code):
            continue
        cairosvg.svg2png(
            url=path,
            write_to=os.path.join(dst, f"flag_{code}.png"),
            output_width=192,
            output_height=144,
        )
        count += 1
    print(f"rendered {count} flags")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())

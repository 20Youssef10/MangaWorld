#!/usr/bin/env python3
"""
Design-system gate (audit phase 1).

Three regressions this gate exists to stop re-entering the presentation tree:

1. Non-mirrored directional icons. `Icons.Filled.ArrowBack` and friends do
   not flip in RTL layouts, so a back/forward chevron points the wrong way
   for Arabic readers. The AutoMirrored equivalents mirror automatically;
   the chevron replacement in this icons version is
   `AutoMirrored.Filled.KeyboardArrowRight` (and `...KeyboardArrowLeft` for
   the before-direction).
2. `detectTapGestures` in MangaDetailScreen.kt. Chapter rows there are
   semantic controls (`combinedClickable` with a button role and a
   read/unread state description), not raw tap handlers; a pointer-input
   tap handler silently drops accessibility, keyboard and focus behaviour.
   Other files legitimately use `detectTapGestures` (reader zoom), so this
   rule is scoped to that one file.
3. `RGB_565` / `allowHardware(false)` in presentation/components/Components.kt.
   Cover decoding there must stay hardware-accelerated ARGB_8888; a 565 or
   software bitmap regresses cover quality and banding. Scoped to that file,
   so an explanatory comment elsewhere cannot trip it (comments are stripped
   regardless).

Usage:  python3 scripts/design_gate.py [root]      (default: app/src/main/kotlin/com/exapps/mangaworld/presentation)
Exit:   0 = clean, 1 = offenders found, 2 = usage/internal error.
"""

from __future__ import annotations

import pathlib
import re
import sys

# Directional icons that must be the AutoMirrored variants, with the
# replacement to suggest in the failure message.
BANNED_DIRECTIONAL_ICONS = re.compile(
    r"Icons\.Filled\.(ArrowBack|ArrowForward|ChevronRight|NavigateBefore|NavigateNext)\b"
)
ICON_REPLACEMENTS = {
    "ArrowBack": "Icons.AutoMirrored.Filled.ArrowBack",
    "ArrowForward": "Icons.AutoMirrored.Filled.ArrowForward",
    "ChevronRight": "Icons.AutoMirrored.Filled.KeyboardArrowRight",
    "NavigateBefore": "Icons.AutoMirrored.Filled.KeyboardArrowLeft",
    "NavigateNext": "Icons.AutoMirrored.Filled.KeyboardArrowRight",
}

# MangaDetailScreen.kt only (see the module docstring, rule 2).
DETAIL_TAP_GESTURES = re.compile(r"\bdetectTapGestures\b")

# presentation/components/Components.kt only (see the module docstring, rule 3).
COMPONENTS_QUALITY = re.compile(r"\bRGB_565\b|allowHardware\s*\(\s*false\s*\)")

STRIP_STRINGS = re.compile(r'"(?:\\.|[^"\\\n])*"')
STRIP_CHARS = re.compile(r"'(?:\\.|[^'\\\n])*'")
LINE_COMMENT = re.compile(r"//[^\n]*")
BLOCK_COMMENT = re.compile(r"/\*.*?\*/", re.S)


def _blank(match: re.Match) -> str:
    """Blank the match but keep newlines so line numbers stay aligned."""
    return "".join("\n" if ch == "\n" else " " for ch in match.group(0))


def strip_noise(src: str) -> str:
    src = BLOCK_COMMENT.sub(_blank, src)
    src = LINE_COMMENT.sub(_blank, src)
    src = STRIP_STRINGS.sub(_blank, src)
    src = STRIP_CHARS.sub(_blank, src)
    return src


def is_components_file(path: pathlib.Path) -> bool:
    return path.name == "Components.kt" and path.parent.name == "components"


def scan(root: pathlib.Path) -> list[str]:
    offenders: list[str] = []
    for path in sorted(root.rglob("*.kt")):
        raw = path.read_text()
        clean = strip_noise(raw)
        raw_lines = raw.split("\n")
        clean_lines = clean.split("\n")
        # File-scoped rules (see the module docstring): chapter rows are
        # semantic controls only in the detail screen, and the cover-quality
        # guard only applies to the shared Components.kt decoders.
        check_detail = path.name == "MangaDetailScreen.kt"
        check_components = is_components_file(path)
        for i, line in enumerate(clean_lines):
            # Detect on the COMMENT/STRING-STRIPPED line (a comment that
            # mentions a banned pattern is not a call site, e.g. the
            # RGB_565 explanation in Components.kt) but report the raw line.
            reasons: list[str] = []
            for icon in BANNED_DIRECTIONAL_ICONS.finditer(line):
                name = icon.group(1)
                reasons.append(
                    f"banned directional icon Icons.Filled.{name} "
                    f"(use {ICON_REPLACEMENTS[name]})"
                )
            if check_detail and DETAIL_TAP_GESTURES.search(line):
                reasons.append(
                    "detectTapGestures in MangaDetailScreen.kt "
                    "(chapter rows must stay semantic combinedClickable controls)"
                )
            if check_components and COMPONENTS_QUALITY.search(line):
                reasons.append(
                    "RGB_565 / allowHardware(false) in Components.kt "
                    "(cover decoding must stay hardware ARGB_8888)"
                )
            for reason in reasons:
                offenders.append(
                    f"{path}:{i + 1}: {reason} -- {raw_lines[i].strip()[:90]}"
                )
    return offenders


def main(argv: list[str]) -> int:
    if len(argv) > 2:
        print(__doc__)
        return 2
    root = pathlib.Path(
        argv[1]
        if len(argv) > 1
        else "app/src/main/kotlin/com/exapps/mangaworld/presentation"
    )
    if not root.exists():
        print(f"design-gate: root not found: {root}")
        return 2
    offenders = scan(root)
    if offenders:
        print("::error::Design-system regression (design/audit-phase1) at:")
        for offender in offenders:
            print("  " + offender)
        return 1
    print("No design-system violations found.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

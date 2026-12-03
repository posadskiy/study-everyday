#!/usr/bin/env bash
# Build an EPUB of one course module for reading on a Kindle (or any e-reader).
#
#   architecture/orchestration/scripts/build-epub.sh                      # module 1.1
#   architecture/orchestration/scripts/build-epub.sh 01-durable-execution # same, explicit
#   NO_CODE=1 architecture/orchestration/scripts/build-epub.sh            # without the code appendix
#
# Output: architecture/orchestration/target/epub/<module>.epub (git-ignored).
# Send it to Kindle with https://www.amazon.com/sendtokindle (web, app or e-mail) - EPUB is accepted.
#
# What it does:
#   - module README first, then L01..L10 in order, one chapter each;
#   - links between lessons become links inside the book;
#   - links to repository files (code, scripts, the main README) become plain text;
#   - an appendix with the Java sources the lessons refer to (labs and RefundWorkflow), so you can
#     do the "read the test and predict" step on the Kindle.
#
# Needs: pandoc (brew install pandoc), python3.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ORCH="$(cd "$HERE/.." && pwd)"
MODULE="${1:-01-durable-execution}"
SRC="$ORCH/$MODULE"
OUT_DIR="$ORCH/target/epub"
WORK="$OUT_DIR/$MODULE.work"
OUT="$OUT_DIR/$MODULE.epub"

command -v pandoc >/dev/null || { echo "missing tool: pandoc (brew install pandoc)" >&2; exit 1; }
command -v python3 >/dev/null || { echo "missing tool: python3" >&2; exit 1; }
[ -f "$SRC/README.md" ] || { echo "no module at $SRC" >&2; exit 1; }

rm -rf "$WORK"
mkdir -p "$WORK"

python3 - "$SRC" "$ORCH" "$WORK" "${NO_CODE:-0}" <<'PY'
import pathlib, re, sys

src, orch, work, no_code = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), pathlib.Path(sys.argv[3]), sys.argv[4] == "1"

chapters = [src / "README.md"] + sorted(src.glob("L[0-9][0-9]-*.md"))
ids = {p.name: p.stem.lower() for p in chapters}
ids["README.md"] = "module-overview"

link = re.compile(r"(!?)\[([^\]]*)\]\(([^)\s]+)\)")
code_refs = []  # repository files the lessons point at, in order of first mention

def rewrite(m, here):
    bang, text, target = m.groups()
    if bang or re.match(r"[a-z]+:", target):          # images and external links stay as they are
        return m.group(0)
    path, _, anchor = target.partition("#")
    if path == "" and anchor:                          # same-file anchor
        return f"[{text}](#{anchor})"
    if path in ids:                                    # another chapter of this module
        return f"[{text}](#{anchor or ids[path]})"
    resolved = (here.parent / path).resolve()
    if resolved.suffix == ".java" and resolved.is_file() and resolved not in code_refs:
        code_refs.append(resolved)
    if resolved.is_dir():
        for f in sorted(resolved.glob("*.java")):
            if f not in code_refs:
                code_refs.append(f)
    return text                                        # repository file: keep the words, drop the link

def compact_code(md):
    # Halve leading indentation inside ``` blocks: a narrow e-reader line wraps less.
    # Keep the fence's own indent (a block inside a list item), or the block leaves the list.
    out, in_code, base = [], False, 0
    for line in md.split("\n"):
        if line.lstrip().startswith("```"):
            in_code = not in_code
            base = len(line) - len(line.lstrip(" "))
        elif in_code:
            body = line.lstrip(" ")
            extra = max(len(line) - len(body) - base, 0)
            line = " " * (base + extra // 2) + body
        out.append(line)
    return "\n".join(out)

for i, ch in enumerate(chapters):
    text = ch.read_text(encoding="utf-8")
    lines = text.split("\n")
    # Give the chapter's first heading a stable id; demote nothing (each file has one "# " title).
    for n, line in enumerate(lines):
        if line.startswith("# "):
            lines[n] = f"{line} {{#{ids[ch.name]}}}"
            break
    text = "\n".join(lines)
    text = link.sub(lambda m: rewrite(m, ch), text)
    text = compact_code(text)
    (work / f"{i:02d}-{ch.name}").write_text(text + "\n", encoding="utf-8")

if not no_code and code_refs:
    # Main code first, then tests, each group in name order.
    code_refs.sort(key=lambda p: ("/test/" in str(p), p.name))
    out = ["# Appendix — the code {#appendix-code}", "",
           "The Java sources the lessons refer to, as they are in the repository when this book was built.", ""]
    for f in code_refs:
        rel = f.relative_to(orch)
        out += [f"## {f.name}", "", f"`{rel}`", "", "```java", f.read_text(encoding="utf-8").rstrip(), "```", ""]
    (work / "99-appendix-code.md").write_text(compact_code("\n".join(out)), encoding="utf-8")

print(f"{len(chapters)} chapters, {0 if no_code else len(code_refs)} source files in the appendix")
PY

TITLE="$(head -1 "$SRC/README.md" | sed 's/^# //')"
cat >"$WORK/kindle.css" <<'CSS'
body { line-height: 1.45; }
h1 { page-break-before: always; font-size: 1.5em; }
h2 { font-size: 1.25em; margin-top: 1.4em; }
h3 { font-size: 1.1em; }
code { font-family: inherit; font-size: 1em; font-style: italic; }
pre { font-family: "Courier New", Courier, monospace; font-size: 0.65em; line-height: 1.2;
      white-space: pre-wrap; margin: 0.6em 0; padding: 0.2em 0 0.2em 0.4em;
      border-left: 2px solid #999; font-style: normal;
      text-align: left; text-justify: none; word-spacing: 0; letter-spacing: 0;
      hyphens: none; -webkit-hyphens: none; -epub-hyphens: none; adobe-hyphenate: none; }
pre code { font-family: inherit; font-size: 1em; font-style: normal; }
table { border-collapse: collapse; font-size: 0.85em; }
th, td { border: 1px solid #999; padding: 0.2em 0.4em; vertical-align: top; }
blockquote { margin-left: 1em; padding-left: 0.6em; border-left: 3px solid #bbb; font-style: italic; }
CSS

(cd "$WORK" && pandoc ./*.md \
  --from gfm+attributes \
  --to epub3 \
  --no-highlight \
  --toc --toc-depth=2 \
  --split-level=1 \
  --css kindle.css \
  --metadata title="$TITLE" \
  --metadata subtitle="Orchestration engineer, payments focus" \
  --metadata author="Dimitri Posadskiy" \
  --metadata lang=en \
  --metadata date="$(date +%Y-%m-%d)" \
  --output "$OUT")

echo "built $OUT ($(du -h "$OUT" | cut -f1))"

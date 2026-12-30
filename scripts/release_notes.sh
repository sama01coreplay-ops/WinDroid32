#!/usr/bin/env bash
# Generates release notes for a version tag:
# 1. If CHANGELOG.md has a section `## <version>` (or `## v<version>`), uses that section.
# 2. Otherwise summarizes git commit subjects since the previous `v*` tag (adapted from WindySha/Ditto).
#
# Usage:
#   scripts/release_notes.sh <tag> [previous_tag] [--plain]
#
# With --plain, prints the short list for the app's update dialog (`update.json`): the bold heading of each entry
# ("- **Heading**: ..."), or else its first sentence, in at most 5 lines of 80 characters. With long notes the dialog of
# 0.7.7 had its buttons beyond the screen, so give every entry of the changelog such a heading, the most important first.
set -euo pipefail

TAG="${1:-}"
PREVIOUS_TAG="${2:-}"
MODE="markdown"
for arg in "$@"; do
  if [[ "$arg" == "--plain" ]]; then
    MODE="plain"
  fi
done
if [[ "$PREVIOUS_TAG" == "--plain" ]]; then
  PREVIOUS_TAG=""
fi

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION="${TAG#v}"
REPO_URL="${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-sama01coreplay-ops/WinDroid32}"

if [[ -z "$PREVIOUS_TAG" && -n "$TAG" ]]; then
  PREVIOUS_TAG="$(git -C "$ROOT" describe --tags --abbrev=0 --match 'v[0-9]*' --exclude "$TAG" HEAD 2>/dev/null || true)"
elif [[ -z "$PREVIOUS_TAG" ]]; then
  PREVIOUS_TAG="$(git -C "$ROOT" describe --tags --abbrev=0 --match 'v[0-9]*' HEAD 2>/dev/null || true)"
fi

extract_changelog() {
  local ver="$1"
  [[ -n "$ver" && -f "$ROOT/CHANGELOG.md" ]] || return 1
  awk -v v="$ver" '
    BEGIN { found = 0 }
    /^##[[:space:]]+/ {
      hdr = $0
      sub(/^##[[:space:]]+/, "", hdr)
      sub(/[[:space:]]+$/, "", hdr)
      if (found) exit 0
      if (hdr == v || hdr == "v" v) { found = 1; next }
    }
    found { print }
    END { exit (found ? 0 : 1) }
  ' "$ROOT/CHANGELOG.md"
}

from_commits() {
  git -C "$ROOT" log --no-merges --pretty='%s' "${PREVIOUS_TAG:+$PREVIOUS_TAG..}HEAD" | head -n 50 | awk '
    function add(section, line) { items[section, ++count[section]] = line }
    match($0, /^[A-Za-z]+(\([^)]*\))?!?: /) {
      head = substr($0, 1, RLENGTH - 2)
      text = substr($0, RLENGTH + 1)
      type = tolower(head)
      sub(/[(!].*/, "", type)
      scope = ""
      if (match(head, /\([^)]*\)/)) scope = "**" substr(head, RSTART + 1, RLENGTH - 2) "**: "
      if (type == "feat") add("New", scope text)
      else if (type == "fix" || type == "perf") add("Fixes", scope text)
      next
    }
    NF { add("Changes", $0) }
    END {
      split("New Fixes Changes", order, " ")
      for (s = 1; s <= 3; s++) {
        name = order[s]
        if (!count[name]) continue
        if (printed++) print ""
        print "### " name
        for (i = 1; i <= count[name]; i++) print "- " items[name, i]
      }
      if (!printed) print "- Bug fixes and stability improvements."
    }
  '
}

RAW=""
if [[ -n "$VERSION" ]] && RAW="$(extract_changelog "$VERSION" 2>/dev/null)"; then
  # Trim leading/trailing blank lines.
  RAW="$(printf '%s\n' "$RAW" | awk 'NF { p = 1 } p { buf = buf $0 "\n" } END { sub(/\n+$/, "", buf); printf "%s", buf }')"
fi
if [[ -z "${RAW//[[:space:]]/}" ]]; then
  RAW="$(from_commits)"
fi

if [[ "$MODE" == "plain" ]]; then
  # Join the wrapped lines of each entry, then keep its heading only.
  printf '%s\n' "$RAW" | awk '
    function flush() { if (cur != "") print cur; cur = "" }
    /^#/ || /^[[:space:]]*$/ { flush(); next }
    /^- / { flush(); cur = substr($0, 3); next }
    { sub(/^[[:space:]]+/, ""); cur = (cur == "" ? $0 : cur " " $0) }
    END { flush() }
  ' | python3 -c '
import re, sys
LINES, CHARS = 5, 80
notes = []
for entry in sys.stdin.read().splitlines():
    bold = re.match(r"\*\*(.{15,}?)\*\*(?=[:.]|$)", entry)
    text = bold.group(1) if bold else re.split(r"(?<=[.!?])\s", entry)[0]
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text).replace("**", "").replace("`", "").strip().rstrip(".:")
    if len(text) > CHARS:
        text = text[:CHARS - 1].rsplit(" ", 1)[0].rstrip(" ,;:") + "…"
    if text:
        notes.append("- " + text)
print("\n".join(notes[:LINES]))
'
else
  printf '%s\n' "$RAW"
  if [[ -n "$TAG" && -n "$PREVIOUS_TAG" ]]; then
    echo ""
    echo "**Full changelog**: [$PREVIOUS_TAG...$TAG]($REPO_URL/compare/$PREVIOUS_TAG...$TAG)"
  fi
fi

#!/usr/bin/env bash
# Smoke-tests the native binary (target/pj) against each provider FAMILY.
# Each family has a distinct native-image surface (reflection metadata for its wire format),
# so one turn per family catches what a single-provider test cannot:
#   - openai-compatible : deepseek/deepseek-flash (fallback: openai/gpt-6-luna)
#   - anthropic-style   : anthropic/claude-haiku-5-5 (fallback: kimi-coding/kimi-for-coding)
#   - gemini            : google/gemini-3.8-flash (fallback: google/gemini-4-hydrogen)
# Families whose provider has no configured key are SKIPPED, not failed.
set -u

PJ="${PJ:-target/pj}"
PJ="$(realpath "$PJ" 2>/dev/null || echo "$PJ")"
FAILED=0

# Run every model turn from a neutral temp directory: a project cwd loads its context files (CLAUDE.md
# and friends) into the system prompt, and with that much context small models get pedantic about
# instructions like "reply with the piped word", flaking the assertions for non-code reasons.
WORKDIR=$(mktemp -d)
trap 'rm -rf "$WORKDIR"' EXIT

say() { printf '%s\n' "$*"; }
fail() { say "FAIL: $*"; FAILED=1; }

[ -x "$PJ" ] || { say "no native binary at $PJ (run: make native)"; exit 1; }

say "== basics =="
"$PJ" --version >/dev/null 2>&1 && say "ok: --version ($("$PJ" --version))" || fail "--version"
"$PJ" --help >/dev/null 2>&1 && say "ok: --help" || fail "--help"
MODELS=$("$PJ" --list-models 2>/dev/null)
[ -n "$MODELS" ] && say "ok: --list-models" || fail "--list-models produced nothing"

# Every embedded resource has to survive native-image, and a missing one is silent: getResourceAsStream
# answers null and the feature that needs it quietly does nothing. That is not hypothetical -- browser/*.js
# shipped unregistered, so --browse extracted nothing in the binary while working fine from the jar.
# NativeImageResourcesTest catches anything packaged from this tree; these checks need no API key and cover
# what it cannot see: resources that come from dependency jars, and whether the binary can actually read
# what it was told to keep.
say "== embedded resources (no key needed) =="

# LICENSE + NOTICE. --license exits non-zero when either is missing, so the status is the check.
if LIC=$("$PJ" --license 2>&1); then
    MISSING=""
    for name in "Apache License" Arc90 PDF.js marked DOMPurify highlight.js Inter; do
        grep -qF "$name" <<<"$LIC" || MISSING="$MISSING $name"
    done
    [ -z "$MISSING" ] && say "ok: --license (license text + all attributions)" \
                      || fail "--license is missing:$MISSING"
else
    fail "--license exited non-zero: $(tail -2 <<<"$LIC")"
fi

# models.json + providers.json: --list-models is empty without them. $MODELS already holds that output.
grep -qF "/" <<<"$MODELS" && say "ok: models.json / providers.json" \
                          || fail "models.json / providers.json (--list-models has no provider/model rows)"

# themes/*.json: naming a bundled theme must not fall back with a complaint.
THEME_BAD=""
for theme in gruvbox-dark catppuccin-mocha tokyo-night; do
    THEME_OUT=$(cd "$WORKDIR" && "$PJ" --theme "$theme" --no-session -p "" 2>&1 | head -5)
    grep -qiE "theme .*not found|could not load theme" <<<"$THEME_OUT" && THEME_BAD="$THEME_BAD $theme"
done
[ -z "$THEME_BAD" ] && say "ok: themes/*.json" \
                     || fail "themes/*.json missing from the binary:$THEME_BAD"

# META-INF/services: the SPI wiring dependencies register. A missing provider surfaces as a startup error rather
# than a wrong answer, so the --version run in "basics" above already proved it loaded.

say "== provider families =="
run_family() {
    local family="$1"
    shift
    local model="" candidate
    for candidate in "$@"; do
        if grep -qF "$candidate" <<<"$MODELS"; then
            model="$candidate"
            break
        fi
    done
    if [ -z "$model" ]; then
        say "skip: $family ($* has no configured key)"
        return
    fi
    local out
    out=$(cd "$WORKDIR" && timeout 90 "$PJ" --no-session -m "$model" -p "Reply with exactly: SMOKE-OK" 2>&1)
    if grep -q "SMOKE-OK" <<<"$out"; then
        say "ok: $family ($model)"
    else
        fail "$family ($model): $(tail -2 <<<"$out")"
    fi
}
run_family "openai-compatible" "deepseek/deepseek-flash" "openai/gpt-6-luna"
run_family "anthropic-style" "anthropic/claude-haiku-5-5" "kimi-coding/kimi-for-coding"
run_family "gemini" "google/gemini-3.8-flash" "google/gemini-4-hydrogen"

say "== stdin pipe =="
out=$(cd "$WORKDIR" && echo "SMOKE-PIPE" | timeout 90 "$PJ" --no-session \
    -p "The first line of this message is a code word. Reply with exactly that code word and nothing else." 2>&1)
grep -q "SMOKE-PIPE" <<<"$out" && say "ok: piped stdin reaches the prompt" || fail "stdin pipe: $(tail -2 <<<"$out")"

if [ "$FAILED" = 0 ]; then say "== native smoke: ALL OK =="; else say "== native smoke: FAILURES =="; fi
exit "$FAILED"

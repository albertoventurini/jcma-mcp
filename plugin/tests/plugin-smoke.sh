#!/usr/bin/env bash
set -euo pipefail

repo="$(cd "$(dirname "$0")/../.." && pwd)"
plugin="$repo/plugin"

bash -n "$plugin/scripts/jcma-bootstrap.sh"
bash -n "$plugin/scripts/jcma-launch.sh"
python3 "$plugin/scripts/validate-plugin.py"

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

make_binary() {
  label="$1"
  data="$tmp/$label"
  mkdir -p "$data/bin"
  printf '#!/usr/bin/env bash\nprintf "%%s\\n" "%s"\n' "$label" > "$data/bin/jcma"
  chmod +x "$data/bin/jcma"
}

for label in generic codex claude override; do
  make_binary "$label"
done

actual="$(env -i PATH="$PATH" JCMA_PLUGIN_ROOT="$plugin" JCMA_PLUGIN_DATA="$tmp/generic" \
  PLUGIN_ROOT=/ignored PLUGIN_DATA="$tmp/codex" \
  CLAUDE_PLUGIN_ROOT=/ignored CLAUDE_PLUGIN_DATA="$tmp/claude" \
  "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = generic ] || { echo "generic variables did not win: $actual" >&2; exit 1; }

actual="$(env -i PATH="$PATH" PLUGIN_ROOT="$plugin" PLUGIN_DATA="$tmp/codex" \
  CLAUDE_PLUGIN_ROOT=/ignored CLAUDE_PLUGIN_DATA="$tmp/claude" \
  "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = codex ] || { echo "Codex variables did not win: $actual" >&2; exit 1; }

actual="$(env -i PATH="$PATH" CLAUDE_PLUGIN_ROOT="$plugin" CLAUDE_PLUGIN_DATA="$tmp/claude" \
  "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = claude ] || { echo "Claude variables failed: $actual" >&2; exit 1; }

actual="$(env -i PATH="$PATH" JCMA_BINARY="$tmp/override/bin/jcma" \
  "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = override ] || { echo "JCMA_BINARY did not win: $actual" >&2; exit 1; }

echo "jcma plugin launcher smoke tests passed"

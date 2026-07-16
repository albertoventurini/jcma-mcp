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

# The MCP process cannot write ~/.cache in Codex's sandbox. The launcher must instead place all
# jcma cache artifacts under the plugin's persistent data directory, including dev overrides.
cache_probe="$tmp/cache-probe"
printf '#!/usr/bin/env bash\nprintf "%%s\\n" "$XDG_CACHE_HOME"\n' > "$cache_probe"
chmod +x "$cache_probe"
actual="$(env -i PATH="$PATH" JCMA_PLUGIN_ROOT="$plugin" JCMA_PLUGIN_DATA="$tmp/generic" \
  JCMA_BINARY="$cache_probe" "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = "$tmp/generic/cache" ] || {
  echo "launcher did not redirect jcma cache: $actual" >&2; exit 1; }

fallback_home="$tmp/fallback-home"
fallback_data="$fallback_home/.cache/jcma/plugin"
mkdir -p "$fallback_data/bin"
printf '#!/usr/bin/env bash\nprintf "fallback\\n"\n' > "$fallback_data/bin/jcma"
chmod +x "$fallback_data/bin/jcma"
actual="$(env -i PATH="$PATH" HOME="$fallback_home" \
  "$plugin/scripts/jcma-launch.sh" serve)"
[ "$actual" = fallback ] || { echo "derived root/data fallback failed: $actual" >&2; exit 1; }

# Codex must launch from the user's workspace through the versioned plugin launcher, so the
# launcher can configure its writable cache. Exercise the exact inline command from plugin.json.
codex_home="$tmp/codex-home"
mkdir -p "$codex_home/plugins/data/jcma-jcma/bin"
launcher_dir="$codex_home/plugins/cache/jcma/jcma/0.3.1/scripts"
mkdir -p "$launcher_dir"
cp "$plugin/scripts/jcma-launch.sh" "$launcher_dir/jcma-launch.sh"
chmod +x "$launcher_dir/jcma-launch.sh"
printf '#!/usr/bin/env bash\nprintf "%%s|%%s|%%s\\n" "$1" "$PWD" "$XDG_CACHE_HOME"\n' \
  > "$codex_home/plugins/data/jcma-jcma/bin/jcma"
chmod +x "$codex_home/plugins/data/jcma-jcma/bin/jcma"
mapfile -t codex_args < <(python3 - "$plugin/.codex-plugin/plugin.json" <<'PY'
import json
import sys

for arg in json.load(open(sys.argv[1]))["mcpServers"]["jcma"]["args"]:
    print(arg)
PY
)
actual="$(cd "$repo" && env -u JCMA_BINARY CODEX_HOME="$codex_home" /usr/bin/env "${codex_args[@]}")"
[ "$actual" = "serve|$repo|$codex_home/plugins/data/jcma-jcma/cache" ] || {
  echo "Codex launcher did not preserve cwd and configure cache: $actual" >&2; exit 1; }

# SessionStart may be discovered from one cache version after Codex has already replaced it. The
# hook must start independently, find the current cached bootstrap, and preserve the plugin data dir.
hook_home="$tmp/hook-home"
hook_root="$hook_home/plugins/cache/jcma/jcma/0.3.1/scripts"
hook_data="$tmp/hook-data"
mkdir -p "$hook_root" "$hook_data"
printf '#!/usr/bin/env bash\nprintf "%%s|%%s\\n" "$1" "$2"\n' > "$hook_root/jcma-bootstrap.sh"
chmod +x "$hook_root/jcma-bootstrap.sh"
hook_command="$(python3 - "$plugin/hooks/hooks.json" <<'PY'
import json
import sys

print(json.load(open(sys.argv[1]))["hooks"]["SessionStart"][0]["hooks"][0]["command"])
PY
)"
actual="$(env -i PATH="$PATH" CODEX_HOME="$hook_home" PLUGIN_DATA="$hook_data" \
  CLAUDE_PLUGIN_ROOT="$tmp/stale-plugin-root" /bin/bash -c "$hook_command")"
[ "$actual" = "${hook_root%/scripts}|$hook_data" ] || {
  echo "SessionStart hook did not survive a stale plugin root: $actual" >&2; exit 1; }

# A not-yet-published release must not break SessionStart when an older binary is still usable.
upgrade_data="$tmp/upgrade-data"
fake_bin="$tmp/fake-bin"
make_binary upgrade-data
mkdir -p "$fake_bin"
printf '#!/usr/bin/env bash\nexit 22\n' > "$fake_bin/curl"
chmod +x "$fake_bin/curl"
PATH="$fake_bin:$PATH" "$plugin/scripts/jcma-bootstrap.sh" "$plugin" "$upgrade_data" 2>/dev/null
[ -x "$upgrade_data/bin/jcma" ] || { echo "bootstrap discarded the working fallback binary" >&2; exit 1; }

echo "jcma plugin launcher smoke tests passed"

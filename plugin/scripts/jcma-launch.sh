#!/usr/bin/env bash
# MCP server entrypoint. Resolves the jcma binary, self-healing if the SessionStart bootstrap
# was skipped (e.g. a mid-session update) or its cache was cleared, then exec's it with the given
# args (e.g. "serve"). $JCMA_BINARY overrides everything — point it at a dev build.
#
# The plugin root/data dirs may use jcma's client-neutral names, Codex's native names, or Claude's
# names. That keeps one launcher usable from both plugin formats and from future MCP hosts.
set -euo pipefail

if [ -n "${JCMA_BINARY:-}" ]; then
  exec "$JCMA_BINARY" "$@"
fi

root="${JCMA_PLUGIN_ROOT:-${PLUGIN_ROOT:-${CLAUDE_PLUGIN_ROOT:-}}}"
data="${JCMA_PLUGIN_DATA:-${PLUGIN_DATA:-${CLAUDE_PLUGIN_DATA:-}}}"
[ -n "$root" ] || {
  echo "jcma: plugin root not set (JCMA_PLUGIN_ROOT / PLUGIN_ROOT / CLAUDE_PLUGIN_ROOT)" >&2
  exit 1
}
[ -n "$data" ] || {
  echo "jcma: plugin data dir not set (JCMA_PLUGIN_DATA / PLUGIN_DATA / CLAUDE_PLUGIN_DATA)" >&2
  exit 1
}
bin="$data/bin/jcma"

if [ ! -x "$bin" ]; then
  # Keep stdout clean — bootstrap chatter must not leak into the JSON-RPC stream.
  "$root/scripts/jcma-bootstrap.sh" "$root" "$data" 1>&2
fi

exec "$bin" "$@"

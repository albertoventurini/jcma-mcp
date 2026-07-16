#!/usr/bin/env bash
# MCP server entrypoint. Resolves the jcma binary, self-healing if the SessionStart bootstrap
# was skipped (e.g. a mid-session update) or its cache was cleared, then exec's it with the given
# args (e.g. "serve"). $JCMA_BINARY overrides the installed executable — point it at a dev build.
#
# The plugin root/data dirs may use jcma's client-neutral names, Codex's native names, or Claude's
# names. That keeps one launcher usable from both plugin formats and from future MCP hosts.
set -euo pipefail

script_dir="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
root="${JCMA_PLUGIN_ROOT:-${PLUGIN_ROOT:-${CLAUDE_PLUGIN_ROOT:-${script_dir%/scripts}}}}"
data="${JCMA_PLUGIN_DATA:-${PLUGIN_DATA:-${CLAUDE_PLUGIN_DATA:-}}}"
if [ -z "$data" ]; then
  # Codex resolves the MCP cwd relative to the plugin root but does not interpolate plugin
  # variables in MCP command/env strings. Reuse its normal persistent data dir when present;
  # otherwise fall back to a host-neutral cache that also works for an untrusted/skipped hook.
  codex_home="${CODEX_HOME:-${HOME:+$HOME/.codex}}"
  codex_data="${codex_home:+$codex_home/plugins/data/jcma-jcma}"
  if [ -n "$codex_data" ] && [ -d "$codex_data" ]; then
    data="$codex_data"
  else
    cache_home="${XDG_CACHE_HOME:-${HOME:+$HOME/.cache}}"
    # A JCMA_BINARY development override is useful in hermetic test runners too, where neither
    # HOME nor XDG_CACHE_HOME is provided. /tmp is the portable writable fallback there.
    cache_home="${cache_home:-${TMPDIR:-/tmp}}"
    data="$cache_home/jcma/plugin"
  fi
fi
bin="$data/bin/jcma"

# Codex's MCP child may read the user's home directory but is not allowed to write ~/.cache.
# Keep jcma's index, lock, JDK signatures, and call log with the plugin's persistent data instead.
# JCMA_CACHE_HOME is an explicit escape hatch for development and restricted hosts.
export XDG_CACHE_HOME="${JCMA_CACHE_HOME:-$data/cache}"

if [ -n "${JCMA_BINARY:-}" ]; then
  exec "$JCMA_BINARY" "$@"
fi

if [ ! -x "$bin" ]; then
  # Keep stdout clean — bootstrap chatter must not leak into the JSON-RPC stream.
  "$root/scripts/jcma-bootstrap.sh" "$root" "$data" 1>&2
fi

exec "$bin" "$@"

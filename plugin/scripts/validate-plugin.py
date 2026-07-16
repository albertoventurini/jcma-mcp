#!/usr/bin/env python3
"""Validate jcma's dual Claude/Codex plugin packaging without third-party dependencies."""

from __future__ import annotations

import json
import sys
from pathlib import Path


def load(path: Path) -> dict:
    try:
        value = json.loads(path.read_text())
    except (OSError, json.JSONDecodeError) as exc:
        raise SystemExit(f"{path}: {exc}") from exc
    if not isinstance(value, dict):
        raise SystemExit(f"{path}: expected a JSON object")
    return value


repo = Path(__file__).resolve().parents[2]
plugin = repo / "plugin"
claude_manifest = load(plugin / ".claude-plugin" / "plugin.json")
codex_manifest = load(plugin / ".codex-plugin" / "plugin.json")
claude_marketplace = load(repo / ".claude-plugin" / "marketplace.json")
codex_marketplace = load(repo / ".agents" / "plugins" / "marketplace.json")
mcp_manifest = load(plugin / ".mcp.json")
hooks_manifest = load(plugin / "hooks" / "hooks.json")

errors: list[str] = []

if claude_manifest.get("name") != codex_manifest.get("name"):
    errors.append("Claude and Codex plugin names differ")
claude_version = claude_manifest.get("version")
codex_version = codex_manifest.get("version")
codex_base_version = codex_version.split("+", 1)[0] if isinstance(codex_version, str) else None
if claude_version != codex_base_version:
    errors.append("Claude and Codex plugin base versions differ")

for label, marketplace in (
    ("Claude", claude_marketplace),
    ("Codex", codex_marketplace),
):
    entries = marketplace.get("plugins")
    if not isinstance(entries, list) or not any(
        isinstance(entry, dict) and entry.get("name") == "jcma" for entry in entries
    ):
        errors.append(f"{label} marketplace does not expose jcma")

codex_entries = [
    entry
    for entry in codex_marketplace.get("plugins", [])
    if isinstance(entry, dict) and entry.get("name") == "jcma"
]
codex_entry = codex_entries[0] if codex_entries else {}
source = codex_entry.get("source", {})
if source.get("source") != "local" or source.get("path") != "./plugin":
    errors.append("Codex marketplace must load the shared ./plugin payload")
policy = codex_entry.get("policy", {})
if policy.get("installation") != "AVAILABLE":
    errors.append("Codex marketplace installation policy must be AVAILABLE")
if policy.get("authentication") not in {"ON_INSTALL", "ON_USE"}:
    errors.append("Codex marketplace authentication policy is missing or invalid")
if not codex_entry.get("category"):
    errors.append("Codex marketplace category is required")

codex_servers = codex_manifest.get("mcpServers", {})
codex_server = codex_servers.get("jcma", {}) if isinstance(codex_servers, dict) else {}
if codex_server.get("command") != "/usr/bin/env":
    errors.append("Codex MCP server must use an absolute executable path")
codex_args = codex_server.get("args", [])
if (
    not isinstance(codex_args, list)
    or len(codex_args) != 5
    or codex_args[:2] != ["bash", "-c"]
    or codex_args[-2:] != ["jcma-codex-launch", "serve"]
    or "plugins/data/jcma-jcma" not in codex_args[2]
    or "jcma-launch.sh" not in codex_args[2]
):
    errors.append("Codex MCP server must launch the persistent jcma binary with cache self-heal")
if 'if [ -x "$bin" ]' in codex_args[2]:
    errors.append("Codex MCP server must route installed binaries through jcma-launch.sh")
if "cwd" in codex_server:
    errors.append("Codex MCP server must inherit the workspace cwd")

claude_servers = mcp_manifest.get("mcpServers", {})
claude_server = claude_servers.get("jcma", {}) if isinstance(claude_servers, dict) else {}
if claude_server.get("command") != "${CLAUDE_PLUGIN_ROOT}/scripts/jcma-launch.sh":
    errors.append("Claude MCP server does not use the shared launcher")

session_start = hooks_manifest.get("hooks", {}).get("SessionStart", [])
try:
    hook_command = session_start[0]["hooks"][0]["command"]
except (IndexError, KeyError, TypeError):
    hook_command = ""
if (
    not hook_command.startswith("/usr/bin/env bash -c ")
    or "plugins/cache" not in hook_command
    or "jcma-bootstrap.sh" not in hook_command
    or "PLUGIN_DATA" not in hook_command
):
    errors.append("SessionStart must use the cache-independent Codex/Claude bootstrap command")

for relative in (
    "scripts/jcma-bootstrap.sh",
    "scripts/jcma-launch.sh",
    "hooks/hooks.json",
):
    if not (plugin / relative).is_file():
        errors.append(f"missing plugin component: {relative}")

if errors:
    for error in errors:
        print(f"error: {error}", file=sys.stderr)
    raise SystemExit(1)

print(f"jcma plugin packaging valid ({codex_manifest['version']})")

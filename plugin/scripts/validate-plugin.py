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
load(plugin / ".mcp.json")
load(plugin / "hooks" / "hooks.json")

errors: list[str] = []

if claude_manifest.get("name") != codex_manifest.get("name"):
    errors.append("Claude and Codex plugin names differ")
if claude_manifest.get("version") != codex_manifest.get("version"):
    errors.append("Claude and Codex plugin versions differ")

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

servers = codex_manifest.get("mcpServers", {})
server = servers.get("jcma", {}) if isinstance(servers, dict) else {}
if server.get("command") != "${PLUGIN_ROOT}/scripts/jcma-launch.sh":
    errors.append("Codex MCP server does not use the shared launcher")
if server.get("args") != ["serve"]:
    errors.append("Codex MCP server must launch jcma serve")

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

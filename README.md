# jcma — Java Code Map for Agents

jcma is a Java (JDK 25+) code-intelligence engine built primarily for AI
coding agents.

It exposes semantic navigation of a Java code base as a set of MCP tools.
The main design principles are:

- fast to start: GraalVM native image, no JVM warm-up
- fast to answer: index read straight from mmap via FFM, no deserialization; lazy resolve-and-cache; incremental LSM updates
- gentle on memory: aims to beat the standard Java LSP server, `jdt-ls`
- precise: full type resolution (no heuristics à la Tree-sitter)
- token-conservative

Under the hood it uses **JavaParser + JavaSymbolSolver**, compiled to a **GraalVM native
image** — one lightweight binary that starts instantly and serves from a memory-mapped index
whose footprint scales with what the agent asks, not with how big the repo is.

## MCP tools
- **`search_java_symbols`** — find a declaration by partial name
- **`find_java_definition`** — where a symbol is declared
- **`find_java_references`** — every confirmed use of a symbol (grouped, with an unconfirmed tail)
- **`find_java_supertypes`** / **`find_java_subtypes`** — walk the type hierarchy
- **`grep_java`** — search Java source: ranks semantic symbol matches first, then degrades to
  text (string literals, comments, Javadoc), so it is never worse than grep on coverage

## Build & run
```bash
./gradlew test                       # build + tests (JVM)
./build-native-image.sh              # → build/native/nativeCompile/jcma (needs GraalVM 25)

jcma index .                         # cold-index the current repo (index lives under ~/.cache/jcma)
jcma serve                           # run the MCP server (JSON-RPC over stdio)
jcma repl                            # warm interactive query loop
jcma refs <symbol>                   # one-shot CLI queries: refs / def / supertypes / search / outline …
```
Point an MCP client at the binary with `serve` (see [`.mcp.json`](.mcp.json) for the wiring).

## Install in Codex

Install `jcma` from this repository's plugin marketplace — no manual binary download:

```bash
codex plugin marketplace add albertoventurini/jcma
codex plugin add jcma@jcma
```

Start a new Codex session after installation. You can also open `/plugins` in the Codex CLI, or
open **Settings → Plugins** in the IDE extension, select the `jcma` marketplace, and install it
there.

Codex asks you to review plugin hooks before trusting them. Trusting jcma's `SessionStart` hook
downloads the platform binary when a session starts. If you leave the hook untrusted, the MCP
launcher performs the same verified download on the first jcma tool call instead, so the plugin
still self-heals.

## Install in Claude Code

You can install `jcma` as a Claude Code plugin — no manual binary download:

```
/plugin marketplace add albertoventurini/jcma
/plugin install jcma@jcma
```

At the next session start the plugin fetches the right native binary for your platform from the
[matching release](https://github.com/albertoventurini/jcma/releases) (verified against the
published `SHA256SUMS`) and caches it under the plugin's data dir — downloaded once, reused across
updates. Platforms without a native build (Windows, other arches) transparently get the
`jcma-jvm.zip` fallback, which needs a JDK 25+ on `PATH`. To use your own build instead, set
`JCMA_BINARY=/full/path/to/jcma` (build one with `./build-native-image.sh`).

That's it — the first query in a repo triggers a one-time index automatically (later queries, and
later sessions, reuse the cache under `~/.cache/jcma` and only reconcile changed files). To avoid
that first-query pause on a large repo, you can pre-warm it once with `jcma index .`.

## Use with another MCP client

Any client that can launch a local stdio MCP server can use jcma:

1. Download the asset for your platform and its `SHA256SUMS` file from the
   [latest release](https://github.com/albertoventurini/jcma/releases/latest), verify the checksum,
   and put `jcma` on `PATH`. Unsupported native platforms can use `jcma-jvm.zip` with JDK 25+.
2. Add a stdio MCP server with command `jcma` and argument `serve`:

   ```json
   {
     "mcpServers": {
       "jcma": {
         "command": "jcma",
         "args": ["serve"]
       }
     }
   }
   ```

The server infers the Java project from its process working directory. Configure the client to
start it in the workspace, or add `-C` and the client's workspace-root variable before `serve`
(for example, `jcma -C /path/to/project serve`). The exact workspace variable is client-specific.

## Status
The core is built and green through **M3**: M0 returned **GO** on the JavaParser → native-image
bet (all gates passed — see [`milestones/M0-RESULTS.md`](milestones/M0-RESULTS.md)); M1 built the
engine + index, M2 the MCP surface, M3 the `grep_java` text tier.

## Docs
- **[`ARCHITECTURE.md`](ARCHITECTURE.md)** — how it's built and why (start here for the design).
- **[`PRD.md`](PRD.md)** — the stable what & why; consult by section (§4 decisions, §5.1 index, §6 tools).
- **[`milestones/`](milestones/)** — executable plans and the measured results record.
- **[`CLAUDE.md`](CLAUDE.md)** — operating guidance for agents working in this repo.

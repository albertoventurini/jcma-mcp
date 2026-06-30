package jcma.tools;

import jcma.index.SymbolKind;
import jcma.mcp.json.JsonValue;
import jcma.mcp.json.JsonValue.JsonNull;
import jcma.mcp.json.JsonValue.JsonObject;
import jcma.response.ToolResult;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared plumbing for the §6 query tools (M2 task-04): the common input schema, JSON arg helpers, and
 * the generous default deadline. The name+qualified-filter target selector now lives one layer down as
 * {@code QueryService.resolveTargets} (over {@link jcma.query.QualifiedName}), so the tools, the CLI,
 * and the REPL all resolve a qualified name identically.
 */
final class ToolSupport {

    /** A fixed generous time-box for a tool query (mirrors the CLI {@code Deadline.DEFAULT}). */
    static final Duration DEFAULT_DEADLINE = Duration.ofSeconds(30);

    private ToolSupport() {}

    /** The shared {@code {symbol?, file?, line?, col?}} input schema for find_definition/find_references. */
    static JsonValue symbolOrPositionSchema() {
        JsonObject props = JsonObject.empty()
                .with("symbol", typed("string",
                        "Simple name (`Foo`, `parse`) → all matches; qualified (`com.acme.Foo.parse`) → "
                                + "narrowed. Use this OR file/line/col."))
                .with("file", typed("string", ".java path inside the served repo; with line+col, "
                        + "points at one identifier."))
                .with("line", typed("integer", "1-based line (position mode)."))
                .with("col", typed("integer", "1-based column (position mode)."));
        return JsonObject.empty()
                .with("type", JsonValue.of("object"))
                .with("properties", props);
    }

    static JsonObject typed(String type) {
        return JsonObject.empty().with("type", JsonValue.of(type));
    }

    static JsonObject typed(String type, String description) {
        return typed(type).with("description", JsonValue.of(description));
    }

    /** {@code args} as an object, or an empty object when it is absent / JSON {@code null} / not an object. */
    static JsonObject obj(JsonValue args) {
        return args instanceof JsonObject o ? o : JsonObject.empty();
    }

    /**
     * Whether {@code file} provably escapes {@code repoRoot} — pure path math, no FS access. {@code jcma
     * serve} is pinned to one repo, so a path that resolves outside it (an absolute sibling, or a {@code
     * ../}-escape) can only be a cross-repo target the tools can't honestly answer. A cwd-relative
     * in-repo path resolves <em>under</em> the root and never escapes, so existing position-mode callers
     * are unaffected.
     */
    static boolean escapesRepo(Path repoRoot, String file) {
        Path repoAbs = repoRoot.toAbsolutePath().normalize();
        Path p = Path.of(file);
        Path probe = (p.isAbsolute() ? p : repoAbs.resolve(p)).normalize();
        return !probe.startsWith(repoAbs);
    }

    /**
     * Whether a {@code grep_java} {@code glob} escapes {@code repoRoot}, decided on its leading literal
     * segments (everything before the first wildcard {@code * ? [ {}, trimmed back to the last {@code /}).
     * A wholly literal glob is its own prefix; a wildcard-leading glob ({@code **}{@code /*Test.java}) has
     * no literal prefix and never escapes. Examples: {@code ../nxcode/**} → {@code true}; {@code
     * src/main/**} → {@code false}.
     */
    static boolean globEscapesRepo(Path repoRoot, String glob) {
        int firstWildcard = -1;
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == '{') {
                firstWildcard = i;
                break;
            }
        }
        String prefix;
        if (firstWildcard < 0) {
            prefix = glob; // wholly literal — its own prefix
        } else {
            int lastSlash = glob.lastIndexOf('/', firstWildcard);
            if (lastSlash < 0) {
                return false; // wildcard-leading: no literal directory prefix
            }
            prefix = glob.substring(0, lastSlash);
        }
        return !prefix.isEmpty() && escapesRepo(repoRoot, prefix);
    }

    /** The boundary refusal: a clear, remedy-bearing message for a path that escapes the served repo. */
    static ToolResult outsideRepoHint(Path repoRoot, String shownPath) {
        Path repoAbs = repoRoot.toAbsolutePath().normalize();
        return ToolResult.error("`" + shownPath + "` is outside the indexed repo `" + repoAbs
                + "` — jcma serves only the repo it was started in, so its tools can't navigate other "
                + "repositories. Start a separate `jcma serve` rooted there.");
    }

    /** The declaration kinds worth filtering on, as a JSON enum (matches {@link SymbolKind} names). */
    static JsonValue.JsonArray kindEnum() {
        SymbolKind[] kinds = {
            SymbolKind.CLASS, SymbolKind.INTERFACE, SymbolKind.ENUM, SymbolKind.RECORD,
            SymbolKind.ANNOTATION, SymbolKind.METHOD, SymbolKind.CONSTRUCTOR, SymbolKind.FIELD,
            SymbolKind.ENUM_CONSTANT
        };
        List<JsonValue> names = new ArrayList<>(kinds.length);
        for (SymbolKind k : kinds) {
            names.add(JsonValue.of(k.name()));
        }
        return new JsonValue.JsonArray(names);
    }

    /** The integer member at {@code key}, or {@code null} if absent / JSON {@code null}. */
    static Integer optInt(JsonObject obj, String key) {
        JsonValue v = obj.get(key);
        if (v == null || v instanceof JsonNull) {
            return null;
        }
        return v.asInt();
    }

    /** The boolean member at {@code key}, or {@code dflt} if absent / JSON {@code null}. */
    static boolean optBool(JsonObject obj, String key, boolean dflt) {
        JsonValue v = obj.get(key);
        if (v == null || v instanceof JsonNull) {
            return dflt;
        }
        return v.asBoolean();
    }
}

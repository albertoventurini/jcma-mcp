package jcma.response;

import jcma.index.EdgeType;
import jcma.index.Symbol;
import jcma.resolve.Definition;
import jcma.resolve.Hierarchy;
import jcma.resolve.HierarchyNode;
import jcma.resolve.Ref;
import jcma.resolve.ReferenceGroup;
import jcma.resolve.References;
import jcma.resolve.UnconfirmedRef;
import jcma.response.ToolResult.Fragment;
import jcma.response.ToolResult.LineMatchFragment;
import jcma.response.ToolResult.RefGroupFragment;
import jcma.response.ToolResult.RefLine;
import jcma.response.ToolResult.SymbolFragment;
import jcma.response.ToolResult.TextFragment;
import jcma.response.ToolResult.UnconfirmedTailFragment;
import jcma.session.TextHit;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Pure, stateless shaping of the M1 resolve outputs into {@link ToolResult.Fragment}s (PRD principle
 * #4: context-bearing answers — FQN/signature + {@code file:line} + snippet). No truncation here; the
 * token-bounding half is {@link BudgetPolicy}.
 *
 * <p>Display degrades via {@link #display}, mirroring {@code EdgeResolver.display}: a symbol shows its
 * precomputed {@code signature}, else the moniker with a leading {@code ~} phantom-marker stripped.
 * Monikers are SCIP-style and build-only — never parsed back to FQN/kind. {@code kind} is carried only
 * on the {@link #symbol} path ({@code SymbolKind} lives on {@link Symbol}, not the resolve shapes).
 */
public final class Shaping {

    /** Uniform location for a target with no project source (a dependency jar / the JDK). */
    static final String EXTERNAL = "external (jar/JDK)";

    private Shaping() {}

    /**
     * Signature if non-null, else the fallback moniker with a leading {@code ~} phantom-marker
     * stripped. A synthetic node's signature carries an encoded marker suffix, expanded here (the
     * single display funnel) so a synthetic node is never shown without its label (plan §Surfacing).
     */
    static String display(String signature, String fallbackMoniker) {
        if (signature != null) {
            return jcma.index.SyntheticSymbol.render(signature);
        }
        return fallbackMoniker.startsWith("~") ? fallbackMoniker.substring(1) : fallbackMoniker;
    }

    /**
     * A {@code Symbol} (the only kind-bearing path): FQN/signature + {@code kind} + {@code file:line} +
     * signature. {@code Symbol} carries a {@code fileId}, not a {@link Path}, so the caller resolves it
     * (via the FileTable) and passes it in; a phantom/external symbol has none → {@code null} → the
     * uniform external form. No agent ever sees a raw {@code fileId}.
     */
    public static SymbolFragment symbol(Symbol s, Path file) {
        String location = (file == null || s.isPhantom() || s.range().isNone())
                ? EXTERNAL
                : file + ":" + s.range().startLine();
        return new SymbolFragment(display(s.signature(), s.moniker()), s.kind().name(), location, null);
    }

    /**
     * A {@code grep_java} text-tier hit ({@link TextHit}) → {@link LineMatchFragment}: its
     * {@code file:line:col} location, the kind label, and the matching line. Mirrors {@link #symbol} —
     * a pure, stateless map from the session carrier to the rendered fragment.
     */
    public static LineMatchFragment lineMatch(TextHit h) {
        return new LineMatchFragment(h.file() + ":" + h.line() + ":" + h.col(), h.kind(), h.snippet());
    }

    /**
     * A {@code find_definition} answer: signature + {@code file:line} + declaration snippet. For an
     * external target ({@code file == null} / {@code line == -1}) the location is the uniform external
     * form and the snippet is omitted; the signature is still rendered.
     */
    public static SymbolFragment definition(Definition d) {
        if (d.file() == null || d.line() == -1) {
            return new SymbolFragment(display(d.signature(), d.moniker()), null, EXTERNAL, null);
        }
        String snippet = d.snippet() == null || d.snippet().isEmpty() ? null : d.snippet();
        return new SymbolFragment(display(d.signature(), d.moniker()), null, d.file() + ":" + d.line(), snippet);
    }

    /**
     * A transitive type-hierarchy answer (M2 task-05): a leading {@link TextFragment} header carrying
     * the sacred count (e.g. {@code Subtypes of app.D: 3}, plus a {@code (truncated at N)} marker when
     * the node cap fired), then one {@link SymbolFragment} per node — its signature, kind,
     * {@code file:line} (or the uniform external form), and the relationship in the {@code detail} slot
     * ({@code extends → depth 2}). Reuses {@link SymbolFragment} so the result flows through the budget
     * unchanged. A {@code null} {@code targetDisplay} (position mode) drops the {@code of …} clause.
     */
    public static List<Fragment> hierarchy(String relation, String targetDisplay, Hierarchy.Result result) {
        List<Fragment> out = new ArrayList<>();
        StringBuilder header = new StringBuilder(relation);
        if (targetDisplay != null) {
            header.append(" of ").append(targetDisplay);
        }
        header.append(": ").append(result.nodes().size());
        if (result.truncated()) {
            header.append(" (truncated at ").append(Hierarchy.MAX_NODES).append(')');
        }
        out.add(new TextFragment(header.toString()));
        for (HierarchyNode n : result.nodes()) {
            out.add(hierarchyNode(n));
        }
        return out;
    }

    /** One hierarchy node → a {@link SymbolFragment} with the {@code via}/{@code depth} relationship as its detail. */
    private static SymbolFragment hierarchyNode(HierarchyNode n) {
        String location = (n.file() == null || n.line() < 0) ? EXTERNAL : n.file() + ":" + n.line();
        String detail = relationLabel(n.via()) + " → depth " + n.depth();
        String kind = n.kind() == null ? null : n.kind().name();
        return new SymbolFragment(jcma.index.SyntheticSymbol.render(n.signature()), kind, location, detail);
    }

    /** The lower-case edge-keyword label for a hierarchy {@code via} edge ({@code extends}/{@code implements}/…). */
    private static String relationLabel(EdgeType via) {
        return switch (via) {
            case EXTENDS -> "extends";
            case IMPLEMENTS -> "implements";
            case OVERRIDES -> "overrides";
            default -> via.name().toLowerCase();
        };
    }

    /** One confirmed reference group: "called from {@code X}" + a {@code file:line  snippet} per site. */
    public static RefGroupFragment refGroup(ReferenceGroup g) {
        List<RefLine> lines = new ArrayList<>(g.refs().size());
        for (Ref r : g.refs()) {
            lines.add(new RefLine(r.file() + ":" + r.range().startLine(), r.snippet()));
        }
        return new RefGroupFragment(display(g.enclosingSignature(), g.enclosingMoniker()), lines);
    }

    /**
     * A {@code find_references} answer: a {@code Total refs: N across M files} header (the sacred count,
     * always first), one {@link RefGroupFragment} per group, then an {@link UnconfirmedTailFragment}
     * iff there is a non-exhaustive tail. Single-sourced from {@link #referenceSection} +
     * {@link #unconfirmedTail} so the multi-target tool path (one section per declaration, one shared
     * tail) reuses the very same assembly.
     */
    public static List<Fragment> references(References refs) {
        List<Fragment> out = new ArrayList<>(referenceSection(referenceHeader(refs), refs));
        unconfirmedTail(refs).ifPresent(out::add);
        return out;
    }

    /** The {@code Total refs: N across M files} header for {@code refs} (the sacred count). */
    public static String referenceHeader(References refs) {
        int total = 0;
        Set<String> files = new LinkedHashSet<>();
        for (ReferenceGroup g : refs.groups()) {
            total += g.refs().size();
            for (Ref r : g.refs()) {
                files.add(r.file().toString());
            }
        }
        return refsHeader(total, files.size());
    }

    /** A {@code headerText} {@link TextFragment} followed by one {@link RefGroupFragment} per group (no tail). */
    public static List<Fragment> referenceSection(String headerText, References refs) {
        List<Fragment> out = new ArrayList<>();
        out.add(new TextFragment(headerText));
        for (ReferenceGroup g : refs.groups()) {
            out.add(refGroup(g));
        }
        return out;
    }

    /** The non-exhaustive {@link UnconfirmedTailFragment} for {@code refs}, or empty when the set is exhaustive. */
    public static Optional<UnconfirmedTailFragment> unconfirmedTail(References refs) {
        if (!refs.hasUnconfirmedTail()) {
            return Optional.empty();
        }
        List<String> lines = new ArrayList<>(refs.unconfirmed().size());
        for (UnconfirmedRef u : refs.unconfirmed()) {
            lines.add(u.file() + ":" + u.range().startLine() + "  " + u.snippet() + "  [" + u.cause() + "]");
        }
        return Optional.of(new UnconfirmedTailFragment(refs.unconfirmed().size(), lines));
    }

    /** The always-present total header: {@code Total refs: N across M files}. */
    static String refsHeader(int totalRefs, int fileCount) {
        return "Total refs: " + totalRefs + " across " + fileCount + (fileCount == 1 ? " file" : " files");
    }
}

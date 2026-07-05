package jcma.engine;

import java.nio.file.Path;
import java.util.List;

/**
 * The declaration a use-site resolved to (the edge's {@code dst}) — engine-neutral facts only. The
 * declaration site ({@code declFile}:{@code declLine}:{@code declCol}, via {@code AssociableToAST.toAst()})
 * is how {@code jcma.resolve} bridges back to the graph node's moniker; when the target lives in a
 * jar/JDK (no project source) {@code declFile} is {@code null} and {@code declLine}/{@code declCol} are
 * {@code -1}, and the {@code fqn}/{@code signature}/{@code kind} drive a phantom node instead.
 *
 * @param fqn       fully-qualified name (no parameter list), best-effort
 * @param signature human-readable signature (FQN + params), or the FQN when the kind has none
 * @param declFile  declaring source file, or {@code null} if external (jar/JDK)
 * @param declLine  1-based declaration start line, or {@code -1} if external/unknown
 * @param declCol   1-based declaration start column, or {@code -1} if external/unknown; with
 *                  {@code declLine} it pins the start position so the moniker bridge attributes by
 *                  column-precise containment (else a same-line member shadows its enclosing type)
 * @param kind      the resolved declaration's kind
 * @param synthetic non-{@code null} when the target is a <b>synthetic</b> (code-generated) member — the
 *                  moniker bridge mints its moniker from the real ancestor type ({@code declFile}/
 *                  {@code declLine}/{@code declCol} point at that <em>real</em> type) plus this carrier,
 *                  via the same {@code SyntheticMonikers} the indexer uses; {@code null} otherwise
 */
public record ResolvedTarget(String fqn, String signature, Path declFile, int declLine, int declCol,
        DeclKind kind, Synthetic synthetic) {

    /**
     * The synthetic-member facts the moniker bridge needs beyond the real ancestor type's site: the
     * chain of <em>synthetic</em> enclosing types from that real type down to the member ({@code
     * typePath}, e.g. {@code [ABuilder]} for a builder's fluent setter; empty for a member injected
     * directly into a real type), the member's simple {@code name}, and its generics-erased parameter
     * types.
     */
    public record Synthetic(List<String> typePath, String name, List<String> erasedParams) {
        public Synthetic {
            typePath = List.copyOf(typePath);
            erasedParams = List.copyOf(erasedParams);
        }
    }

    /** A non-synthetic target — the common case; {@code synthetic} is {@code null}. */
    public ResolvedTarget(String fqn, String signature, Path declFile, int declLine, int declCol,
            DeclKind kind) {
        this(fqn, signature, declFile, declLine, declCol, kind, null);
    }
}

package jcma.engine;

/**
 * One resolved (or safe-degraded) <em>member</em> dependency of a declared type, as produced by the
 * whole-file {@link JavaParserEngine#resolveFileMemberDependencies} pass behind the QA
 * {@code resolve-file} surface. The member sibling of {@link TypeDependency}: it keeps the type-only
 * contract of {@code TypeDependency} clean while the QA member axis grows here. It now covers method
 * calls and the member side of method references, constructors ({@code new X(..)} / {@code X::new},
 * as {@code declType#<init>(params)} MEMBERREF), and field / enum-constant uses (as
 * {@code declType#field} FIELDREF).
 *
 * <ul>
 *   <li>{@code relation} — {@code "MEMBERREF"} (a method invocation, the member side of a method
 *       reference, or a constructor {@code new}/{@code ::new}) or {@code "FIELDREF"} (a field or
 *       enum-constant use).</li>
 *   <li>{@code ownerFqn} — the canonical FQN of the <em>immediately enclosing</em> declared type the
 *       use-site belongs to (same enclosing-type rule the type axis uses).</li>
 *   <li>{@code descriptor} — when {@code resolved}: the erased {@code declTypeFqn#name(erasedParam,…)}
 *       of the resolved method-like ({@code <init>} for a constructor, full erased param list so
 *       overloads stay distinct), or {@code declTypeFqn#field} for a field (no params). Otherwise the
 *       unresolved use-site's simple name (a safe-degraded miss, never a guessed FQN).</li>
 *   <li>{@code resolved} — whether the use-site bound to a member declaration.</li>
 * </ul>
 */
public record MemberDependency(String relation, String ownerFqn, String descriptor, boolean resolved) {

    /** The {@code MEMBERREF} relation label (method call / method-reference member side / constructor). */
    public static final String MEMBERREF = "MEMBERREF";

    /** The {@code FIELDREF} relation label (a field or enum-constant use, as {@code declType#field}). */
    public static final String FIELDREF = "FIELDREF";

    /**
     * The {@code MEMBERREF_SYNTHETIC} label — a method/constructor use whose resolved declaration is a
     * <em>synthetic</em> (e.g. Lombok-generated) member, injected with no source body by
     * {@link SyntheticAugmentation}. Byte-identical to {@link #MEMBERREF} except for the label, so the
     * QA comparator's member headline is label-blind while a synthetic-vs-real slice keys on this label.
     */
    public static final String MEMBERREF_SYNTHETIC = "MEMBERREF_SYNTHETIC";

    /**
     * The {@code MEMBERREF_IMPLICIT} label — a method/constructor use whose resolved declaration is a
     * <em>language-mandated</em> implicit member (a Java record's component accessor or canonical
     * constructor), which JavaSymbolSolver does not materialize cross-file. Byte-identical to
     * {@link #MEMBERREF} except for the label — the QA member headline is label-blind (unions
     * {@code MEMBERREF ∪ MEMBERREF_SYNTHETIC ∪ MEMBERREF_IMPLICIT}); a distinct slice keys on this label.
     */
    public static final String MEMBERREF_IMPLICIT = "MEMBERREF_IMPLICIT";

    /** The {@code FIELDREF_SYNTHETIC} label — a field/enum-constant use whose resolved declaration is synthetic. */
    public static final String FIELDREF_SYNTHETIC = "FIELDREF_SYNTHETIC";
}

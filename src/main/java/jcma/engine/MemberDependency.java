package jcma.engine;

/**
 * One resolved (or safe-degraded) <em>member</em> dependency of a declared type, as produced by the
 * whole-file {@link JavaParserEngine#resolveFileMemberDependencies} pass behind the QA
 * {@code resolve-file} surface. The member sibling of {@link TypeDependency}: it keeps the type-only
 * contract of {@code TypeDependency} clean while the QA member axis (method calls + the member side of
 * method references, later ctors/fields/overrides) grows here.
 *
 * <ul>
 *   <li>{@code relation} — {@code "MEMBERREF"} (a method invocation or the member side of a method
 *       reference in the type's body).</li>
 *   <li>{@code ownerFqn} — the canonical FQN of the <em>immediately enclosing</em> declared type the
 *       use-site belongs to (same enclosing-type rule the type axis uses).</li>
 *   <li>{@code descriptor} — the erased {@code declTypeFqn#name(erasedParam,…)} of the resolved method
 *       when {@code resolved} (the declaring type, full erased param list — so overloads stay distinct);
 *       otherwise the unresolved use-site's simple name (a safe-degraded miss, never a guessed FQN).</li>
 *   <li>{@code resolved} — whether the use-site bound to a method declaration.</li>
 * </ul>
 */
public record MemberDependency(String relation, String ownerFqn, String descriptor, boolean resolved) {

    /** The {@code MEMBERREF} relation label (method call / method-reference member side). */
    public static final String MEMBERREF = "MEMBERREF";
}

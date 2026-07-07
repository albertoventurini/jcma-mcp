package jcma.engine;

/**
 * One resolved (or safe-degraded) method-override edge of a declared method, as produced by the
 * whole-file {@link JavaParserEngine#resolveFileOverrides} pass behind the QA {@code resolve-file}
 * surface. The override sibling of {@link MemberDependency} / {@link TypeDependency}: a separate
 * extractor so the type and member axes stay untouched.
 *
 * <ul>
 *   <li>{@code subDescriptor} — the erased {@code declTypeFqn#name(erasedParam,…)} of the overriding
 *       method (the subtype's own declaration).</li>
 *   <li>{@code superDescriptor} — the same descriptor for the direct ancestor method it overrides /
 *       implements (the supertype's declaration). Identical erased-param rendering, so an override edge
 *       is a byte-identical descriptor pair shared with the javac oracle.</li>
 *   <li>{@code resolved} — whether the overriding method resolved. An unresolved method safe-degrades
 *       to a {@code resolved=false} row keyed by its simple name (never a guessed descriptor).</li>
 * </ul>
 */
public record MethodOverride(String subDescriptor, String superDescriptor, boolean resolved) {

    /** The {@code OVERRIDE} relation label (an overrider→overridden method edge). */
    public static final String OVERRIDE = "OVERRIDE";
}

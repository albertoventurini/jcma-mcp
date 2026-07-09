package recordfix;

/**
 * Compact-canonical-constructor conflict-skip: a record whose canonical constructor is written in
 * compact form ({@code Compact { ... }} — no explicit parameter list). {@code SyntheticAugmentation}
 * registers this compact ctor at component arity so {@link jcma.synth.RecordProvider} yields to it (no
 * synthetic ctor injected). The accessor {@code a()} stays implicit, so {@code c.a()} is still synthetic.
 */
public record Compact(int a) {
    public Compact {
    }
}

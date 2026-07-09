package recordfix;

/**
 * Yield-to-real: a record that writes its own accessor {@code v()}. {@link jcma.synth.RecordProvider}
 * must NOT synthesize a second {@code v()} (it yields to the explicit one), so a use of {@code v()}
 * binds the real, in-body method — emitted as a plain {@code MEMBERREF}, not {@code MEMBERREF_SYNTHETIC}.
 * The canonical constructor stays implicit (unwritten), so {@code new Explicit(int)} is still synthetic.
 */
public record Explicit(int v) {
    public int v() {
        return v;
    }
}

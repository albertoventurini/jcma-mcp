package recordfix;

/**
 * Same-file accessor use: a record method that calls its own implicit accessor {@code w()}. The
 * augmentation injects {@code w()} into the same compilation unit, so JavaSymbolSolver binds the
 * same-file call natively — the resolving-config twin of {@code Uses.java}'s cross-file binding.
 */
public record SelfUse(int w) {
    int doubled() {
        return w() + w();
    }
}

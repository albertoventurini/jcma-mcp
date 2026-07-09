package recordfix;

/**
 * A plain record: two implicit accessors ({@code x()}, {@code y()}) and an implicit canonical
 * constructor ({@code new Point(int,int)}) — none written in source, all synthesized by
 * {@link jcma.synth.RecordProvider}. The real method {@code sum()} reads the components as fields
 * (FIELDREFs), so {@code Point#x()} / {@code Point#y()} carry no same-file accessor use — their only
 * uses are {@code Uses.java}'s cross-file calls, keeping the reference counts deterministic.
 */
public record Point(int x, int y) {
    int sum() {
        return x + y;
    }
}

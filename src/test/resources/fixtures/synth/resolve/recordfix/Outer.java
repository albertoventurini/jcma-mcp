package recordfix;

/** A record nested inside another type — proves the synthesis path handles a non-top-level record. */
public class Outer {
    public record Inner(int n) {}
}

package recordfix;

/**
 * Cross-file uses of the record fixtures' implicit members: accessor calls ({@code p.x()}, {@code
 * p.y()}), a canonical-constructor call ({@code new Point(1, 2)}), the yield-to-real explicit accessor
 * ({@code v()}), the compact/full conflict-skip accessors, and the nested record. Each is a use-site
 * the resolve half must bind to a synthesized (or, for Explicit, the real) member.
 */
public class Uses {

    void usePoint() {
        Point p = new Point(1, 2);
        int a = p.x();
        int b = p.y();
        int s = p.sum();
    }

    void useExplicit() {
        int v = new Explicit(3).v();
    }

    void useCompact() {
        int a = new Compact(1).a();
    }

    void useFull() {
        int a = new Full(1).a();
    }

    void useNested() {
        int n = new Outer.Inner(5).n();
    }

    void useNamed() {
        String l = new Named("x").label();
    }
}

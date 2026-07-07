package ov;

/**
 * Overrides three ancestor methods: a directly-implemented interface method, an abstract superclass
 * method, and a bounded-generic superclass method — the last exercising erased-parameter override
 * matching ({@code <T extends Number>} → {@code java.lang.Number} on both the sub and super descriptors).
 */
public class Circle extends AbstractShape implements Shape {

    @Override
    public double area() {
        return 0;
    }

    @Override
    void describe() {
    }

    @Override
    <T extends Number> T pick(T a) {
        return a;
    }
}

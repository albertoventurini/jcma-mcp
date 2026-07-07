package ov;

/** An abstract intermediary: it declares its own abstract method and a bounded-generic method. */
public abstract class AbstractShape implements Shape {

    abstract void describe();

    <T extends Number> T pick(T a) {
        return a;
    }
}

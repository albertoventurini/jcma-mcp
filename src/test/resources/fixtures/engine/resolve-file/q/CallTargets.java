package q;

/**
 * Method-call targets that stress the MEMBERREF descriptor: two overloads (int vs String), a generic
 * method (its bound-erased param), a varargs (an array param), a plain array param, an inherited method
 * (declared in {@link CallBase}), and a static method referenced only via a method reference. All
 * intra-fixture, so resolution needs no classpath.
 */
public class CallTargets extends CallBase {

    void f(int x) {}

    void f(String s) {}

    <T extends Number> void g(T value) {}

    void h(String... parts) {}

    void arr(int[] xs) {}

    static void stat(String s) {}
}

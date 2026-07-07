package ov;

/**
 * An anonymous class overriding an interface method. Its override has no navigable declaring-type FQN
 * (javac renders it empty; JavaParser gives it a synthetic {@code Anonymous-…} name), so the override
 * axis must skip it on both sides rather than emit a descriptor the two sides can't agree on. The
 * enclosing {@code make()} overrides nothing, so this file yields no override edges at all.
 */
public class AnonUser {

    Shape make() {
        return new Shape() {
            @Override
            public double area() {
                return 1;
            }
        };
    }
}

package q;

/**
 * Constructor overloads (int vs String): {@code new CtorTargets(1)} and {@code new CtorTargets("s")}
 * render distinct {@code #<init>(...)} descriptors, proving overload discrimination on the ctor axis.
 */
public class CtorTargets {

    CtorTargets(int x) {}

    CtorTargets(String s) {}
}

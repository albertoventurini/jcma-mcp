package q;

import java.util.function.Consumer;

/**
 * Invokes each {@link CallTargets} method (exercising overload / generic / varargs / array / inherited
 * descriptors) and — via a {@code CallTargets::stat} method reference — the member side of a method
 * reference. {@code stat} is never called directly, so its descriptor is emitted solely from the
 * reference, independently exercising the member-reference path.
 */
public class Caller {

    void call(CallTargets t) {
        t.f(1);                 // f(int)
        t.f("s");               // f(java.lang.String) — the second overload
        t.g(3);                 // <T extends Number> g(T) -> java.lang.Number
        t.h("a", "b");          // h(String...) -> java.lang.String[]
        t.arr(new int[] {1});   // arr(int[])
        t.inherited();          // declared in CallBase — attributes to the declaring supertype
    }

    Consumer<String> ref() {
        return CallTargets::stat;  // member side of a method reference -> q.CallTargets#stat(java.lang.String)
    }
}

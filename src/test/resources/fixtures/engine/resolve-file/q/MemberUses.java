package q;

import java.util.function.Function;

/**
 * Exercises the constructor and field member axes behind {@code resolve-file} (Task 2): constructor
 * overloads (int vs String), a base-class ctor, a {@code CtorRef::new} reference, instance/static/
 * inherited field reads and writes, an enum-constant reference, and local/parameter references that
 * must NOT emit a {@code FIELDREF} (the exclusion guard). All intra-fixture, so resolution needs no
 * classpath.
 */
public class MemberUses extends FieldBase {

    void ctors() {
        new CtorTargets(1);       // q.CtorTargets#<init>(int)
        new CtorTargets("s");     // q.CtorTargets#<init>(java.lang.String) — the second overload
        new CtorBase();           // q.CtorBase#<init>() — a base-class ctor
    }

    Function<String, CtorRef> ctorRef() {
        // A constructor reference: JavaParser 3.28.2 cannot resolve `X::new` (throws "Constructor calls
        // not yet resolvable"), so this safe-degrades to a miss — never a guessed descriptor.
        return CtorRef::new;
    }

    void fields(FieldTargets t, int param) {
        t.count = 1;              // FIELDREF -> q.FieldTargets#count (write, FieldAccessExpr)
        int read = t.count;       // FIELDREF -> q.FieldTargets#count (read, FieldAccessExpr) — dedups
        FieldTargets.total = 2;   // FIELDREF -> q.FieldTargets#total (static field)
        inheritedField = read;    // FIELDREF -> q.FieldBase#inheritedField (inherited -> declaring supertype)
        Color c = Color.RED;      // FIELDREF -> q.Color#RED (enum constant)
        int x = param;            // param -> NO FIELDREF (exclusion guard)
    }
}

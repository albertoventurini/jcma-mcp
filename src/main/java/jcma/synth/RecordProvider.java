package jcma.synth;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The only record-aware code in jcma: a Java record's components → the members the language
 * implicitly synthesizes — a public accessor per component ({@code r.component()}) and the canonical
 * constructor ({@code new R(...)}). JavaSymbolSolver never materializes these, so without this a use
 * of a record accessor or canonical constructor safe-degrades to unconfirmed. Everything else in the
 * synthetic platform is generic and registry-gated, so records need no core change (plan Task 1).
 *
 * <p>The simplest possible provider: the accessor name is the component name, the canonical
 * constructor's parameter types are the component types in order, all public, no annotation nuance.
 * The gate is purely structural ({@link TypeContext#isRecord()}) — records are core language, so
 * there is no import gate. Conflict-skip is faithful to the language: an explicit accessor is yielded
 * to, and a record that declares its own canonical constructor (compact or full) is yielded to.
 *
 * <p>{@code "record"} is the {@code inducingAnnotation} label — a sentinel, the field repurposed
 * exactly as Lombok uses annotation names, so the agent sees the real lever. Accessors anchor on
 * their component ({@link Target#field}); the canonical constructor on the type ({@link Target#type}).
 */
public final class RecordProvider implements SyntheticMemberProvider {

    /** The label recorded as the inducing "annotation" — a sentinel marking a language-implicit member. */
    static final String INDUCING = "record";

    @Override
    public List<SyntheticMember> membersFor(TypeContext type) {
        if (!type.isRecord()) {
            return List.of();
        }
        List<SyntheticMember> out = new ArrayList<>();
        List<String> componentTypes = new ArrayList<>(type.components().size());
        for (FieldInfo c : type.components()) {
            componentTypes.add(c.type());
            // accessor: name = component name, arity 0, returns the component type; yield to an explicit one.
            if (!type.hasMember(c.name(), 0)) {
                out.add(SyntheticMember.method(c.name(), c.type(), List.of(), Set.of(),
                        INDUCING, Target.field(c.name())));
            }
        }
        // canonical constructor: component types in order; yield to a written canonical ctor (compact/full).
        if (!type.hasMember(type.typeName(), componentTypes.size())) {
            out.add(SyntheticMember.constructor(type.typeName(), componentTypes, INDUCING, Target.type()));
        }
        return out;
    }
}

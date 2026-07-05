package jcma.index;

import java.util.List;
import jcma.synth.Signatures;

/**
 * The one place a synthetic member's {@link Moniker} is minted — shared by the <b>index half</b> (the
 * {@code Indexer}, when it emits synthetic {@link Symbol} nodes) and the <b>resolve half</b> (the
 * moniker bridge, when a resolved use of a synthetic member is mapped back to its declaration). Both
 * calling the same function is the moniker-consistency invariant (plan §Key invariants): an
 * index-time node and a resolve-time target for the same member produce the identical moniker, so a
 * confirmed edge lands on the right node.
 *
 * <p>Parameter types are erased of generics before they enter a moniker — the amended PRD §11 scheme
 * (a project symbol's identity is built from written types, generics erased), matching how a real
 * method/constructor is keyed.
 */
public final class SyntheticMonikers {

    private SyntheticMonikers() {}

    /**
     * The moniker for a synthetic member of {@code kind} named {@code name} (a constructor's name is
     * unused), contained by {@code parentMoniker}, with {@code writtenParamTypes} as written in source.
     */
    public static String moniker(jcma.synth.SyntheticMember.Kind kind, String parentMoniker,
            String name, List<String> writtenParamTypes) {
        List<String> params = Signatures.eraseGenerics(writtenParamTypes);
        return switch (kind) {
            case METHOD -> Moniker.forMethod(parentMoniker, name, params);
            case CONSTRUCTOR -> Moniker.forConstructor(parentMoniker, params);
            case FIELD -> Moniker.forField(parentMoniker, name);
            case TYPE -> Moniker.forType(parentMoniker, name);
        };
    }
}

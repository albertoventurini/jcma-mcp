package jcma.synth;

import java.util.Objects;

/**
 * A hand-written member's signature (name + arity) as seen by a {@link SyntheticMemberProvider} — the
 * input to <b>conflict-skip</b>: a provider must not synthesize a member whose signature already
 * exists in source (faithful to Lombok, which yields to a hand-written getter/constructor). Arity is
 * enough to match Lombok's name-based skip; full type matching is a deliberate v1 simplification. A
 * constructor is carried with {@link #name} equal to the declaring type's simple name.
 *
 * @param name  the member's simple name (a constructor's is the type's simple name)
 * @param arity the parameter count
 */
public record MemberSig(String name, int arity) {

    public MemberSig {
        Objects.requireNonNull(name, "member name");
        if (arity < 0) {
            throw new IllegalArgumentException("arity must be >= 0");
        }
    }
}

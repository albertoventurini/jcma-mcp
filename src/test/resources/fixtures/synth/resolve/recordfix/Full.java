package recordfix;

/**
 * Full-canonical-constructor conflict-skip: a record whose canonical constructor is written in full
 * form (an ordinary {@code ConstructorDeclaration} at component arity). It is captured by
 * {@code SyntheticAugmentation.contextOf} like any real member, so {@link jcma.synth.RecordProvider}
 * yields (no synthetic ctor). The accessor {@code a()} stays implicit.
 */
public record Full(int a) {
    public Full(int a) {
        this.a = a;
    }
}

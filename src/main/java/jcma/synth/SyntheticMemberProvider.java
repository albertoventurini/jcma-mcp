package jcma.synth;

import java.util.List;

/**
 * The extension point: contributes the members a compile-time code generator would add to a type but
 * never writes to source. One implementation per generator ({@link LombokProvider} is the only one
 * jcma ships); adding AutoValue / Immutables / a house annotation is another implementation plus a
 * registration, with <b>no core changes</b> — the neutral {@link TypeContext} / {@link
 * SyntheticMember} types are the whole contract (plan §Extensibility &amp; coupling).
 *
 * <p>A provider must be pure and side-effect-free: same {@link TypeContext} ⇒ same result, so the
 * index and resolve halves, calling it independently, stay in lock-step.
 */
public interface SyntheticMemberProvider {

    /** The synthetic members this provider contributes to {@code type} (empty if it does not apply). */
    List<SyntheticMember> membersFor(TypeContext type);
}

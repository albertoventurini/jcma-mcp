package lombokfix;

/**
 * A plain Java record alongside the Lombok fixture. Its accessor {@code amount()} and canonical
 * constructor are <b>language-mandated</b> implicit members (not generator-synthetic): the oracle
 * detects them via {@code Elements.getOrigin(...) == MANDATED} and labels their uses
 * {@code MEMBERREF_IMPLICIT}, distinct from Lombok's {@code MEMBERREF_SYNTHETIC}.
 */
public record Rec(int amount) {}

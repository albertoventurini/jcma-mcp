package lombokfix;

/**
 * A plain Java record alongside the Lombok fixture. Its accessor {@code amount()} and canonical
 * constructor are <b>language-mandated</b> implicit members (not generator-synthetic), but they are
 * byte-identical to real members, so the oracle labels their uses a plain {@code MEMBERREF} — no
 * distinct implicit label, unlike Lombok's {@code MEMBERREF_SYNTHETIC}. (The implicit provenance lives
 * on jcma's {@code SYNTHETIC} record node, not on the use.)
 */
public record Rec(int amount) {}

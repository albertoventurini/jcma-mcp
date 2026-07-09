package jcma.synth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The set of active {@link SyntheticMemberProvider}s — the single seam both halves of jcma consult
 * generically (neither names Lombok). An <b>empty/disabled</b> registry makes the whole feature a
 * no-op: the index synthesizes nothing and the engine's augmentation injects nothing. That is the
 * one deactivation switch (plan §Extensibility, point 1); core picks the registry, default-on.
 *
 * <p>{@link #membersFor} aggregates across providers and de-duplicates by signature (kind + name +
 * arity / field-or-type name), keeping the first contributor — so two providers (or one provider
 * reached via two annotations) cannot mint the same member twice.
 */
public final class SyntheticMemberRegistry {

    private final List<SyntheticMemberProvider> providers;

    private SyntheticMemberRegistry(List<SyntheticMemberProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    /** A registry over the given providers (order preserved; first wins on a signature clash). */
    public static SyntheticMemberRegistry of(List<SyntheticMemberProvider> providers) {
        return new SyntheticMemberRegistry(providers);
    }

    /** A registry over the given providers (order preserved; first wins on a signature clash). */
    public static SyntheticMemberRegistry of(SyntheticMemberProvider... providers) {
        return new SyntheticMemberRegistry(List.of(providers));
    }

    /** The deactivation switch: an empty registry — both halves become no-ops. */
    public static SyntheticMemberRegistry disabled() {
        return new SyntheticMemberRegistry(List.of());
    }

    /** A registry over just Lombok support (retained for the Lombok-focused tests). */
    public static SyntheticMemberRegistry lombok() {
        return new SyntheticMemberRegistry(List.of(new LombokProvider()));
    }

    /** All built-in providers: Lombok generator support + record language-implicit members. */
    public static SyntheticMemberRegistry builtins() {
        return new SyntheticMemberRegistry(List.of(new LombokProvider(), new RecordProvider()));
    }

    /**
     * The registry core wires by default — {@link #builtins()} unless synthesis is switched off via
     * {@code -Djcma.synthetic=off} (or {@code JCMA_SYNTHETIC=off}). The one deactivation switch, read
     * identically by the index and resolve halves so they never disagree on what to synthesize.
     */
    public static SyntheticMemberRegistry defaultRegistry() {
        String v = System.getProperty("jcma.synthetic",
                System.getenv().getOrDefault("JCMA_SYNTHETIC", "on"));
        return v.equalsIgnoreCase("off") || v.equalsIgnoreCase("false") ? disabled() : builtins();
    }

    /** Whether any provider is active. A disabled registry returns {@code false}. */
    public boolean isEnabled() {
        return !providers.isEmpty();
    }

    /** The synthetic members for {@code type}, aggregated across providers and de-duplicated. */
    public List<SyntheticMember> membersFor(TypeContext type) {
        if (providers.isEmpty()) {
            return List.of();
        }
        Map<String, SyntheticMember> byKey = new LinkedHashMap<>();
        for (SyntheticMemberProvider provider : providers) {
            for (SyntheticMember member : provider.membersFor(type)) {
                byKey.putIfAbsent(key(member), member);
            }
        }
        return new ArrayList<>(byKey.values());
    }

    private static String key(SyntheticMember m) {
        return switch (m.kind()) {
            case METHOD, CONSTRUCTOR -> m.kind() + ":" + m.name() + "/" + m.arity();
            case FIELD -> "FIELD:" + m.name();
            case TYPE -> "TYPE:" + m.name();
        };
    }
}

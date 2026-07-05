package jcma.synth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@link SyntheticMemberRegistry} seam: the deactivation switch (a disabled/empty registry yields
 * nothing) and cross-provider aggregation + de-duplication. Proves a non-Lombok provider works
 * end-to-end with zero core changes (plan §Extensibility test).
 */
class SyntheticMemberRegistryTest {

    private static TypeContext data(String name) {
        return new TypeContext(name, List.of("Data"),
                List.of(new FieldInfo("value", "int", false, false, List.of())),
                List.of(), List.of("lombok.Data"));
    }

    @Test
    void disabledRegistryIsANoOp() {
        SyntheticMemberRegistry registry = SyntheticMemberRegistry.disabled();
        assertFalse(registry.isEnabled());
        assertTrue(registry.membersFor(data("A")).isEmpty(), "a disabled registry synthesizes nothing");
    }

    @Test
    void lombokRegistryIsEnabledAndSynthesizes() {
        SyntheticMemberRegistry registry = SyntheticMemberRegistry.lombok();
        assertTrue(registry.isEnabled());
        assertFalse(registry.membersFor(data("A")).isEmpty());
    }

    /** A tiny throwaway provider (not Lombok) flows through the registry unchanged. */
    @Test
    void aNonLombokProviderWorksThroughTheRegistry() {
        SyntheticMemberProvider house = type -> List.of(
                SyntheticMember.method("describe", "String", List.of(), java.util.Set.of(),
                        "House", Target.type()));
        SyntheticMemberRegistry registry = SyntheticMemberRegistry.of(house);
        var members = registry.membersFor(data("A"));
        assertEquals(1, members.size());
        assertEquals("describe", members.get(0).name());
        assertEquals("House", members.get(0).inducingAnnotation());
    }

    @Test
    void duplicateMembersAcrossProvidersAreDeduped() {
        SyntheticMemberProvider a = type -> List.of(
                SyntheticMember.method("foo", "int", List.of(), java.util.Set.of(), "A", Target.type()));
        SyntheticMemberProvider b = type -> List.of(
                SyntheticMember.method("foo", "int", List.of(), java.util.Set.of(), "B", Target.type()));
        var members = SyntheticMemberRegistry.of(a, b).membersFor(data("A"));
        assertEquals(1, members.size(), "same signature from two providers collapses to one");
        assertEquals("A", members.get(0).inducingAnnotation(), "first provider wins");
    }
}

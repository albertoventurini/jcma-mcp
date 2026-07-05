package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;

import jcma.synth.SyntheticMemberRegistry;

import org.junit.jupiter.api.Test;

/**
 * Behavior-pin for the {@link SyntheticAugmentation} wiring against the JavaParser {@link
 * com.github.javaparser.Processor} SPI — the resolve half's load-bearing assumption. The augmentation
 * is an <em>abstract-class</em> {@code Processor} whose {@code postProcess} hook runs after a parse and
 * mutates the compilation unit; the engine relies on that hook firing (registered as a {@code
 * Supplier<Processor>} on the config) to inject a code generator's members before JavaSymbolSolver
 * runs. If a JavaParser bump renames the hook, changes {@code Processor} to an interface, or stops
 * running post-processors, this fails loudly rather than the whole synthetic-member feature going
 * silently dark (uses resolve as unconfirmed with no error). Sibling of {@link JavaParserEngineLevelTest}.
 */
class SyntheticAugmentationPinTest {

    private static final String DATA_CLASS = """
            import lombok.Data;
            @Data
            class A {
                private int value;
            }
            """;

    private static JavaParser parserWith(SyntheticMemberRegistry registry) {
        ParserConfiguration cfg = new ParserConfiguration();
        cfg.getProcessors().add(() -> new SyntheticAugmentation(registry));
        return new JavaParser(cfg);
    }

    /** The processor fires: a Lombok-enabled registry injects a bodyless {@code getValue()} carrying the marker. */
    @Test
    void enabledRegistryInjectsAMarkedBodylessMember() {
        ParseResult<CompilationUnit> r = parserWith(SyntheticMemberRegistry.lombok()).parse(DATA_CLASS);
        assertTrue(r.isSuccessful(), () -> "the @Data class must parse: " + r.getProblems());
        CompilationUnit cu = r.getResult().orElseThrow();

        MethodDeclaration getter = cu.findAll(MethodDeclaration.class).stream()
                .filter(m -> m.getNameAsString().equals("getValue"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("postProcess did not inject the synthetic getValue()"));

        assertTrue(getter.containsData(SyntheticAugmentation.SYNTHETIC),
                "the injected node carries the SYNTHETIC marker describe() keys synthetic detection on");
        assertFalse(getter.getBody().isPresent(),
                "a synthetic member is bodyless — resolution reads only its declared types");
    }

    /** The one deactivation switch: a disabled registry makes postProcess a no-op — nothing injected. */
    @Test
    void disabledRegistryInjectsNothing() {
        ParseResult<CompilationUnit> r = parserWith(SyntheticMemberRegistry.disabled()).parse(DATA_CLASS);
        assertTrue(r.isSuccessful(), () -> "the @Data class must parse: " + r.getProblems());
        CompilationUnit cu = r.getResult().orElseThrow();

        assertFalse(cu.findAll(MethodDeclaration.class).stream()
                        .anyMatch(m -> m.getNameAsString().equals("getValue")),
                "synthesis off → the augmentation injects no members");
    }
}

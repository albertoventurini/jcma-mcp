package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@link StructuralParser} outline enrichment feeding the synthetic-member platform: the
 * compilation unit's imports, a type's annotation simple names, and each field's textual type
 * (carried on the FIELD {@link Outline#signature()}), modifiers, and field-level annotations.
 */
class StructuralParserOutlineTest {

    private static final String SRC = """
            package fix;

            import lombok.Data;
            import lombok.Getter;

            @Data
            public class Person {
                private final long id;
                @Getter private String name;
                static int COUNT;
                java.util.List<String> tags;
            }
            """;

    private FileOutline parse(Path dir) throws IOException {
        Path file = dir.resolve("Person.java");
        Files.writeString(file, SRC);
        return new StructuralParser().outline(file);
    }

    private static Outline field(Outline type, String name) {
        return type.children().stream()
                .filter(c -> c.kind() == Outline.Kind.FIELD && c.name().equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("no field " + name));
    }

    @Test
    void capturesImports(@TempDir Path dir) throws IOException {
        FileOutline outline = parse(dir);
        assertTrue(outline.imports().contains("lombok.Data"), "imports carried for the provider gate");
        assertTrue(outline.imports().contains("lombok.Getter"));
    }

    @Test
    void capturesTypeAnnotations(@TempDir Path dir) throws IOException {
        Outline type = parse(dir).types().get(0);
        assertEquals("Person", type.name());
        assertTrue(type.annotations().contains("Data"), "type-level @Data captured as a simple name");
    }

    @Test
    void carriesFieldTypeOnSignatureAndModifiers(@TempDir Path dir) throws IOException {
        Outline type = parse(dir).types().get(0);

        Outline id = field(type, "id");
        assertEquals("long", id.signature(), "field type carried on the FIELD signature");
        assertTrue(id.modifiers().contains("final"), "final captured");

        Outline count = field(type, "COUNT");
        assertTrue(count.modifiers().contains("static"), "static captured");

        Outline tags = field(type, "tags");
        assertTrue(tags.signature().contains("List"), "generic field type carried as written");
    }

    @Test
    void capturesFieldLevelAnnotations(@TempDir Path dir) throws IOException {
        Outline type = parse(dir).types().get(0);
        assertTrue(field(type, "name").annotations().contains("Getter"),
                "field-level @Getter captured on the field");
    }
}

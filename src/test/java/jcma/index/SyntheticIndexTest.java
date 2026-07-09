package jcma.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import jcma.synth.SyntheticMemberRegistry;
import org.junit.jupiter.api.Test;

/**
 * Stage 3 — the index half. A {@code @Data} fixture is indexed and the synthetic getter/setter/
 * constructor/Object-method nodes are asserted: their monikers, kinds, containment, the {@link
 * Symbol#SYNTHETIC} flag, field-pointing ranges, and the encoded surfaced marker. Also the
 * deactivation switch (a disabled registry synthesizes nothing).
 */
class SyntheticIndexTest {

    private static final Path ORDER = Path.of("src/test/resources/fixtures/synth/lombokfix/Order.java");
    private static final String PKG = "lombokfix/";

    private final Indexer indexer = new Indexer();

    private static Map<String, Symbol> byMoniker(FileIndex fi) {
        Map<String, Symbol> m = new HashMap<>();
        for (Symbol s : fi.symbols()) {
            m.put(s.moniker(), s);
        }
        return m;
    }

    private static Symbol require(Map<String, Symbol> byMoniker, String moniker) {
        Symbol s = byMoniker.get(moniker);
        assertNotNull(s, "expected a synthetic symbol with moniker " + moniker + " in " + byMoniker.keySet());
        return s;
    }

    @Test
    void dataSynthesizesGettersSettersCtorAndObjectMethods() throws IOException {
        FileIndex fi = indexer.indexFile(0, ORDER);
        Map<String, Symbol> byMoniker = byMoniker(fi);

        Symbol getId = require(byMoniker, PKG + "Order#getId().");
        assertEquals(SymbolKind.METHOD, getId.kind());
        assertEquals(PKG + "Order#", getId.enclosingMoniker(), "contained by the type");
        assertTrue(getId.isSynthetic(), "carries the SYNTHETIC flag");

        assertTrue(byMoniker.containsKey(PKG + "Order#getNote()."));
        assertTrue(byMoniker.containsKey(PKG + "Order#setNote(String)."), "non-final field gets a setter");
        assertFalse(byMoniker.containsKey(PKG + "Order#setId(long)."), "final field gets no setter");
        assertTrue(byMoniker.containsKey(PKG + "Order#<init>(long)."), "@RequiredArgsConstructor over final id");
        assertTrue(byMoniker.containsKey(PKG + "Order#equals(Object)."));
        assertTrue(byMoniker.containsKey(PKG + "Order#hashCode()."));
        assertTrue(byMoniker.containsKey(PKG + "Order#canEqual(Object)."));
        assertTrue(byMoniker.containsKey(PKG + "Order#toString()."));

        // a CONTAINS edge from the type to each synthetic member
        assertTrue(fi.edges().stream().anyMatch(e -> e.type() == EdgeType.CONTAINS
                && e.src().equals(PKG + "Order#") && e.dst().equals(PKG + "Order#getId().")),
                "type -> synthetic getter CONTAINS edge");
    }

    @Test
    void syntheticGetterRangePointsAtItsInducingField() throws IOException {
        FileIndex fi = indexer.indexFile(0, ORDER);
        Map<String, Symbol> byMoniker = byMoniker(fi);
        Symbol getId = require(byMoniker, PKG + "Order#getId().");
        Symbol idField = require(byMoniker, PKG + "Order#id.");
        assertEquals(idField.range(), getId.range(),
                "a synthetic getter's range points at the inducing field");
    }

    @Test
    void syntheticSignatureCarriesTheSurfacedMarker() throws IOException {
        FileIndex fi = indexer.indexFile(0, ORDER);
        Symbol getId = require(byMoniker(fi), PKG + "Order#getId().");
        SyntheticSymbol.Marker marker = SyntheticSymbol.parse(getId.signature());
        assertNotNull(marker, "the signature is encoded with a synthetic marker");
        assertEquals("Data", marker.inducingAnnotation());
        assertEquals("field 'id'", marker.anchor());
        String rendered = SyntheticSymbol.render(getId.signature());
        assertTrue(rendered.contains("synthetic (@Data"), "renders a synthetic label: " + rendered);
        assertFalse(rendered.startsWith("~"), "never confused with the phantom marker");
    }

    @Test
    void realFieldsAreNotSynthetic() throws IOException {
        FileIndex fi = indexer.indexFile(0, ORDER);
        Symbol idField = require(byMoniker(fi), PKG + "Order#id.");
        assertFalse(idField.isSynthetic(), "a real declaration is not synthetic");
        assertNull(SyntheticSymbol.parse(idField.signature()), "a real signature has no marker");
    }

    @Test
    void recordSynthesizesAccessorsAndCanonicalConstructor() throws IOException {
        Path point = Path.of("src/test/resources/fixtures/indexer/com/example/shapes/Point.java");
        FileIndex fi = indexer.indexFile(0, point);
        Map<String, Symbol> byMoniker = byMoniker(fi);
        String pkg = "com/example/shapes/";

        Symbol x = require(byMoniker, pkg + "Point#x().");
        assertEquals(SymbolKind.METHOD, x.kind());
        assertTrue(x.isSynthetic(), "record accessor carries the SYNTHETIC flag");
        assertTrue(byMoniker.containsKey(pkg + "Point#y()."), "an accessor per component");

        Symbol ctor = require(byMoniker, pkg + "Point#<init>(int,int).");
        assertEquals(SymbolKind.CONSTRUCTOR, ctor.kind());
        assertTrue(ctor.isSynthetic(), "canonical constructor carries the SYNTHETIC flag");
    }

    @Test
    void disabledRegistrySynthesizesNothing() throws IOException {
        Indexer off = new Indexer(jcma.obs.Metrics.noop(), SyntheticMemberRegistry.disabled());
        FileIndex fi = off.indexFile(0, ORDER);
        for (Symbol s : fi.symbols()) {
            assertFalse(s.isSynthetic(), "no synthetic nodes when disabled: " + s.moniker());
        }
        assertFalse(byMoniker(fi).containsKey(PKG + "Order#getId()."), "getId not synthesized when disabled");
    }
}

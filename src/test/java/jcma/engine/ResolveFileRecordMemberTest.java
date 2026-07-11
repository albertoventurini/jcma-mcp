package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Task 2 (characterization) — the member axis resolves a use of a Java record's <b>implicit</b>
 * members (a component accessor {@code r.component()} and the canonical constructor {@code new R(...)})
 * as a plain {@code MEMBERREF} — byte-identical to a real member; the implicit provenance lives on the
 * record's {@code SYNTHETIC} node ({@code inducingAnnotation == "record"}), not on the use's label.
 *
 * <p>JavaParser resolves a record's implicit members <em>natively</em> only same-file (the file under
 * analysis carries a resolver); a cross-file use reaches into the record's resolver-less source CU and
 * throws (see {@link RecordResolutionCanaryTest}). So the engine adds a localized record-member fallback
 * in the resolve layer: on a failed accessor / canonical-ctor resolve it hand-resolves the member from
 * the record's components. Either way the descriptor is byte-identical to a real member.
 *
 * <p>Fixtures ({@code synth/resolve/recordfix}): {@code record Point(int x, int y)} induces accessors
 * {@code x()}/{@code y()} + a canonical ctor; {@code record Named(String label)} exercises the
 * reference-typed-component ctor descriptor ({@code recordfix.Named#<init>(java.lang.String)}); {@code
 * Uses.java} calls them cross-file; {@code SelfUse.java} same-file. {@code record Explicit(int v)} writes
 * its own {@code v()} — the yield-to-real case (plain {@code MEMBERREF}); {@code Compact}/{@code Full}
 * write a canonical ctor. No annotation, no jar: records are core language.
 */
class ResolveFileRecordMemberTest {

    private static final Path DIR = Path.of("src/test/resources/fixtures/synth/resolve");

    private static JavaParserEngine engine() {
        return new JavaParserEngine(Workspace.ofSourceRoot(DIR)); // default-on synthesis
    }

    /** Resolved member deps rendered as a stable {@code RELATION owner -> descriptor} set. */
    private static Set<String> resolvedMembers(List<MemberDependency> deps) {
        return deps.stream()
                .filter(MemberDependency::resolved)
                .map(d -> d.relation() + " " + d.ownerFqn() + " -> " + d.descriptor())
                .collect(Collectors.toSet());
    }

    @Test
    void recordAccessorAndCanonicalCtorCallsResolveAsMemberref() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordfix/Uses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // p.x() / p.y() bind the implicit accessors → plain MEMBERREF (the cross-file record-member
        // fallback still resolves; the implicit provenance stays on the SYNTHETIC record node, not here).
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Point#x()"),
                "record accessor call must resolve as MEMBERREF: " + got);
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Point#y()"),
                "record accessor call must resolve as MEMBERREF: " + got);
        // new Point(1, 2) binds the implicit canonical constructor → plain MEMBERREF.
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Point#<init>(int,int)"),
                "canonical constructor call must resolve as MEMBERREF: " + got);
    }

    @Test
    void referenceTypedComponentCtorDescriptorErasesToFqn() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordfix/Uses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // new Named("x") — the reference-typed-component canonical ctor: the descriptor's param must be
        // the FQN-erased java.lang.String, not a bare "String" (the one implementation risk in the plan).
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Named#<init>(java.lang.String)"),
                "reference-typed-component canonical ctor must key on the erased FQN: " + got);
        // .label() — its reference-typed accessor, plain MEMBERREF.
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Named#label()"),
                "reference-typed-component accessor must resolve as MEMBERREF: " + got);
    }

    @Test
    void explicitAccessorYieldsToTheRealMember() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordfix/Uses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // Explicit writes its own v() — jcma must yield to the REAL method; the use is a plain MEMBERREF
        // (the conflict-skip made observable at the resolve layer).
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Explicit#v()"),
                "explicit accessor use must bind the real member (plain MEMBERREF): " + got);
    }

    @Test
    void compactAndFullAndNestedRecordAccessorsResolveAsMemberref() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordfix/Uses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // Compact/Full write a canonical ctor (yielded to), but their accessors still resolve (MEMBERREF).
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Compact#a()"),
                "compact-record accessor must resolve as MEMBERREF: " + got);
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Full#a()"),
                "full-canonical-ctor record accessor must resolve as MEMBERREF: " + got);
        // The nested record's accessor resolves through the non-top-level path.
        assertTrue(got.contains("MEMBERREF recordfix.Uses -> recordfix.Outer.Inner#n()"),
                "nested-record accessor must resolve as MEMBERREF: " + got);
    }

    @Test
    void sameFileAccessorUseResolvesAsMemberref() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordfix/SelfUse.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // SelfUse.doubled() calls its own w() — resolved NATIVELY by JavaParser (same-file), so it never
        // hits the fallback; it resolves as a plain MEMBERREF like any real accessor.
        assertTrue(got.contains("MEMBERREF recordfix.SelfUse -> recordfix.SelfUse#w()"),
                "same-file record accessor use must resolve as MEMBERREF: " + got);
    }

    @Test
    void chainedRecordAccessorResolvesAsMemberref() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordchain/ChainUses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // business.coordinates().get().latitude(): coordinates() → Optional<Coordinates>, .get() →
        // Coordinates (a record), .latitude() its accessor. The terminal accessor is reached through an
        // Optional-chain receiver — one of the ~20 in-repo chained misses this feature targets — and now
        // resolves cross-file as a plain MEMBERREF.
        assertTrue(got.contains("MEMBERREF recordchain.ChainUses -> recordchain.Coordinates#latitude()"),
                "chained record accessor (Optional.get() receiver) must resolve as MEMBERREF: " + got);
        // Regression guard: the intermediate direct accessor coordinates() (resolvable even pre-fix).
        assertTrue(got.contains("MEMBERREF recordchain.ChainUses -> recordchain.Business#coordinates()"),
                "intermediate direct accessor must resolve as MEMBERREF: " + got);
    }

    @Test
    void varLocalRecordAccessorResolvesAsMemberref() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("recordchain/ChainUses.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // var first = h.events().getFirst(); first.displayName(): events() → List<Event>, .getFirst() →
        // Event (a record), and the `var` local binds Event, so first.displayName() is its accessor. The
        // terminal accessor is reached through a `var` receiver — the other in-repo miss class — and now
        // resolves cross-file as a plain MEMBERREF.
        assertTrue(got.contains("MEMBERREF recordchain.ChainUses -> recordchain.Event#displayName()"),
                "var-local record accessor must resolve as MEMBERREF: " + got);
        // Regression guard: the intermediate direct accessor events() (resolvable even pre-fix).
        assertTrue(got.contains("MEMBERREF recordchain.ChainUses -> recordchain.Holder#events()"),
                "intermediate direct accessor must resolve as MEMBERREF: " + got);
    }
}

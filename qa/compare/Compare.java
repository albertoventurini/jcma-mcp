import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * The accuracy comparator + markdown report for the jcma dependency-resolution QA harness. Run as a
 * JDK single-file source-launch:
 * <pre>
 *   java Compare.java &lt;oracle.tsv&gt; &lt;jcma.tsv&gt; &lt;repo-types.txt&gt; &lt;perf.properties&gt; \
 *                     &lt;report.md&gt; &lt;diffs.tsv&gt; &lt;repoName&gt;
 * </pre>
 *
 * <p>Both TSVs are {@code RELATION<TAB>owner<TAB>dep} rows (the oracle is the javac AST truth, jcma
 * is {@code jcma resolve-file} output; jcma {@code UNRESOLVED} rows are counted as diagnostics but
 * excluded from scoring — an unresolved mention is simply not in jcma's set, i.e. a miss). For each
 * relation ({@code SUPERTYPE}, {@code TYPEREF}) it reports recall/precision, partitioned into
 * <b>intra-repo</b> (the dep is a repo-declared type, per {@code repo-types.txt}) — the headline
 * correctness signal — and <b>external</b> (JDK/library, classpath-dependent). Per-owner diffs go to
 * {@code diffs.tsv} for spot-checking; performance numbers come from {@code perf.properties}.
 */
public final class Compare {

    /** A directed dependency edge: which type depends on which, under a relation + partition. */
    private record Edge(String owner, String dep) {}

    /**
     * A compact per-axis summary for the Overview table: the axis label and its micro {@code {recall,
     * precision}} for the intra-repo and external partitions ({@code ext} is {@code null} for a
     * slice sub-summary, which has no external partition → rendered {@code —}). {@code subs} carries the
     * axis's label-keyed slices (a {@code *_SYNTHETIC} generator slice and/or a {@code *_IMPLICIT}
     * language-implicit slice) as their own sub-summaries, empty for an axis without any. Built from the
     * very sets the detailed section scores, so the two never drift.
     */
    private record AxisSummary(String label, double[] intra, double[] ext, List<AxisSummary> subs) {}

    private static final String[] RELATIONS = {"SUPERTYPE", "TYPEREF"};

    public static void main(String[] args) throws IOException {
        if (args.length != 7) {
            System.err.println("usage: java Compare.java <oracle.tsv> <jcma.tsv> <repo-types.txt> "
                    + "<perf.properties> <report.md> <diffs.tsv> <repoName>");
            System.exit(2);
        }
        Path oracleTsv = Path.of(args[0]);
        Path jcmaTsv = Path.of(args[1]);
        Path repoTypesTxt = Path.of(args[2]);
        Path perfProps = Path.of(args[3]);
        Path reportMd = Path.of(args[4]);
        Path diffsTsv = Path.of(args[5]);
        String repoName = args[6];

        Set<String> repoTypes = new TreeSet<>(readLines(repoTypesTxt));
        List<String[]> oracleRows = readRows(oracleTsv, false);
        long jcmaUnresolved = countUnresolved(jcmaTsv);
        List<String[]> jcmaRows = readRows(jcmaTsv, true);

        Properties perf = new Properties();
        if (Files.exists(perfProps)) {
            try (var in = Files.newInputStream(perfProps)) {
                perf.load(in);
            }
        }

        StringBuilder md = new StringBuilder();
        List<String> diffs = new ArrayList<>();
        diffs.add("relation\tkind\towner\tdep\tpartition");

        md.append("# jcma dependency-resolution QA — ").append(repoName).append("\n\n");
        md.append("Accuracy of `jcma resolve-file` (JavaParser + JavaSymbolSolver, source-level) ")
                .append("against a **javac AST oracle** (full `parse()`+`analyze()` over the same ")
                .append("sources and classpath). Apples-to-apples: both resolve type mentions at the ")
                .append("source level; the comparison is over **erased type-element FQNs**, deduped, ")
                .append("excluding primitives and `java.lang.Object`. Types the oracle sees only via ")
                .append("inference (`var` locals, implicit lambda params — never written in source) are ")
                .append("split out as an *out-of-contract* category, not charged against headline ")
                .append("recall.\n\n");

        appendCoverage(md, oracleRows, jcmaRows, jcmaUnresolved, repoTypes);

        // Each axis emits its detailed section into `details` and returns a compact `AxisSummary`; the
        // Overview (rendered into `md` right after Coverage) is assembled from those same numbers, so the
        // at-a-glance table and the detailed sections can never drift. The detailed sections keep their
        // original order and byte-for-byte content — the refactor only relocates where the numbers show.
        StringBuilder details = new StringBuilder();
        List<AxisSummary> axes = new ArrayList<>();

        for (String relation : RELATIONS) {
            String title = relation.equals("SUPERTYPE")
                    ? "Supertypes (extends/implements)" : "Outgoing type references";
            // Type axis: the dependency IS the partitioned type (identity key) — unchanged behaviour.
            axes.add(appendRelation(details, diffs, relation, title, oracleRows, jcmaRows, repoTypes,
                    Function.identity(), null, null));
        }
        // Member axis (MEMBERREF ∪ MEMBERREF_SYNTHETIC): the dependency is `Type#name(params)` (or
        // `Type#<init>(params)` for a constructor), so intra/external partitions on the DECLARING type
        // (the substring before `#`), not the whole descriptor. The headline unions the synthetic label
        // (label-blind), with a synthetic-vs-real slice keyed on it.
        axes.add(appendRelation(details, diffs, "MEMBERREF", "Member references (calls + constructors + method refs)",
                oracleRows, jcmaRows, repoTypes, Compare::declaringType, "MEMBERREF_SYNTHETIC", "MEMBERREF_IMPLICIT"));
        // Field axis (FIELDREF ∪ FIELDREF_SYNTHETIC): the dependency is `Type#field`, keyed on the
        // DECLARING type just like the member axis (`declaringType` splits on `#` for both forms).
        axes.add(appendRelation(details, diffs, "FIELDREF", "Field references",
                oracleRows, jcmaRows, repoTypes, Compare::declaringType, "FIELDREF_SYNTHETIC", null));
        // Override axis (OVERRIDE): the edge is `subDesc → superDesc`, both `Type#name(params)`. It
        // partitions on the DECLARING type of the *super* method (the override target), so intra =
        // the overridden method is a repo-declared type's — jcma's primary override-navigation signal.
        axes.add(appendRelation(details, diffs, "OVERRIDE", "Method overrides",
                oracleRows, jcmaRows, repoTypes, Compare::declaringType, null, null));
        // Subtype axis (SUBTYPE): the oracle emits no SUBTYPE rows — the truth set is its SUPERTYPE
        // rows transposed (owner=super, dep=sub), restricted to repo-declared supers (the harness only
        // queries repo types, so an external super's repo subtype is out of query scope). jcma's SUBTYPE
        // rows are read straight from its tsv (the index reverse-edge walk). Effectively intra-repo:
        // subtypes are repo-declared, so it partitions identity on the sub FQN.
        List<String[]> oracleWithSubtypes = new ArrayList<>(oracleRows);
        for (String[] r : oracleRows) {
            if (r[0].equals("SUPERTYPE") && repoTypes.contains(r[2])) {
                oracleWithSubtypes.add(new String[] {"SUBTYPE", r[2], r[1]});
            }
        }
        axes.add(appendRelation(details, diffs, "SUBTYPE", "Type subtypes",
                oracleWithSubtypes, jcmaRows, repoTypes, Function.identity(), null, null));

        // Overview before details (computed from the summaries just collected), then the buffered detail.
        appendOverview(md, axes);
        md.append(details);

        appendInferred(md, diffs, oracleRows, jcmaRows, repoTypes);
        appendPerf(md, perf);
        appendMethodNotes(md);

        Files.writeString(reportMd, md.toString());
        Files.write(diffsTsv, diffs);
        System.err.println("compare: wrote " + reportMd + " and " + diffsTsv);
    }

    // ---------------------------------------------------------------- sections

    private static void appendCoverage(StringBuilder md, List<String[]> oracle, List<String[]> jcma,
            long jcmaUnresolved, Set<String> repoTypes) {
        Set<String> oracleOwners = owners(oracle);
        Set<String> jcmaOwners = owners(jcma);
        Set<String> missedOwners = new TreeSet<>(oracleOwners);
        missedOwners.removeAll(jcmaOwners);

        md.append("## Coverage\n\n");
        md.append("| metric | value |\n|---|---|\n");
        md.append("| repo types (declared, from index) | ").append(repoTypes.size()).append(" |\n");
        md.append("| types with ≥1 dependency (oracle) | ").append(oracleOwners.size()).append(" |\n");
        md.append("| types with ≥1 dependency (jcma) | ").append(jcmaOwners.size()).append(" |\n");
        md.append("| oracle owner types jcma never emitted | ").append(missedOwners.size()).append(" |\n");
        md.append("| jcma unresolved type mentions (safe-degraded misses) | ").append(jcmaUnresolved).append(" |\n");
        md.append("\n");
        if (!missedOwners.isEmpty()) {
            md.append("> Owner types present in the oracle but absent from jcma output: `")
                    .append(String.join("`, `", limit(missedOwners, 20))).append("`")
                    .append(missedOwners.size() > 20 ? " …" : "").append("\n\n");
        }
    }

    private static AxisSummary appendRelation(StringBuilder md, List<String> diffs, String relation, String title,
            List<String[]> oracleRows, List<String[]> jcmaRows, Set<String> repoTypes,
            Function<String, String> partitionKey, String syntheticLabel, String implicitLabel) {
        // Headline is label-blind: the base relation ∪ its optional _SYNTHETIC (generator) and _IMPLICIT
        // (language) labels, matched on (owner, descriptor). A label disagreement on a byte-identical
        // member is then a slice difference (below), never a headline miss.
        Set<Edge> oracleAll = edges(oracleRows, relation, syntheticLabel, implicitLabel);
        Set<Edge> jcmaAll = edges(jcmaRows, relation, syntheticLabel, implicitLabel);
        Set<Edge> oIntra = filter(oracleAll, repoTypes, true, partitionKey);
        Set<Edge> jIntra = filter(jcmaAll, repoTypes, true, partitionKey);
        Set<Edge> oExt = filter(oracleAll, repoTypes, false, partitionKey);
        Set<Edge> jExt = filter(jcmaAll, repoTypes, false, partitionKey);

        md.append("## ").append(title).append("\n\n");
        md.append("| partition | oracle | jcma | matched | recall | precision |\n");
        md.append("|---|---|---|---|---|---|\n");
        appendPartitionRow(md, "in-repo", oIntra, jIntra);
        appendPartitionRow(md, "library", oExt, jExt);
        appendPartitionRow(md, "all", oracleAll, jcmaAll);
        List<AxisSummary> subs = new ArrayList<>();
        if (syntheticLabel != null) {
            // Generator-synthetic slice (Lombok): recall/precision over the _SYNTHETIC rows only, keyed on
            // the label (a clean rp, no set-subtraction). Synthetic ⊂ intra by construction → ext null.
            Set<Edge> oSyn = edges(oracleRows, syntheticLabel);
            Set<Edge> jSyn = edges(jcmaRows, syntheticLabel);
            appendPartitionRow(md, "synthetic (generator)", oSyn, jSyn);
            subs.add(new AxisSummary(overviewLabel(relation) + " · synthetic (generator)",
                    rp(oSyn, jSyn), null, List.of()));
        }
        if (implicitLabel != null) {
            // Language-implicit slice (records): a clean rp over the _IMPLICIT rows only. ⊂ intra → ext null.
            Set<Edge> oImpl = edges(oracleRows, implicitLabel);
            Set<Edge> jImpl = edges(jcmaRows, implicitLabel);
            appendPartitionRow(md, "language-implicit", oImpl, jImpl);
            subs.add(new AxisSummary(overviewLabel(relation) + " · language-implicit",
                    rp(oImpl, jImpl), null, List.of()));
        }
        md.append("\n");

        // Macro (per-owner mean) for the headline intra-repo partition.
        double[] macro = macroAverages(oIntra, jIntra);
        md.append(String.format("In-repo **macro** (per-type mean): recall %.1f%%, precision %.1f%% "
                + "over %d owner type(s).%n%n", macro[0] * 100, macro[1] * 100, (int) macro[2]));

        // Worst offenders (intra-repo), by total diff size, and the diff rows.
        Map<String, List<String>> missByOwner = new TreeMap<>();
        Map<String, List<String>> extraByOwner = new TreeMap<>();
        for (Edge e : oIntra) {
            if (!jIntra.contains(e)) {
                missByOwner.computeIfAbsent(e.owner(), k -> new ArrayList<>()).add(e.dep());
                diffs.add(relation + "\tMISS\t" + e.owner() + "\t" + e.dep() + "\tin-repo");
            }
        }
        for (Edge e : jIntra) {
            if (!oIntra.contains(e)) {
                extraByOwner.computeIfAbsent(e.owner(), k -> new ArrayList<>()).add(e.dep());
                diffs.add(relation + "\tEXTRA\t" + e.owner() + "\t" + e.dep() + "\tin-repo");
            }
        }
        // External diffs to the diff file too (not headlined, but spot-checkable).
        for (Edge e : oExt) {
            if (!jExt.contains(e)) {
                diffs.add(relation + "\tMISS\t" + e.owner() + "\t" + e.dep() + "\tlibrary");
            }
        }
        for (Edge e : jExt) {
            if (!oExt.contains(e)) {
                diffs.add(relation + "\tEXTRA\t" + e.owner() + "\t" + e.dep() + "\tlibrary");
            }
        }

        appendWorstOffenders(md, missByOwner, extraByOwner);

        return new AxisSummary(overviewLabel(relation), rp(oIntra, jIntra), rp(oExt, jExt), subs);
    }

    /** Short Overview-row label for a relation, reusing the detailed-section titles in compact form. */
    private static String overviewLabel(String relation) {
        return switch (relation) {
            case "SUPERTYPE" -> "supertypes";
            case "TYPEREF" -> "type refs";
            case "MEMBERREF" -> "members";
            case "FIELDREF" -> "fields";
            case "OVERRIDE" -> "overrides";
            case "SUBTYPE" -> "subtypes";
            default -> relation.toLowerCase();
        };
    }

    /**
     * The at-a-glance dashboard: one micro recall/precision row per axis (intra + external), rendered
     * before the detailed sections but assembled from the same {@link AxisSummary} values those sections
     * scored. Members and fields each add a {@code · synthetic} sub-row (external N/A → {@code —}).
     */
    private static void appendOverview(StringBuilder md, List<AxisSummary> axes) {
        md.append("## Overview\n\n");
        md.append("Per-axis micro recall/precision at a glance — **in-repo** (jcma's headline ")
                .append("correctness signal) and **library** (classpath-dependent). Macro means, worst ")
                .append("offenders, and the full per-type divergence list are in the detailed sections ")
                .append("below and the `*-diffs.tsv`.\n\n");
        md.append("| axis | in-repo R | in-repo P | lib R | lib P |\n");
        md.append("|---|---|---|---|---|\n");
        for (AxisSummary a : axes) {
            appendOverviewRow(md, a);
            for (AxisSummary sub : a.subs()) {
                appendOverviewRow(md, sub);
            }
        }
        md.append("\n");
    }

    private static void appendOverviewRow(StringBuilder md, AxisSummary a) {
        String ext = a.ext() == null
                ? "— | —"
                : String.format("%.1f%% | %.1f%%", a.ext()[0] * 100, a.ext()[1] * 100);
        md.append(String.format("| %s | %.1f%% | %.1f%% | %s |%n",
                a.label(), a.intra()[0] * 100, a.intra()[1] * 100, ext));
    }

    /**
     * The out-of-contract category: dependencies the oracle sees only through an inferred position
     * ({@code var} local / implicit lambda parameter) and never as a written type. jcma's syntactic
     * scan cannot reach these by design, so they are reported separately and excluded from headline
     * recall. "inferred-only" = TYPEREF_INFERRED minus TYPEREF (a dep also written somewhere is already
     * covered by the syntactic headline, so it is not a gap).
     */
    private static void appendInferred(StringBuilder md, List<String> diffs, List<String[]> oracleRows,
            List<String[]> jcmaRows, Set<String> repoTypes) {
        Set<Edge> inferred = edges(oracleRows, "TYPEREF_INFERRED");
        Set<Edge> syntactic = edges(oracleRows, "TYPEREF");
        Set<Edge> inferredOnly = new TreeSet<>(Comparator.comparing(Edge::owner).thenComparing(Edge::dep));
        for (Edge e : inferred) {
            if (!syntactic.contains(e)) {
                inferredOnly.add(e);
            }
        }
        Set<Edge> jcmaTyperef = edges(jcmaRows, "TYPEREF");
        Set<Edge> intraOnly = filter(inferredOnly, repoTypes, true);
        Set<Edge> extOnly = filter(inferredOnly, repoTypes, false);

        md.append("## Inferred-only type references (out of navigation contract)\n\n");
        md.append("Dependencies the javac oracle sees **only** through an inferred position — a `var` ")
                .append("local or an implicit lambda parameter, where the type name is never written in ")
                .append("source. jcma's syntactic occurrence scan (like IntelliJ's *Find Usages* on a ")
                .append("type) does not surface these by design, so they are reported here separately and ")
                .append("are **not** part of the headline recall above.\n\n");
        md.append("| partition | inferred-only (oracle) | jcma also reports | coverage |\n");
        md.append("|---|---|---|---|\n");
        appendInferredRow(md, "in-repo", intraOnly, jcmaTyperef);
        appendInferredRow(md, "library", extOnly, jcmaTyperef);
        md.append("\n");

        if (intraOnly.isEmpty()) {
            md.append("No in-repo inferred-only dependencies.\n\n");
            return;
        }
        Map<String, List<String>> byOwner = new TreeMap<>();
        for (Edge e : intraOnly) {
            byOwner.computeIfAbsent(e.owner(), k -> new ArrayList<>()).add(e.dep());
            diffs.add("TYPEREF_INFERRED\tINFERRED_ONLY\t" + e.owner() + "\t" + e.dep() + "\tin-repo");
        }
        md.append("In-repo inferred-only dependencies (owner → inferred dep):\n\n");
        md.append("| owner | inferred-only deps |\n|---|---|\n");
        for (Map.Entry<String, List<String>> en : byOwner.entrySet()) {
            md.append("| `").append(shorten(en.getKey())).append("` | ")
                    .append(fmtDeps(en.getValue())).append(" |\n");
        }
        md.append("\n");
    }

    private static void appendInferredRow(StringBuilder md, String label, Set<Edge> inferredOnly,
            Set<Edge> jcma) {
        long also = inferredOnly.stream().filter(jcma::contains).count();
        double cov = inferredOnly.isEmpty() ? 0.0 : (double) also / inferredOnly.size();
        md.append(String.format("| %s | %d | %d | %.1f%% |%n", label, inferredOnly.size(), also, cov * 100));
    }

    private static void appendWorstOffenders(StringBuilder md, Map<String, List<String>> missByOwner,
            Map<String, List<String>> extraByOwner) {
        Set<String> owners = new TreeSet<>();
        owners.addAll(missByOwner.keySet());
        owners.addAll(extraByOwner.keySet());
        if (owners.isEmpty()) {
            md.append("No in-repo divergences. ✅\n\n");
            return;
        }
        List<String> ranked = new ArrayList<>(owners);
        ranked.sort(Comparator.comparingInt((String o) ->
                missByOwner.getOrDefault(o, List.of()).size()
                        + extraByOwner.getOrDefault(o, List.of()).size()).reversed());
        md.append("Worst in-repo offenders (misses = oracle−jcma, extras = jcma−oracle):\n\n");
        md.append("| owner | misses | extras |\n|---|---|---|\n");
        for (String o : limit(ranked, 15)) {
            md.append("| `").append(shorten(o)).append("` | ")
                    .append(fmtDeps(missByOwner.get(o))).append(" | ")
                    .append(fmtDeps(extraByOwner.get(o))).append(" |\n");
        }
        md.append("\n");
    }

    private static void appendPerf(StringBuilder md, Properties p) {
        if (p.isEmpty()) {
            return;
        }
        md.append("## Performance\n\n");
        md.append("| metric | value |\n|---|---|\n");
        perfRow(md, p, "Cold index (wall, incl. classpath resolve)", "index_wall_s", "s");
        perfRow(md, p, "Cold index (internal parse+persist)", "index_internal_s", "s");
        perfRow(md, p, "Classpath resolve (mvn)", "classpath_resolve_s", "s");
        perfRow(md, p, "Classpath jars", "classpath_jars", "");
        perfRow(md, p, "Indexed LOC", "loc_total", "");
        perfRow(md, p, "Indexed symbols", "symbols", "");
        perfRow(md, p, "Index throughput", "loc_per_s", " LOC/s");
        md.append("| | |\n");
        perfRow(md, p, "resolve-file total (all files)", "resolve_total_s", "s");
        perfRow(md, p, "resolve-file files", "resolve_files", "");
        perfRow(md, p, "resolve-file mean / file", "resolve_mean_ms", " ms");
        perfRow(md, p, "resolve-file p95 / file", "resolve_p95_ms", " ms");
        perfRow(md, p, "resolve-file max / file", "resolve_max_ms", " ms");
        md.append("\n");
    }

    private static void appendMethodNotes(StringBuilder md) {
        md.append("## Method\n\n");
        md.append("- **Oracle**: `javac` `JavacTask.parse()+analyze()` over all sources with the full ")
                .append("Maven classpath; a `TreePathScanner` emits each declared type's direct ")
                .append("supertypes and every resolved type mention (field/var/param/return/throws/")
                .append("type-args/extends/implements/new/cast/instanceof/annotation), erased to the ")
                .append("type-element FQN. A type written in source is `TYPEREF`; one only javac infers ")
                .append("(`var` local, implicit lambda param) is `TYPEREF_INFERRED`.\n");
        md.append("- **Navigation contract**: jcma's syntactic scan (like IntelliJ's *Find Usages*) ")
                .append("surfaces written type names, not inferred ones. So headline TYPEREF recall is ")
                .append("measured over written types; inferred-only deps are reported separately as an ")
                .append("out-of-contract category — present in the oracle, by-design absent from jcma.\n");
        md.append("- **jcma**: `jcma resolve-file <file>` runs the same JavaParserSymbolSolver per-node ")
                .append("resolve a real `find_references` uses, but over **every** type mention in the ")
                .append("file (exhaustive selection, identical resolution), attributed to the enclosing ")
                .append("type.\n");
        md.append("- **Member references** (`MEMBERREF`): method calls, the member side of method ")
                .append("references, and constructors (`new X(..)` / `X::new`, as `declType#<init>(...)`), ")
                .append("all erased `declType#name(erasedParams)` descriptors (overloads stay distinct). ")
                .append("In-repo/library partitions on the **declaring type**.\n");
        md.append("- **Field references** (`FIELDREF`): field and enum-constant uses, as `declType#field` ")
                .append("descriptors keyed on the **declaring type** (an inherited field attributes to its ")
                .append("declaring supertype). No read/write split, no type.\n");
        md.append("- **Method overrides** (`OVERRIDE`): each overriding method → every direct ancestor ")
                .append("method it overrides/implements, as a `subDesc → superDesc` pair of erased ")
                .append("`declType#name(erasedParams)` descriptors. The oracle uses javac ")
                .append("`Elements.overrides`; jcma reuses its `resolve-file` ancestor scan (name + ")
                .append("erased-param match). Partitions on the **declaring type of the overridden ")
                .append("(super) method** — in-repo = a repo-declared override target.\n");
        md.append("- **Type subtypes** (`SUBTYPE`): each type → its direct subtypes/implementors, from ")
                .append("jcma's **index-backed reverse-edge walk** (`find_subtypes`, driven by `jcma ")
                .append("subtypes`), not `resolve-file`. The oracle emits no SUBTYPE rows — the truth ")
                .append("set is its `SUPERTYPE` edges transposed, restricted to repo-declared super ")
                .append("types (the harness only queries repo types, so a library super's repo ")
                .append("subtype is out of query scope). Effectively **in-repo**: subtypes are ")
                .append("repo-declared.\n");
        md.append("- **Member slices** (`*_SYNTHETIC`, `*_IMPLICIT`): uses split by member origin — a ")
                .append("Lombok-**generator** member (getter/setter/builder/generated-ctor, no source body → ")
                .append("`synthetic (generator)`) and a Java record's **language-implicit** member (a ")
                .append("component accessor / canonical constructor javac mandates → `language-implicit`). ")
                .append("The member/field **headline is label-blind** (the base ∪ `_SYNTHETIC` ∪ `_IMPLICIT` ")
                .append("relations union, matched on `(owner, descriptor)`), so a label disagreement on a ")
                .append("byte-identical member is a *slice* difference, never a phantom headline miss. Each ")
                .append("slice row is a clean recall/precision of jcma's labelled uses against the oracle's ")
                .append("(no set-subtraction); both are subsets of in-repo.\n");
        md.append("- **In-repo** = the dependency is a repo-declared type; this is jcma's primary ")
                .append("correctness signal. **Library** resolution depends on classpath completeness ")
                .append("and is reported separately.\n");
        md.append("- A jcma **miss** (oracle has it, jcma doesn't) is the safe-degrading mode; a jcma ")
                .append("**extra** (jcma has it, oracle doesn't) is the one to scrutinise. See the ")
                .append("`*-diffs.tsv` for the full per-type divergence list.\n");
    }

    // ---------------------------------------------------------------- metrics

    private static void appendPartitionRow(StringBuilder md, String label, Set<Edge> oracle, Set<Edge> jcma) {
        long matched = oracle.stream().filter(jcma::contains).count();
        double[] pr = rp(oracle, jcma);
        md.append(String.format("| %s | %d | %d | %d | %.1f%% | %.1f%% |%n",
                label, oracle.size(), jcma.size(), matched, pr[0] * 100, pr[1] * 100));
    }

    /**
     * Micro {@code {recall, precision}} of {@code jcma} against {@code oracle}. An empty oracle → recall
     * 1.0 (nothing to miss); empty jcma → precision 1.0 (nothing wrong emitted) — the same convention
     * {@link #appendPartitionRow} renders, so the Overview and the detailed rows never diverge.
     */
    private static double[] rp(Set<Edge> oracle, Set<Edge> jcma) {
        long matched = oracle.stream().filter(jcma::contains).count();
        double recall = oracle.isEmpty() ? 1.0 : (double) matched / oracle.size();
        double precision = jcma.isEmpty() ? 1.0 : (double) matched / jcma.size();
        return new double[] {recall, precision};
    }

    /** {recall, precision, ownerCount} averaged per owner present in the oracle (recall) / jcma (precision). */
    private static double[] macroAverages(Set<Edge> oracle, Set<Edge> jcma) {
        Map<String, long[]> perOwner = new LinkedHashMap<>(); // owner → {tp, oracleN, jcmaN}
        for (Edge e : oracle) {
            perOwner.computeIfAbsent(e.owner(), k -> new long[3])[1]++;
            if (jcma.contains(e)) {
                perOwner.get(e.owner())[0]++;
            }
        }
        for (Edge e : jcma) {
            perOwner.computeIfAbsent(e.owner(), k -> new long[3])[2]++;
        }
        double recallSum = 0;
        int recallN = 0;
        double precSum = 0;
        int precN = 0;
        for (long[] v : perOwner.values()) {
            if (v[1] > 0) {
                recallSum += (double) v[0] / v[1];
                recallN++;
            }
            if (v[2] > 0) {
                precSum += (double) v[0] / v[2];
                precN++;
            }
        }
        return new double[] {recallN == 0 ? 1 : recallSum / recallN,
                precN == 0 ? 1 : precSum / precN, perOwner.size()};
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The {@link Edge} set of {@code rows} whose relation is any of {@code relations} (a {@code null}
     * relation is ignored, so a caller can pass an optional synthetic label). A member/field headline is
     * label-blind — the base and {@code _SYNTHETIC} relations union here and match on {@code (owner,
     * descriptor)} — so a byte-identical member counted synthetic on one side and real on the other is a
     * match, never a phantom headline miss.
     */
    private static Set<Edge> edges(List<String[]> rows, String... relations) {
        Set<String> wanted = new TreeSet<>();
        for (String r : relations) {
            if (r != null) {
                wanted.add(r);
            }
        }
        Set<Edge> out = new TreeSet<>(Comparator.comparing(Edge::owner).thenComparing(Edge::dep));
        for (String[] r : rows) {
            if (wanted.contains(r[0])) {
                out.add(new Edge(r[1], r[2]));
            }
        }
        return out;
    }

    private static Set<Edge> filter(Set<Edge> edges, Set<String> repoTypes, boolean intra) {
        return filter(edges, repoTypes, intra, Function.identity());
    }

    /**
     * Partition {@code edges} into intra-repo vs external by whether the {@code partitionKey} of the dep
     * is a repo-declared type. The type axis keys on the dep itself (identity); the member axis keys on
     * the <em>declaring type</em> ({@link #declaringType}), since a member dep is {@code Type#name(params)}
     * and the type is what {@code repo-types.txt} lists.
     */
    private static Set<Edge> filter(Set<Edge> edges, Set<String> repoTypes, boolean intra,
            Function<String, String> partitionKey) {
        Set<Edge> out = new TreeSet<>(Comparator.comparing(Edge::owner).thenComparing(Edge::dep));
        for (Edge e : edges) {
            if (repoTypes.contains(partitionKey.apply(e.dep())) == intra) {
                out.add(e);
            }
        }
        return out;
    }

    /** The declaring type of a member descriptor {@code Type#name(params)} — the substring before {@code #}. */
    private static String declaringType(String dep) {
        int hash = dep.indexOf('#');
        return hash < 0 ? dep : dep.substring(0, hash);
    }

    private static Set<String> owners(List<String[]> rows) {
        Set<String> out = new TreeSet<>();
        for (String[] r : rows) {
            out.add(r[1]);
        }
        return out;
    }

    private static List<String[]> readRows(Path tsv, boolean dropUnresolved) throws IOException {
        List<String[]> out = new ArrayList<>();
        if (!Files.exists(tsv)) {
            return out;
        }
        for (String line : Files.readAllLines(tsv)) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length != 3) {
                continue;
            }
            if (dropUnresolved && parts[0].equals("UNRESOLVED")) {
                continue;
            }
            // Uniform normalization (applied to BOTH sides here, so neither emitter has to): drop the
            // universal `java.lang.Object` noise and self-edges (a type referencing its own enclosing
            // type — e.g. a nested enum naming its outer type, or a sealed type listing its permits —
            // is not a dependency on something else).
            if (parts[2].equals("java.lang.Object") || parts[1].equals(parts[2])) {
                continue;
            }
            out.add(parts);
        }
        return out;
    }

    private static long countUnresolved(Path tsv) throws IOException {
        if (!Files.exists(tsv)) {
            return 0;
        }
        return Files.readAllLines(tsv).stream().filter(l -> l.startsWith("UNRESOLVED\t")).count();
    }

    private static List<String> readLines(Path p) throws IOException {
        return Files.exists(p) ? Files.readAllLines(p).stream().filter(s -> !s.isBlank()).toList() : List.of();
    }

    private static void perfRow(StringBuilder md, Properties p, String label, String key, String unit) {
        String v = p.getProperty(key);
        if (v != null) {
            md.append("| ").append(label).append(" | ").append(v).append(unit).append(" |\n");
        }
    }

    private static String fmtDeps(List<String> deps) {
        if (deps == null || deps.isEmpty()) {
            return "—";
        }
        List<String> shortened = deps.stream().map(Compare::shorten).sorted().toList();
        return "`" + String.join("`, `", limit(shortened, 8)) + "`" + (shortened.size() > 8 ? " …" : "");
    }

    /** Trim a long FQN to its last two segments for table readability. */
    private static String shorten(String fqn) {
        int dot = fqn.lastIndexOf('.');
        if (dot < 0) {
            return fqn;
        }
        int prev = fqn.lastIndexOf('.', dot - 1);
        return prev < 0 ? fqn : "…" + fqn.substring(prev + 1);
    }

    private static <T> List<T> limit(Iterable<T> it, int n) {
        List<T> out = new ArrayList<>();
        for (T t : it) {
            if (out.size() >= n) {
                break;
            }
            out.add(t);
        }
        return out;
    }
}

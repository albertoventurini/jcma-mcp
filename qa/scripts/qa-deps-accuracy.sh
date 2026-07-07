#!/usr/bin/env bash
#
# qa-deps-accuracy.sh <repo-path>
#
# Measure jcma's dependency-resolution accuracy + performance on any compilable Java repo (Maven or
# Gradle, single- or multi-module), against a javac AST oracle. For every declared type it compares two
# relations — supertypes (extends/implements) and outgoing type references — resolved by
# `jcma resolve-file` vs the oracle, and writes a markdown report + a per-type diff TSV under qa/out/.
#
# Idempotent and deterministic: a fresh temp XDG_CACHE_HOME per run (no live-server index-lock
# conflict), re-running yields identical results. The oracle + resolve loop run over the exact source
# roots jcma persisted at index time (<indexDir>/source-roots.txt), so Gradle and multi-module repos
# resolve the identical file set jcma indexed.
#
# Env: JCMA_BINARY (default: build/native/nativeCompile/jcma). Needs `javac`/`java` 25+ and `mvn`
# only transitively (jcma resolves + persists the classpath at index time; the oracle reuses it).
set -euo pipefail
export LC_ALL=C   # stable number formatting in jcma's output (comma grouping, dot decimal)

# --- locate self / repo-under-test ------------------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
JCMA_REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
QA_OUT="$JCMA_REPO/qa/out"
JCMA_BINARY="${JCMA_BINARY:-$JCMA_REPO/build/native/nativeCompile/jcma}"

if [[ $# -ne 1 ]]; then
  echo "usage: $0 <repo-path>" >&2
  exit 2
fi
REPO="$(cd "$1" && pwd)"
NAME="$(basename "$REPO")"
if [[ ! -x "$JCMA_BINARY" ]]; then
  echo "qa: jcma binary not found/executable at $JCMA_BINARY (build it: ./gradlew nativeCompile)" >&2
  exit 1
fi

WORK="$(mktemp -d "/tmp/qa-${NAME}.XXXXXX")"
export XDG_CACHE_HOME="$WORK/cache"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$QA_OUT"
ORACLE_TSV="$QA_OUT/$NAME-oracle.tsv"
JCMA_TSV="$QA_OUT/$NAME-jcma.tsv"
REPO_TYPES="$WORK/repo-types.txt"
PERF="$WORK/perf.properties"
REPORT="$QA_OUT/$NAME-report.md"
DIFFS="$QA_OUT/$NAME-diffs.tsv"

echo "qa: repo=$REPO  binary=$JCMA_BINARY"

# --- 1. cold index (this is where jcma's resolution-time classpath + symbols are produced) -----
echo "qa: [1/5] indexing (cold) …"
INDEX_T0=$(date +%s.%N)
INDEX_OUT="$("$JCMA_BINARY" -C "$REPO" index 2>&1)"
INDEX_T1=$(date +%s.%N)
echo "$INDEX_OUT" | sed 's/^/    /'
INDEX_WALL=$(awk "BEGIN{printf \"%.2f\", $INDEX_T1-$INDEX_T0}")
IDX="$(ls -d "$XDG_CACHE_HOME"/jcma/index/* | head -1)"
CLASSPATH="$(cat "$IDX/classpath.txt" 2>/dev/null || echo "")"

# --- source roots: use the exact roots jcma indexed (Gradle + multi-module parity) -------------
# jcma persists them at index time; reading them (not a hardcoded src/main+src/test guess) makes the
# oracle + resolve loop below drive the identical file set jcma saw. Fall back to the standard layout
# for an older binary that doesn't write the file.
ROOTS=()
if [[ -s "$IDX/source-roots.txt" ]]; then
  while IFS= read -r line; do
    [[ -n "$line" && -d "$line" ]] && ROOTS+=("$line")
  done < "$IDX/source-roots.txt"
fi
if [[ ${#ROOTS[@]} -eq 0 ]]; then
  for r in src/main/java src/test/java; do
    [[ -d "$REPO/$r" ]] && ROOTS+=("$REPO/$r")
  done
fi
if [[ ${#ROOTS[@]} -eq 0 ]]; then
  echo "qa: no source roots (jcma's source-roots.txt empty and no src/main|test/java under $REPO)" >&2
  exit 1
fi
echo "qa: source roots (${#ROOTS[@]}): ${ROOTS[*]}"

# Parse jcma's own reported numbers (LC_ALL=C → "12,485 LOC in 0.37s", "… 1438 symbols, …").
SYMBOLS=$(sed -n 's/.*, \([0-9,]*\) symbols.*/\1/p' <<<"$INDEX_OUT" | tr -d ',')
LOC=$(sed -n 's/.* \([0-9,]*\) LOC in .*/\1/p' <<<"$INDEX_OUT" | tr -d ',')
INDEX_INTERNAL=$(sed -n 's/.* LOC in \([0-9.]*\)s .*/\1/p' <<<"$INDEX_OUT")
CP_JARS=$(sed -n 's/classpath: resolved \([0-9]*\) jar.*/\1/p' <<<"$INDEX_OUT")
LOC_PER_S=$(awk "BEGIN{ if (${INDEX_INTERNAL:-0}>0) printf \"%d\", ${LOC:-0}/${INDEX_INTERNAL}; else print 0 }")

# --- 2. repo-declared type FQNs (authoritative intra-repo partition) ---------------------------
echo "qa: [2/5] enumerating repo types …"
"$JCMA_BINARY" index-dump --symbols "$IDX" \
  | awk '$2 ~ /^(CLASS|INTERFACE|ENUM|RECORD|ANNOTATION)$/ { print $NF }' \
  | sort -u > "$REPO_TYPES"
echo "    $(wc -l < "$REPO_TYPES") repo type(s)"

# --- 3. javac AST oracle ----------------------------------------------------------------------
echo "qa: [3/5] running javac oracle …"
# Lombok discovery: if the repo's persisted classpath carries a Lombok jar, run the oracle in
# --lombok mode so javac attributes Lombok-generated members (getters/setters/builders) and their
# uses get the *_SYNTHETIC label. Not found → the oracle runs plain (-proc:none) → an empty
# synthetic partition. One code path, with and without Lombok.
LOMBOK_JAR="$(tr ':' '\n' <<<"$CLASSPATH" | grep -E '/lombok-[0-9][^/]*\.jar$|/lombok\.jar$' | head -n1 || true)"
LOMBOK_ARGS=()
if [[ -n "$LOMBOK_JAR" ]]; then
  echo "qa: lombok detected → oracle in --lombok mode ($LOMBOK_JAR)"
  LOMBOK_ARGS=(--lombok "$LOMBOK_JAR")
fi
# The standard --add-opens set Lombok needs to run inside javac on JDK 25 (harmless without Lombok,
# so it is always passed — one code path). Pinned by Task 3 spike step 0.
ADD_OPENS=(
  --add-opens jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED
  --add-opens jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED
)
java "${ADD_OPENS[@]}" "$JCMA_REPO/qa/oracle/Oracle.java" \
  "$ORACLE_TSV" "$CLASSPATH" "${LOMBOK_ARGS[@]}" "${ROOTS[@]}"

# --- 4. jcma resolve-file over every source file (timed per file) -----------------------------
echo "qa: [4/5] resolving with jcma (batch, one warm engine) …"
: > "$JCMA_TSV"
TIMES_FILE="$WORK/times.txt"; : > "$TIMES_FILE"
RESOLVE_ERR="$WORK/resolve.err"
# One process, one warm engine over the whole file set (mirrors the oracle's single javac task): the
# solver caches persist across files instead of being rebuilt cold per file. Deterministic input order
# (find -print0 | sort -z) is preserved; per-file elapsed comes back on stderr.
RESOLVE_T0=$(date +%s.%N)
find "${ROOTS[@]}" -name '*.java' -print0 | sort -z \
  | "$JCMA_BINARY" resolve-file - > "$JCMA_TSV" 2> "$RESOLVE_ERR" || true
RESOLVE_T1=$(date +%s.%N)
RESOLVE_TOTAL=$(awk "BEGIN{printf \"%.1f\", $RESOLVE_T1-$RESOLVE_T0}")
# Per-file elapsed is emitted as `resolve-file-ms<TAB>ms<TAB>path`; pull the ms column for the perf
# stats, count the files, and surface any real (non-timing) stderr as diagnostics.
grep '^resolve-file-ms' "$RESOLVE_ERR" | cut -f2 > "$TIMES_FILE" || true
FILE_COUNT=$(grep -c '^resolve-file-ms' "$RESOLVE_ERR" || echo 0)
grep -v '^resolve-file-ms' "$RESOLVE_ERR" | sed 's/^/    jcma-stderr: /' >&2 || true

read -r RES_MEAN RES_P95 RES_MAX < <(sort -n "$TIMES_FILE" | awk '
  { a[NR]=$1; sum+=$1 }
  END {
    if (NR==0) { print "0 0 0"; exit }
    p95 = a[int(NR*0.95) > 0 ? int(NR*0.95) : 1];
    printf "%.1f %.1f %.1f\n", sum/NR, p95, a[NR]
  }')

# --- 4b. jcma subtypes: the index-backed reverse-edge walk (find_subtypes) ---------------------
# A different code path than resolve-file: feed every repo type FQN to `jcma subtypes`, which walks the
# persisted index's reverse EXTENDS/IMPLEMENTS edges and prints SUBTYPE rows. Append them to the same
# jcma tsv (Compare reads one file); reuses the step-1 index under the same fresh XDG_CACHE_HOME.
echo "qa: [4b/5] resolving subtypes (index reverse-edge walk) …"
"$JCMA_BINARY" -C "$REPO" subtypes < "$REPO_TYPES" >> "$JCMA_TSV" 2>>"$RESOLVE_ERR" || true

# --- 5. compare + report ----------------------------------------------------------------------
echo "qa: [5/5] comparing + writing report …"
cat > "$PERF" <<EOF
repo=$NAME
symbols=$SYMBOLS
loc_total=$LOC
loc_per_s=$LOC_PER_S
index_wall_s=$INDEX_WALL
index_internal_s=$INDEX_INTERNAL
classpath_jars=$CP_JARS
classpath_resolve_s=$(awk "BEGIN{printf \"%.2f\", $INDEX_WALL-${INDEX_INTERNAL:-0}}")
resolve_total_s=$RESOLVE_TOTAL
resolve_files=$FILE_COUNT
resolve_mean_ms=$RES_MEAN
resolve_p95_ms=$RES_P95
resolve_max_ms=$RES_MAX
EOF

java "$JCMA_REPO/qa/compare/Compare.java" \
  "$ORACLE_TSV" "$JCMA_TSV" "$REPO_TYPES" "$PERF" "$REPORT" "$DIFFS" "$NAME"

echo
echo "qa: done → $REPORT"
echo "qa:        $DIFFS  (per-type divergences)"

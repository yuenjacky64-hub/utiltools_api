#!/usr/bin/env bash
# check_design_spec.sh — cross-check the API design specification against src/main.
#
# The design document (docs/superpowers/specs/2026-10-31-utiltools-api-design.md) is only useful as a
# reference when it cannot drift from the shipped server. This gate derives the ground truth from the
# Java sources (package tree, controller mappings, DTO names, OperationType constants) and fails when
# the document disagrees. Read-only: nothing outside a `mktemp -d` scratch dir is ever written.
#
# Modes (combinable; `--all` is the default when no mode is given):
#   --packages        §3 tree covers every package dir and every *.java under it at its real parent
#                     path (a basename listed under the wrong package fails); prints
#                     `spec-packages=<n> pkg-dirs=<m>` (n must equal m + 1: the app file)
#   --require LIST    every comma-separated package name is a §3 top-level tree entry
#   --routes          every shipped `METHOD /api/v1/utils/...` route is named in the spec, no
#                     documented route is unserved, §4.3 carries exactly one contract row per shipped
#                     route, and every §4.3 `Handler`/`Mapping` cell quotes the real controller
#                     method and annotation
#   --dto             §4.3 Request/Response DTO tokens resolve to `<Token>.java` under src/main, and
#                     every @RequestBody / ApiResponse<T> payload used by a controller is named
#   --ops             every OperationType constant is catalogued in §4.4 with its real determinism
#                     flag, no invented token appears, and a constant with no emitting route is
#                     labelled `defined, not routed`
#   --counts          one route path per line, `spec-route-rows=<r>` (§4.3 row count, must equal
#                     shipped-routes exactly), then `spec-route-lines=<n> spec-route-paths=<m>
#                     shipped-routes=<k>` (m must equal k exactly)
#   --report-block ID reproduce the `- output:` tail of GAP block ID in the discovery report from that
#                     block's own (unchanged) `- evidence:` command
#   --self-test       fail-closed proof: a mutated scratch copy of the spec must fire each check's
#                     pinned literal, and the pristine copy must exit 0. Bounded and self-reporting:
#                     the source-side ground truth is derived once and shared through a scratch cache
#                     that this suite mints itself (`mktemp -d`, mode 700, per-run nonce), each fixture
#                     run is wrapped in `timeout`, and each fixture runs only the modes that can emit
#                     its literal. One fixture (`cache-dir-seeded-ignored`) proves a pre-seeded
#                     DESIGN_SPEC_CACHE_DIR cannot replay a phantom route/handler as green. The suite
#                     prints `self-test <pass>/<total> seconds=<n> budget=<b>` (measured runtime on the
#                     reference host: 16 fixtures in ≈30 s against a 120 s budget)
#   --all             --packages --routes --dto --ops --counts
#
# Pinned FAIL literals (every diagnostic also carries a `path:line` citation):
#   FAIL: spec not found                      FAIL: unknown route
#   FAIL: missing package                     FAIL: unresolved dto
#   FAIL: missing file                        FAIL: unknown operation
#   FAIL: unknown file                        FAIL: missing operation
#   FAIL: required package                    FAIL: determinism mismatch
#   FAIL: tree line                           FAIL: multiple routes on one line
#   FAIL: missing route                       FAIL: route-mentions
#   FAIL: missing row                         FAIL: route-rows
#   FAIL: duplicate row                       FAIL: GAP-04 '- output:' not reproduced
#   FAIL: unknown handler                     FAIL: self-test <case>
#   FAIL: mapping mismatch
#
# Exit code 0 = every requested check passed, 1 = at least one check failed, 2 = usage error.
# Env overrides (used by --self-test only): DESIGN_SPEC_FILE, DESIGN_SPEC_REPORT,
# DESIGN_SPEC_FIXTURE_TIMEOUT (per-fixture `timeout`, default 20 s) and
# DESIGN_SPEC_SELFTEST_BUDGET (wall-clock budget, default 120 s).
# DESIGN_SPEC_CACHE_DIR memoises the source-derived ground truth, but only for a run that echoes back
# (DESIGN_SPEC_SELFTEST_NONCE) the per-run nonce this suite wrote into the cache dir it created
# itself. A directory handed in from outside fails the handshake and is ignored — every call then
# re-derives from src/main, so a seeded cache cannot turn an invented route or handler into a pass.

set -uo pipefail

TOP="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SELF="$TOP/tools/check_design_spec.sh"
SPEC="${DESIGN_SPEC_FILE:-$TOP/docs/superpowers/specs/2026-10-31-utiltools-api-design.md}"
REPORT="${DESIGN_SPEC_REPORT:-$TOP/docs/superpowers/plans/2026-11-07-utiltools-next-implementation-task.md}"
ROOT="$TOP/src/main/java/com/example/utiltools"
ENUM="$ROOT/audit/model/OperationType.java"
ROOT_REL="src/main/java/com/example/utiltools"

case "$SPEC" in "$TOP"/*) SPEC_REL="${SPEC#"$TOP"/}" ;; *) SPEC_REL="$SPEC" ;; esac
case "$REPORT" in "$TOP"/*) REPORT_REL="${REPORT#"$TOP"/}" ;; *) REPORT_REL="$REPORT" ;; esac

fail=0
ROUTE_ROWS=0
ROW_CHECK_DONE=0
ok()  { printf 'PASS %s\n' "$*"; }
bad() { printf 'FAIL: %s\n' "$*"; fail=$((fail + 1)); }
err() { printf 'error %s\n' "$*" >&2; exit 2; }
cite() { printf '%s:%s' "$SPEC_REL" "$1"; }

[ -f "$SPEC" ] || { printf 'FAIL: spec not found — %s\n' "$SPEC_REL"; exit 1; }
[ -d "$ROOT" ] || { printf 'FAIL: spec not found — %s is missing\n' "$ROOT_REL"; exit 1; }

tree_head_line="$(grep -nE '^### Package Structure' "$SPEC" | head -1 | cut -d: -f1)"
[ -n "$tree_head_line" ] || tree_head_line=0

# ---------------------------------------------------------------- ground truth: sources
# The source-derived ground truth is memoised for --self-test only, where it is invariant across
# fixtures (they mutate the spec copy, never src/main). The cache is not trusted merely because a
# caller named a directory: mode_self_test mints a per-run nonce into the directory it just created
# (`mktemp -d`, mode 700) and exports it, and a cached replay happens only when the directory echoes
# that nonce back. A pre-seeded DESIGN_SPEC_CACHE_DIR — the v4 review demonstrated that one, plus a
# phantom `shipped-routes` line, made an invented route *and* an invented handler print
# `design-spec check: ok` — fails the handshake and is ignored; the same is true of any other caller,
# so no environment variable can reach the fail-open path (plan §5 T10).
cache_nonce_ok() {
    local dir="${DESIGN_SPEC_CACHE_DIR:-}" nonce="${DESIGN_SPEC_SELFTEST_NONCE:-}"
    [ -n "$dir" ] && [ -n "$nonce" ] || return 1
    [ -d "$dir" ] && [ -f "$dir/.selftest-nonce" ] || return 1
    [ "$(cat "$dir/.selftest-nonce" 2>/dev/null)" = "$nonce" ] || return 1
}
cache_file() { cache_nonce_ok || return 1; printf '%s/%s' "$DESIGN_SPEC_CACHE_DIR" "$1"; }
memo() { # $1 = cache key, rest = command; replays the cached stdout only for a self-minted cache dir
    local key="$1" cf out rc
    shift
    cf="$(cache_file "$key")" || { "$@"; return; }
    if [ -f "$cf" ]; then cat "$cf"; return 0; fi
    out="$("$@")"; rc=$?
    printf '%s' "$out" > "$cf"
    printf '%s' "$out"
    return "$rc"
}

# One `METHOD /path<TAB>file:line` per controller mapping annotation; base path from the
# class-level @RequestMapping. An annotation without a path argument resolves to that prefix.
shipped_routes_uncached() {
    local f
    while IFS= read -r f; do
        awk -v file="${f#"$TOP"/}" '
            { line[NR] = $0 }
            END {
                prefix = ""
                for (i = 1; i <= NR; i++) {
                    if (line[i] ~ /^@RequestMapping\(/) {
                        if (match(line[i], /"[^"]*"/)) prefix = substr(line[i], RSTART + 1, RLENGTH - 2)
                        break
                    }
                }
                for (i = 1; i <= NR; i++) {
                    if (line[i] !~ /^[ \t]+@(Get|Post|Put|Patch|Delete)Mapping/) continue
                    verb = ""
                    if      (line[i] ~ /@GetMapping/)    verb = "GET"
                    else if (line[i] ~ /@PostMapping/)   verb = "POST"
                    else if (line[i] ~ /@PutMapping/)    verb = "PUT"
                    else if (line[i] ~ /@PatchMapping/)  verb = "PATCH"
                    else if (line[i] ~ /@DeleteMapping/) verb = "DELETE"
                    if (verb == "") continue
                    sp = ""
                    txt = line[i]
                    if (!match(txt, /"[^"]*"/) && txt ~ /Mapping[ \t]*\([ \t]*$/) {
                        # `@GetMapping(` split across lines: keep scanning the continuation
                        # lines of this same annotation so no earlier path is reused
                        for (j = i + 1; j <= NR && j <= i + 4; j++) {
                            txt = txt " " line[j]
                            if (match(line[j], /"[^"]*"/)) break
                            if (line[j] ~ /\)/) break
                        }
                    }
                    if (match(txt, /"[^"]*"/)) sp = substr(txt, RSTART + 1, RLENGTH - 2)
                    path = prefix sp
                    gsub(/\/+/, "/", path)
                    print verb " " path "\t" file ":" i
                }
            }
        ' "$f"
    done < <(find "$ROOT" -name '*Controller.java' | LC_ALL=C sort)
}

# Per mapped controller method: `name<TAB>annotation text<TAB>derived route<TAB>file:line`.
controller_methods_uncached() { # $1 = class file
    awk -v file="${1#"$TOP"/}" '
        { line[NR] = $0 }
        END {
            prefix = ""
            for (i = 1; i <= NR; i++) {
                if (line[i] ~ /^@RequestMapping\(/) {
                    if (match(line[i], /"[^"]*"/)) prefix = substr(line[i], RSTART + 1, RLENGTH - 2)
                    break
                }
            }
            for (i = 1; i <= NR; i++) {
                if (line[i] !~ /^[ \t]+@(Get|Post|Put|Patch|Delete)Mapping/) continue
                verb = ""
                if      (line[i] ~ /@GetMapping/)    verb = "GET"
                else if (line[i] ~ /@PostMapping/)   verb = "POST"
                else if (line[i] ~ /@PutMapping/)    verb = "PUT"
                else if (line[i] ~ /@PatchMapping/)  verb = "PATCH"
                else if (line[i] ~ /@DeleteMapping/) verb = "DELETE"
                if (verb == "") continue
                txt = line[i]
                if (!match(txt, /"[^"]*"/) && txt ~ /Mapping[ \t]*\([ \t]*$/) {
                    # same multi-line `@GetMapping(` tolerance as in shipped_routes()
                    for (j = i + 1; j <= NR && j <= i + 4; j++) {
                        txt = txt " " line[j]
                        if (match(line[j], /"[^"]*"/)) break
                        if (line[j] ~ /\)/) break
                    }
                }
                ann = txt
                gsub(/^[ \t]+/, "", ann); sub(/[ \t]+$/, "", ann); gsub(/[ \t]+/, " ", ann)
                sp = ""
                if (match(txt, /"[^"]*"/)) sp = substr(txt, RSTART + 1, RLENGTH - 2)
                path = prefix sp
                gsub(/\/+/, "/", path)
                j = i + 1
                while (j <= NR && line[j] !~ /^[ \t]*(public|protected|private)[ \t]/) j++
                method = ""
                if (j <= NR && match(line[j], /[A-Za-z0-9_]+[ \t]*\(/)) {
                    method = substr(line[j], RSTART, RLENGTH)
                    sub(/[ \t]*\($/, "", method)
                }
                if (method != "") printf "%s\t%s\t%s %s\t%s:%d\n", method, ann, verb, path, file, i
            }
        }
    ' "$1"
}

# §3 tree: `line<TAB>depth<TAB>name<TAB>isdir<TAB>path` with the path resolved through the glyph
# indentation (so a file under the wrong parent is a different path, not the same basename).
spec_tree() {
    awk '
        /^### Package Structure/ { ins = 1; next }
        ins && /^```/ { f++; next }
        ins && f == 2 { exit }
        ins && f == 1 { print NR "\t" $0 }
    ' "$SPEC" \
    | sed -e 's/│/|/g' -e 's/├/+/g' -e 's/└/+/g' -e 's/─/-/g' \
    | awk -F'\t' '
        {
            ln = $1; s = $2
            sub(/[ \t]+$/, "", s)
            if (s == "") next
            if (!rooted) stack[0] = ""
            pos = index(s, "+-- ")
            if (pos == 0) {
                # The root line (the base package) is written without a glyph.
                if (rooted) { print ln "\tBAD\t" s "\t\t"; next }
                rooted = 1
                name = s
                if (name ~ /\/$/) { sub(/\/$/, "", name); isdir = 1 } else isdir = 0
                print ln "\t0\t" name "\t" isdir "\t."
                next
            }
            pre = substr(s, 1, pos - 1)
            d = 0; good = 1
            while (length(pre) > 0) {
                seg = substr(pre, 1, 4); pre = substr(pre, 5)
                if (seg == "|   " || seg == "    ") d++
                else { good = 0; break }
            }
            name = substr(s, pos + 4)
            if (!good || name == "") { print ln "\tBAD\t" name "\t\t"; next }
            isdir = 0
            if (name ~ /\/$/) { isdir = 1; name = substr(name, 1, length(name) - 1) }
            depth = d + 1
            parent = stack[d]
            path = (parent == "") ? name : parent "/" name
            stack[depth] = path
            print ln "\t" depth "\t" name "\t" isdir "\t" path
        }'
}

# Every `METHOD /api/v1/utils/...` occurrence in the spec, as `line<TAB>METHOD /path`.
spec_routes() {
    grep -noE '(GET|POST|PUT|PATCH|DELETE) /api/v1/utils[^`|,]*' "$SPEC" \
        | sed -E 's/[[:space:]]+$//' \
        | awk -F: '{ line = $1; sub(/^[0-9]+:/, ""); print line "\t" $0 }'
}

# OperationType constants with their constructor flag: `NAME<TAB>true|false<TAB>line`.
enum_constants() {
    [ -f "$ENUM" ] || return 0
    awk '/^    [A-Z][A-Z0-9_]*\(/ {
            name = $0; sub(/^[ \t]+/, "", name); sub(/\(.*/, "", name)
            flag = "?"
            if (match($0, /\((true|false)\)/)) flag = substr($0, RSTART + 1, RLENGTH - 2)
            printf "%s\t%s\t%s\n", name, flag, FNR
         }' "$ENUM"
}

# §4.3 rows as `line<TAB>body`.
contract_rows() {
    awk '
        /^### 4\.3/ { s = 1; next }
        s && /^### 4\./ && $0 !~ /^### 4\.3/ { exit }
        s && /^## / { exit }
        s && /^\| [0-9]+ \|/ { print NR "\t" $0 }
    ' "$SPEC"
}

# §4.4 rows (first column is an OperationType token) as `line<TAB>body`.
catalogue_rows() {
    awk '/^### 4\.4/ { s = 1; next } /^## / { s = 0 } s && /^\| `[A-Z][A-Z0-9_]+`/ { print NR "\t" $0 }' "$SPEC"
}

# nth `|`-separated cell of a table row (1 = first cell between the outer bars).
# These three run once or more per §4.3 row (~80 rows) and are the hot path of --routes, so they are
# pure bash: one awk/sed/tr process per call dominated --self-test's 15 fixture runs.
cell() { # $1 = table row, $2 = 1-based cell index
    local -a f=()
    local v
    IFS='|' read -r -a f <<< "$1"
    v="${f[$2]:-}"
    v="${v#"${v%%[![:space:]]*}"}"
    printf '%s' "${v%"${v##*[![:space:]]}"}"
}
untick() { local v="${1//\`/}"; v="${v#"${v%%[![:space:]]*}"}"; printf '%s' "${v%"${v##*[![:space:]]}"}"; }
norm_route() { local v="$1"; while [[ "$v" == *$'\t'* || "$v" == *'  '* ]]; do v="${v//$'\t'/' '}"; v="${v//'  '/' '}"; done; printf '%s' "${v% }"; }

JAVA_INDEX="$(find "$ROOT" -name '*.java' | LC_ALL=C sort)"
java_file_for() { printf '%s\n' "$JAVA_INDEX" | grep -E "/${1//./\\.}\.java$" | head -1; }

# A dotted type such as `CircuitBreaker.ProbeResult` is a nested declaration: the outer file must
# exist and must declare each following segment.
type_defined() {
    local tok="$1" outer="${1%%.*}" rest f seg
    f="$(java_file_for "$outer")"
    [ -n "$f" ] || return 1
    [ "$tok" = "$outer" ] && return 0
    rest="${tok#*.}"
    while IFS= read -r seg; do
        [ -n "$seg" ] || continue
        grep -qE "(class|record|enum|interface)[[:space:]]+${seg}([^A-Za-z0-9_]|$)" "$f" || return 1
    done < <(printf '%s\n' "${rest//./$'\n'}")
    return 0
}

shipped_routes() { memo shipped-routes shipped_routes_uncached; }
# Keyed by the path under TOP, not the bare basename: two controllers sharing a file name in different
# packages must not share a cache entry (the `basename` collision the v4 NIT flagged).
controller_methods() { local rel="${1#"$TOP"/}"; memo "controller-methods-${rel//\//__}" controller_methods_uncached "$1"; }

SHIPPED="$(shipped_routes | LC_ALL=C sort -u)"
SHIPPED_N="$(printf '%s\n' "$SHIPPED" | grep -c .)"

# ---------------------------------------------------------------- modes
mode_packages() {
    local d base rel hit hline files=0 dirs=0 missing=0 spec_pkgs line depth name isdir path
    local -A tree_path=() base_seen=()
    while IFS=$'\t' read -r line depth name isdir path; do
        [ -n "${line:-}" ] || continue
        if [ "$depth" = "BAD" ]; then
            bad "tree line — $(cite "$line") carries no tree glyph"
            continue
        fi
        tree_path["$path"]="$line"
        [ "$isdir" = "0" ] && base_seen["$name"]="${base_seen[$name]:-}$line "
    done < <(spec_tree)

    for d in $(cd "$ROOT" && ls -d */ | tr -d / | LC_ALL=C sort); do
        dirs=$((dirs + 1))
        if [ -z "${tree_path[$d]:-}" ]; then
            bad "missing package — '$d/' has no top-level tree entry ($ROOT_REL/$d; $(cite "$tree_head_line"))"
            missing=$((missing + 1))
        fi
        while IFS= read -r rel; do
            files=$((files + 1))
            if [ -z "${tree_path[$rel]:-}" ]; then
                base="$(basename "$rel")"
                if [ -n "${base_seen[$base]:-}" ]; then
                    hline="$(printf '%s' "${base_seen[$base]}" | awk '{print $1}')"
                    bad "missing file — '$rel' is not listed under '$(dirname "$rel")/'; that basename appears at $(cite "$hline")"
                else
                    bad "missing file — '$rel' is listed nowhere in the tree ($(cite "$tree_head_line"))"
                fi
                missing=$((missing + 1))
            fi
        done < <(find "$ROOT/$d" -name '*.java' | sed "s|^$ROOT/||" | LC_ALL=C sort)
    done

    # Reverse direction: a tree entry naming a file the sources do not ship.
    while IFS=$'\t' read -r line depth name isdir path; do
        [ -n "${line:-}" ] || continue
        [ "$depth" = "BAD" ] && continue
        [ "$isdir" = "0" ] || continue
        [ "$path" = "$name" ] && continue
        [ -f "$ROOT/$path" ] && continue
        bad "unknown file — $(cite "$line") lists '$path' but $ROOT_REL/$path does not exist"
        missing=$((missing + 1))
    done < <(spec_tree)

    spec_pkgs="$(spec_tree | awk -F'\t' '$2 == 1' | grep -c .)"
    printf 'spec-packages=%s pkg-dirs=%s\n' "$spec_pkgs" "$dirs"
    [ "$spec_pkgs" -eq $((dirs + 1)) ] ||
        bad "package count — spec-packages=$spec_pkgs != pkg-dirs+1=$((dirs + 1)) ($(cite "$tree_head_line"))"
    [ "$missing" -eq 0 ] && ok "packages dirs=$dirs files=$files tree-paths-resolve"
}

mode_require() {
    local list="$1" name missing=0 line depth isdir path
    local -A tree_dir=()
    while IFS=$'\t' read -r line depth name isdir path; do
        [ "${depth:-}" = "1" ] && [ "$isdir" = "1" ] && tree_dir["$name"]="$line"
    done < <(spec_tree)
    local IFS=','
    for name in $list; do
        [ -n "$name" ] || continue
        [ -n "${tree_dir[$name]:-}" ] ||
            { bad "required package — '$name/' is not a top-level tree entry ($(cite "$tree_head_line"))"; missing=$((missing + 1)); }
    done
    [ "$missing" -eq 0 ] && ok "required-packages all-present"
}

# DOD-03: §4.3 must carry exactly one contract row per shipped route. A bare row count cannot
# enforce that (a phantom row plus a missing row keeps the sum), so each shipped route must appear
# in exactly one row. Runs at most once per process; both --routes and --counts ask for it.
check_contract_rows() {
    [ "$ROW_CHECK_DONE" -eq 0 ] || return 0
    ROW_CHECK_DONE=1
    local line body route n=0 c
    local -A row_count=()
    while IFS=$'\t' read -r line body; do
        [ -n "${line:-}" ] || continue
        n=$((n + 1))
        route="$(norm_route "$(untick "$(cell "$body" 2)")")"
        row_count["$route"]=$((${row_count[$route]:-0} + 1))
    done < <(contract_rows)
    ROUTE_ROWS="$n"
    [ "$n" -eq "$SHIPPED_N" ] ||
        bad "route-rows — §4.3 carries $n contract row(s) but $SHIPPED_N route(s) are shipped ($(cite "$tree_head_line"))"
    while IFS=$'\t' read -r route where; do
        [ -n "$route" ] || continue
        c="${row_count[$route]:-0}"
        if [ "$c" -eq 0 ]; then
            bad "missing row — '$route' (shipped by $where) has no §4.3 contract row ($(cite "$tree_head_line"))"
        elif [ "$c" -gt 1 ]; then
            bad "duplicate row — '$route' has $c §4.3 contract rows ($(cite "$tree_head_line"))"
        fi
    done <<< "$SHIPPED"
}

mode_routes() {
    local line route where missing=0 extra=0 body handler mapping ann derived rline
    local cls meth mfile sig ann_name cell_name cell_arg
    local -A spec_seen=() spec_first=() cls_file=()
    while IFS=$'\t' read -r line route; do
        [ -n "${line:-}" ] || continue
        route="$(norm_route "$route")"
        spec_seen["$route"]=1
        [ -n "${spec_first[$route]:-}" ] || spec_first["$route"]="$line"
    done < <(spec_routes)

    while IFS=$'\t' read -r route where; do
        [ -n "$route" ] || continue
        if [ -z "${spec_seen[$route]:-}" ]; then
            bad "missing route — '$route' (shipped by $where) is named nowhere in the spec ($(cite "$tree_head_line"))"
            missing=$((missing + 1))
        fi
    done <<< "$SHIPPED"

    while IFS= read -r route; do
        [ -n "$route" ] || continue
        printf '%s\n' "$SHIPPED" | awk -F'\t' '{print $1}' | grep -qxF "$route" && continue
        bad "unknown route — '$route' at $(cite "${spec_first[$route]}") is served by no controller"
        extra=$((extra + 1))
    done < <(printf '%s\n' "${!spec_seen[@]}" | LC_ALL=C sort)

    # §4.3 Handler / Mapping cells must quote the real controller method and annotation.
    while IFS=$'\t' read -r line body; do
        [ -n "${line:-}" ] || continue
        route="$(untick "$(cell "$body" 2)")"
        handler="$(untick "$(cell "$body" 3)")"
        mapping="$(untick "$(cell "$body" 4)")"
        case "$handler" in
            ""|"—")
                bad "unknown handler — $(cite "$line") has no 'Class.method' handler cell"
                missing=$((missing + 1)); continue ;;
        esac
        cls="${handler%%.*}"; meth="${handler#*.}"
        if [ "$cls" = "$handler" ]; then
            bad "unknown handler — '$handler' at $(cite "$line") is not 'Class.method'"
            missing=$((missing + 1)); continue
        fi
        mfile="${cls_file[$cls]:-}"
        if [ -z "$mfile" ]; then
            mfile="$(java_file_for "$cls")"
            cls_file["$cls"]="$mfile"
        fi
        if [ -z "$mfile" ]; then
            bad "unknown handler — '$handler' at $(cite "$line"): no $cls.java under $ROOT_REL"
            missing=$((missing + 1)); continue
        fi
        sig="$(controller_methods "$mfile" | awk -F'\t' -v m="$meth" '$1 == m')"
        if [ -z "$sig" ]; then
            bad "unknown handler — '$handler' at $(cite "$line"): $cls declares no handler '$meth'"
            missing=$((missing + 1)); continue
        fi
        IFS=$'\t' read -r _ ann derived rline <<< "$sig"
        if [ "$(norm_route "$derived")" != "$(norm_route "$route")" ]; then
            bad "mapping mismatch — '$handler' at $(cite "$line") says '$route' but $rline serves '$(norm_route "$derived")'"
            missing=$((missing + 1)); continue
        fi
        ann_name="$(printf '%s' "$ann" | grep -oE '^@[A-Za-z]+Mapping' | head -1)"
        cell_name="$(printf '%s' "$mapping" | grep -oE '^@[A-Za-z]+Mapping' | head -1)"
        if [ -z "$cell_name" ]; then
            bad "mapping mismatch — $(cite "$line") Mapping cell '$mapping' is not an @…Mapping annotation"
            missing=$((missing + 1)); continue
        fi
        if [ "$cell_name" != "$ann_name" ]; then
            bad "mapping mismatch — '$handler' at $(cite "$line") says $cell_name but $rline has $ann_name"
            missing=$((missing + 1)); continue
        fi
        cell_arg="$(printf '%s' "$mapping" | grep -oE '"[^"]*"' | head -1)"
        if [ -n "$cell_arg" ] && ! printf '%s' "$ann" | grep -qF -- "$cell_arg"; then
            bad "mapping mismatch — '$handler' at $(cite "$line") says '$cell_arg' but $rline has '$ann'"
            missing=$((missing + 1)); continue
        fi
    done < <(contract_rows)

    check_contract_rows
    [ "$missing" -eq 0 ] && [ "$extra" -eq 0 ] && ok "routes shipped=$SHIPPED_N all-named-and-quoted"
}

mode_dto() {
    local tok line body cellv col missing=0 n=0
    local -A reported=()
    # Direction 1: a DTO the controllers use must be named in the spec.
    while IFS= read -r tok; do
        [ -n "$tok" ] || continue
        n=$((n + 1))
        grep -qF "\`$tok" "$SPEC" ||
            { bad "unresolved dto — '$tok' is used by a controller but named nowhere in the spec"; missing=$((missing + 1)); }
    done < <( {
        find "$ROOT" -name '*Controller.java' -print0 |
            xargs -0 grep -hoE '@RequestBody[[:space:]]+[A-Za-z0-9_.]+' | awk '{print $2}'
        find "$ROOT" -name '*Controller.java' -print0 |
            xargs -0 grep -hoE 'ApiResponse<[A-Za-z0-9_.]+' | sed -e 's/^ApiResponse<//'
    } | LC_ALL=C sort -u)

    # Direction 2 (INV-04 inverse): every §4.3 DTO token must be a real .java basename, so the
    # contract table cannot document a type that does not exist.
    while IFS=$'\t' read -r line body; do
        [ -n "${line:-}" ] || continue
        for col in 5 6; do
            cellv="$(untick "$(cell "$body" "$col")")"
            [ -n "$cellv" ] && [ "$cellv" != "—" ] || continue
            while IFS= read -r tok; do
                [ -n "$tok" ] && [ -z "${reported[$tok]:-}" ] || continue
                case "$tok" in List|Map|Set|Optional|String|Object|Integer|Long|Boolean|Double) continue ;; esac
                type_defined "$tok" && continue
                reported["$tok"]=1
                bad "unresolved dto — '$tok' at $(cite "$line") has no $tok.java under $ROOT_REL"
                missing=$((missing + 1))
            done < <(printf '%s' "$cellv" | grep -oE '[A-Z][A-Za-z0-9_]*(\.[A-Z][A-Za-z0-9_]*)*' | LC_ALL=C sort -u)
        done
    done < <(contract_rows)
    [ "$missing" -eq 0 ] && ok "dto payload-types=$n all-named-and-resolved"
}

mode_ops() {
    local line body tok flag name eflag eline missing=0 n=0
    local -A consts=() const_line=()
    while IFS=$'\t' read -r name flag eline; do
        [ -n "${name:-}" ] || continue
        consts["$name"]="$flag"; const_line["$name"]="$ENUM:$eline"
        n=$((n + 1))
        grep -qF "\`$name\`" "$SPEC" ||
            { bad "missing operation — '$name' ($ENUM:$eline) is catalogued nowhere in the spec"; missing=$((missing + 1)); }
    done < <(enum_constants)
    [ "$n" -gt 0 ] || { bad "missing operation — $ENUM declares no constants"; return; }

    while IFS=$'\t' read -r line body; do
        [ -n "${line:-}" ] || continue
        tok="$(untick "$(cell "$body" 1)")"
        [ -n "$tok" ] || continue
        if [ -z "${consts[$tok]:-}" ]; then
            bad "unknown operation — '$tok' at $(cite "$line") is not an OperationType constant"
            missing=$((missing + 1)); continue
        fi
        flag="$(cell "$body" 2)"
        case "$flag" in
            true|false)
                [ "$flag" = "${consts[$tok]}" ] ||
                    { bad "determinism mismatch — '$tok' at $(cite "$line") says $flag, ${const_line[$tok]} says ${consts[$tok]}"; missing=$((missing + 1)); } ;;
            *)
                bad "determinism mismatch — '$tok' at $(cite "$line") carries no true/false determinism flag"
                missing=$((missing + 1)) ;;
        esac
        # A constant with no emitting route must say so instead of carrying no route.
        if ! printf '%s' "$body" | grep -qE '`(GET|POST|PUT|PATCH|DELETE) /api/v1/utils'; then
            printf '%s' "$body" | grep -qi 'defined, not routed' ||
                { bad "missing operation — '$tok' at $(cite "$line") names no emitting route and is not labelled 'defined, not routed'"; missing=$((missing + 1)); }
        fi
    done < <(catalogue_rows)

    # §4.3 operation cells must also be declared constants.
    while IFS=$'\t' read -r line body; do
        [ -n "${line:-}" ] || continue
        tok="$(untick "$(cell "$body" 7)")"
        [ -n "$tok" ] && [ "$tok" != "—" ] || continue
        [ -n "${consts[$tok]:-}" ] ||
            { bad "unknown operation — '$tok' at $(cite "$line") is not an OperationType constant"; missing=$((missing + 1)); }
    done < <(contract_rows)

    [ "$missing" -eq 0 ] && ok "ops constants=$n all-catalogued flags-match"
}

mode_counts() {
    local line route m u count badlines=0
    while IFS=$'\t' read -r line count; do
        [ -n "${line:-}" ] || continue
        if [ "$count" -ge 2 ]; then
            bad "multiple routes on one line — $(cite "$line") carries $count route paths"
            badlines=$((badlines + 1))
        fi
    done < <(spec_routes | awk -F'\t' '{c[$1]++} END {for (l in c) print l "\t" c[l]}' | LC_ALL=C sort)

    check_contract_rows
    m="$(spec_routes | grep -c .)"
    u="$(spec_routes | cut -f2 | LC_ALL=C sort -u | grep -c .)"
    printf 'spec-route-rows=%s\n' "$ROUTE_ROWS"
    printf 'spec-route-lines=%s spec-route-paths=%s shipped-routes=%s\n' "$m" "$u" "$SHIPPED_N"
    if [ "$u" -ne "$SHIPPED_N" ]; then
        bad "route-mentions — spec-route-paths=$u != shipped-routes=$SHIPPED_N ($(cite "$tree_head_line"))"
        badlines=$((badlines + 1))
    fi
    [ "$badlines" -eq 0 ] && [ "$ROUTE_ROWS" -eq "$SHIPPED_N" ] &&
        ok "counts lines=$m paths=$u rows=$ROUTE_ROWS one-route-per-line"
}

mode_report_block() {
    local id="$1" block out_text ev_cmd ev_real
    [ -f "$REPORT" ] || { bad "report-output — $REPORT_REL not found"; return; }
    block="$(awk -v id="### $id" '
        index($0, id) == 1 { s = 1; next }
        s && /^### / { s = 0 }
        s
    ' "$REPORT")"
    [ -n "$block" ] || { bad "report-output — no '### $id' block in $REPORT_REL"; return; }
    out_text="$(printf '%s\n' "$block" | grep -E '^- output: ' | head -1 | sed -E 's/^- output: //; s/^`//; s/`$//')"
    [ -n "$out_text" ] || { bad "report-output — '$id' has no '- output:' line ($REPORT_REL)"; return; }
    ev_cmd="$(printf '%s\n' "$block" | grep -E '^- evidence: ' | head -1 | sed -E 's/^- evidence: //; s/^`//; s/`$//')"
    [ -n "$ev_cmd" ] || { bad "report-output — '$id' has no '- evidence:' line ($REPORT_REL)"; return; }
    ev_real="$(cd "$TOP" && eval "$ev_cmd" 2>&1)"
    if printf '%s' "$ev_real" | grep -qF -- "$out_text"; then
        ok "report-block $id output-reproduced"
    else
        bad "$id '- output:' not reproduced — $REPORT_REL records [$out_text] but its evidence command printed [$(printf '%s' "$ev_real" | tr '\n' ';')]"
    fi
}

# Fail-closed proof. Each mutation of a scratch copy must fire its pinned literal; the pristine copy
# must exit 0 — so a check that silently stops matching cannot pass as green.
mode_self_test() {
    local tmp rc out expect label pass=0 total=0 started="$SECONDS" elapsed evil nonce
    local budget="${DESIGN_SPEC_SELFTEST_BUDGET:-120}" ftimeout="${DESIGN_SPEC_FIXTURE_TIMEOUT:-20}"
    tmp="$(mktemp -d)"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" RETURN
    mkdir -p "$tmp/cache"

    # Cache handshake (plan §5 T10, v4 MUST_FIX): the ground-truth cache is honoured only by runs that
    # can echo back the nonce minted here, into the directory created here. A directory handed to the
    # gate from outside — pre-seeded with phantom `shipped-routes` / controller entries — cannot pass
    # `cache_nonce_ok`, so it is ignored and the gate stays red on an invented route/handler.
    nonce="$( { od -An -N16 -tx1 /dev/urandom 2>/dev/null || printf '%s-%s-%s-%s' "$$" "$RANDOM" "$RANDOM" "$SECONDS"; } | tr -d ' \n')"
    printf '%s' "$nonce" > "$tmp/cache/.selftest-nonce"
    chmod 600 "$tmp/cache/.selftest-nonce"
    export DESIGN_SPEC_SELFTEST_NONCE="$nonce"
    export DESIGN_SPEC_CACHE_DIR="$tmp/cache"

    # Each fixture spawns a full gate run, so every run is bounded by `timeout` (a hung child can never
    # outlast the suite, it becomes a named failure instead). The source-side ground truth is invariant
    # across fixtures and is replayed from "$tmp/cache" (DESIGN_SPEC_CACHE_DIR + the exported nonce),
    # which is what makes the suite cheap enough to run in gate order.
    # Each fixture runs only the modes that can emit its literal ($1): the pristine control keeps all
    # five, every negative fixture names the one or two modes whose checks own the message it asserts.
    run_on() { # $@ = modes
        DESIGN_SPEC_CACHE_DIR="$tmp/cache" DESIGN_SPEC_FILE="$tmp/spec.md" DESIGN_SPEC_REPORT="$REPORT" \
            timeout "$ftimeout" bash "$SELF" "$@" >"$tmp/out" 2>&1; echo $?; }
    run_plain() { DESIGN_SPEC_FILE="$tmp/spec.md" DESIGN_SPEC_REPORT="$REPORT" \
                 timeout "$ftimeout" bash "$SELF" --packages --routes --dto --ops --counts >"$tmp/out" 2>&1; echo $?; }
    assert() { # $1 = label, $2 = literal expected after 'FAIL: ', $3.. = modes to run
        local rc2
        total=$((total + 1))
        local -a modes=("${@:3}")
        [ "${#modes[@]}" -gt 0 ] || modes=(--packages --routes --dto --ops --counts)
        rc2="$(run_on "${modes[@]}")"
        if [ "$rc2" -eq 124 ]; then
            bad "self-test $1 — timed out after ${ftimeout}s"
        elif [ "$rc2" -ne 0 ] && grep -qF "FAIL: $2" "$tmp/out"; then
            pass=$((pass + 1))
            ok "self-test $1 fires '$2'"
        else
            bad "self-test $1 — expected 'FAIL: $2', rc=$rc2, got: $(grep -m2 '^FAIL' "$tmp/out" | tr '\n' ';')"
        fi
    }

    cp "$SPEC" "$tmp/spec.md"
    total=$((total + 1))
    rc="$(run_plain)"
    if [ "$rc" -eq 0 ]; then pass=$((pass + 1)); ok "self-test pristine-exits-0"
    elif [ "$rc" -eq 124 ]; then bad "self-test pristine — timed out after ${ftimeout}s"
    else bad "self-test pristine — expected exit 0, got $rc: $(grep -m3 '^FAIL' "$tmp/out" | tr '\n' ';')"; fi

    # 1. a shipped package entry removed from the tree
    sed -E '/^[├└]── text\/$/d' "$SPEC" > "$tmp/spec.md"
    assert "package-line-deleted" "missing package" "--packages"

    # 2. a file entry removed from the tree
    grep -vF 'OpenApiConfig.java' "$SPEC" > "$tmp/spec.md"
    assert "file-line-deleted" "missing file" "--packages"

    # 3. a file re-parented: the basename survives elsewhere in the document, so a whole-document
    #    substring test still passes — only a parent-path test catches this.
    sed -E -e '/JobStatus\.java/d' \
           -e '0,/^│   ├── controller\/TextController\.java$/s//│   ├── JobStatus.java/' \
           "$SPEC" > "$tmp/spec.md"
    if grep -qF 'JobStatus.java' "$tmp/spec.md"; then
        assert "file-reparented" "missing file" "--packages"
    else
        bad "self-test file-reparented — fixture could not move the entry"
    fi

    # 4. a shipped route expunged from the document
    grep -vF '/api/v1/utils/text/lines' "$SPEC" > "$tmp/spec.md"
    assert "route-line-deleted" "missing route" "--routes"

    # 5. a documented route the server does not serve
    { cat "$SPEC"; printf '| 999 | `GET /api/v1/utils/phantom/nope` | `TextController.lines` | `@PostMapping("/lines")` | `—` | `TextLinesResponse` | `—` |\n'; } > "$tmp/spec.md"
    assert "phantom-route-added" "unknown route" "--routes"

    # 6. an operation token the enum does not declare, added as a §4.4 row
    #    (print first, then insert, so the row lands *under* the §4.4 heading)
    awk '{ print } $0 ~ /^### 4\.4/ && !done {
               print "| `PHANTOM_OPERATION` | false | `POST /api/v1/utils/text/diff` |"
               done = 1
           }' "$SPEC" > "$tmp/spec.md"
    assert "invented-operation-added" "unknown operation" "--ops"

    # 7. a DTO that has no .java file — the contract table must not document invented types
    sed -E 's/`DateTimeConvertRequest`/`TotallyInventedRequest`/' "$SPEC" > "$tmp/spec.md"
    assert "invented-dto-added" "unresolved dto — 'TotallyInventedRequest'" "--dto"

    # 8. a handler the controller does not declare
    sed -E 's/`CryptoController\.hash`/`AuditController.phantomHandler`/' "$SPEC" > "$tmp/spec.md"
    assert "phantom-handler-added" "unknown handler — 'AuditController.phantomHandler'" "--routes"

    # 9. a Mapping cell that does not quote the controller annotation
    sed -E '0,/`@PostMapping\("\/hash"\)`/s//`@DeleteMapping("\/hash")`/' "$SPEC" > "$tmp/spec.md"
    assert "wrong-mapping-annotation" "mapping mismatch" "--routes"

    # 10. two route paths on one line (INV-02)
    { cat "$SPEC"; printf '| 999 | `POST /api/v1/utils/jobs/hash` `POST /api/v1/utils/text/diff` | `—` | `—` | `—` | `—` | `—` |\n'; } > "$tmp/spec.md"
    assert "two-routes-on-one-line" "multiple routes on one line" "--counts"

    # 11. a tree line without its glyph
    sed -E '0,/^├── common\/$/s//common\//' "$SPEC" > "$tmp/spec.md"
    assert "tree-glyph-stripped" "tree line" "--packages"

    # 12. a determinism flag that contradicts the enum constructor
    sed -E '0,/^\| `DATETIME_CONVERT` \| true \|/s//| `DATETIME_CONVERT` | false |/' "$SPEC" > "$tmp/spec.md"
    assert "determinism-flag-flipped" "determinism mismatch" "--ops"

    # 13. a whole §4.3 contract row deleted — the route is still named elsewhere in the document,
    #     so the "every route is mentioned" test stays green; only the row count catches this.
    grep -vF '| `POST /api/v1/utils/audit/verify` | `AuditController.verify` |' "$SPEC" > "$tmp/spec.md"
    assert "route-row-deleted" "missing row" "--routes"

    # 14. the same contract row emitted twice — "exactly one row per shipped route". The duplicate is
    #     inserted next to the original (inside §4.3), which is how a copy/paste duplicate lands; a row
    #     pasted at the end of the document would be outside the section and is not a §4.3 row at all.
    awk '/^\| [0-9]+ \| `POST \/api\/v1\/utils\/audit\/verify` \| `AuditController\.verify` \|/ && !done {
             print; done = 1
         }
         { print }' "$SPEC" > "$tmp/spec.md"
    # the guard reads table rows only (the same route is also named in §4.1/§4.2 prose)
    if [ "$(grep -cE '^\| [0-9]+ \| `POST /api/v1/utils/audit/verify`' "$tmp/spec.md")" -ge 2 ]; then
        assert "route-row-duplicated" "duplicate row" "--routes"
    else
        bad "self-test route-row-duplicated — fixture could not duplicate the §4.3 row"
    fi

    # 15. a pre-seeded cache directory the run did not create (v4 MUST_FIX, plan §5 T10) — the exact
    #     v4 probe, run both ways so the fixture cannot pass for the wrong reason. The accepted spec
    #     gains one invented §4.3 row; the cache is a snapshot of this run's own cache plus a phantom
    #     `shipped-routes` line and a phantom AuditController handler (cache files carry no trailing
    #     newline, so planted rows are newline-guarded). (i) handed in without the nonce — the way an
    #     outside caller can — the dir must be ignored and the invented route stay red; (ii) with a
    #     nonce minted into the same dir the planted bytes do replay (`shipped=81`, exit 0), which
    #     proves they were live and that (i)'s red came from the handshake, not an inert fixture.
    total=$((total + 1))
    evil="$tmp/evil-cache"
    selftest_plant() { # $1 = cache file, $2 = row; cache files are written without a trailing newline
        [ -s "$1" ] && [ -n "$(tail -c1 "$1")" ] && printf '\n' >> "$1"
        printf '%s\n' "$2" >> "$1"
    }
    phantom_row="$(printf 'GET /api/v1/utils/phantom/nope\ttext/controller/TextController.java:1')"
    phantom_handler="$(printf 'phantomHandler\t@GetMapping("/phantom")\tGET /api/v1/utils/phantom/nope\tsrc/main/java/com/example/utiltools/audit/controller/AuditController.java:1')"
    if cp -a "$tmp/cache" "$evil" 2>/dev/null && rm -f "$evil/.selftest-nonce" && [ -f "$evil/shipped-routes" ]; then
        selftest_plant "$evil/shipped-routes" "$phantom_row"
        for f in "$evil"/controller-methods-*AuditController.java; do
            [ -f "$f" ] || continue
            selftest_plant "$f" "$phantom_handler"
        done
        # the invented row has to land inside §4.3 (a row pasted after the section is not a row at all)
        phantom_table_row='| 999 | `GET /api/v1/utils/phantom/nope` | `AuditController.phantomHandler` | `@GetMapping("/phantom")` | `—` | `AuditController` | `—` |'
        awk -v row="$phantom_table_row" '/^\| [0-9]+ \| `POST \/api\/v1\/utils\/audit\/verify` \|/ && !done {
                 print; printf "%s\n", row; done = 1; next
             }
             { print }' "$SPEC" > "$tmp/spec.md"
        rc="$(DESIGN_SPEC_SELFTEST_NONCE= DESIGN_SPEC_CACHE_DIR="$evil" DESIGN_SPEC_FILE="$tmp/spec.md" \
              DESIGN_SPEC_REPORT="$REPORT" timeout "$ftimeout" bash "$SELF" --routes >"$tmp/out" 2>&1; echo $?)"
        if [ "$rc" -eq 124 ]; then
            bad "self-test cache-dir-seeded-ignored — timed out after ${ftimeout}s"
        elif [ "$rc" -ne 0 ] && grep -qF 'FAIL: unknown route' "$tmp/out"; then
            printf '%s' 'seeded-by-selftest' > "$evil/.selftest-nonce"
            rc="$(DESIGN_SPEC_SELFTEST_NONCE=seeded-by-selftest DESIGN_SPEC_CACHE_DIR="$evil" \
                  DESIGN_SPEC_FILE="$tmp/spec.md" DESIGN_SPEC_REPORT="$REPORT" \
                  timeout "$ftimeout" bash "$SELF" --routes >"$tmp/out" 2>&1; echo $?)"
            if [ "$rc" -eq 0 ] && grep -qF 'PASS routes shipped=81' "$tmp/out"; then
                pass=$((pass + 1))
                ok "self-test cache-dir-seeded-ignored fires 'unknown route' (and ignores the planted replay)"
            else
                bad "self-test cache-dir-seeded-ignored — fixture has no teeth: the planted cache replayed to nothing (rc=$rc, got: $(grep -m1 -E '^(FAIL|PASS routes)' "$tmp/out"))"
            fi
        else
            bad "self-test cache-dir-seeded-ignored — a foreign cache dir reached the replay path (rc=$rc, got: $(grep -m2 '^FAIL' "$tmp/out" | tr '\n' ';'))"
        fi
    else
        bad "self-test cache-dir-seeded-ignored — fixture could not seed a foreign cache dir"
    fi

    rm -f "$tmp/spec.md" "$tmp/out"
    elapsed=$((SECONDS - started))
    printf 'self-test %s/%s seconds=%s budget=%s\n' "$pass" "$total" "$elapsed" "$budget"
    # NIT from the v3 review: the suite took ≈5 min with no way to tell slow from hung, and a caller's
    # own timeout truncated it silently. Runtime is now bounded, published, and enforced here.
    [ "$elapsed" -le "$budget" ] ||
        bad "self-test budget — ${elapsed}s exceeds ${budget}s (DESIGN_SPEC_SELFTEST_BUDGET)"
    rm -rf "$tmp" 2>/dev/null
}

# ---------------------------------------------------------------- dispatch
modes=()
require_list=""
report_id=""
while [ $# -gt 0 ]; do
    case "$1" in
        --packages|--routes|--dto|--ops|--counts|--self-test) modes+=("$1") ;;
        --require)      require_list="${2:-}"; [ -n "$require_list" ] || err "--require needs a comma list"; shift ;;
        --report-block) report_id="${2:-}"; [ -n "$report_id" ] || err "--report-block needs a GAP id"; shift ;;
        --all)          modes=(--packages --routes --dto --ops --counts) ;;
        -h|--help)      sed -n '2,/^$/p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *)              err "unknown-mode $1" ;;
    esac
    shift
done
[ "${#modes[@]}" -gt 0 ] || [ -n "$require_list" ] || [ -n "$report_id" ] || modes=(--packages --routes --dto --ops --counts)

for m in "${modes[@]:-}"; do
    case "$m" in
        --packages) mode_packages ;;
        --routes)   mode_routes ;;
        --dto)      mode_dto ;;
        --ops)      mode_ops ;;
        --counts)   mode_counts ;;
        --self-test) mode_self_test ;;
    esac
done
[ -n "$require_list" ] && mode_require "$require_list"
[ -n "$report_id" ] && mode_report_block "$report_id"

if [ "$fail" -ne 0 ]; then
    printf 'design-spec check: %s failure(s)\n' "$fail"
    exit 1
fi
printf 'design-spec check: ok\n'
exit 0

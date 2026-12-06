#!/usr/bin/env bash
# check_design_spec.sh — cross-check the API design specification against src/main.
#
# The design document (docs/superpowers/specs/2026-10-31-utiltools-api-design.md) is only useful as a
# reference when it cannot drift from the shipped server. This gate derives the ground truth from the
# Java sources (package tree, controller mappings, DTO names, OperationType constants) and fails when
# the document disagrees. Read-only: nothing outside a `mktemp -d` scratch dir is ever written.
#
# Modes (combinable; `--all` is the default when no mode is given):
#   --packages        §3 tree covers every package dir and every *.java basename under it;
#                     prints `spec-packages=<n> pkg-dirs=<m>` (n must equal m + 1: the app file)
#   --require LIST    every comma-separated package name is a §3 tree entry (pairs with --packages)
#   --routes          every shipped `METHOD /api/v1/utils/...` route is named in the spec, and no
#                     documented route is unserved
#   --dto             every @RequestBody / ApiResponse<T> payload name used by a controller is named
#   --ops             every OperationType constant is catalogued in §4.4, no invented token appears in
#                     §4.3/§4.4, and a constant with no emitting route is labelled `defined, not routed`
#   --counts          print `spec-route-mentions=<n> spec-route-paths=<m> shipped-routes=<k>`
#                     (m must equal k exactly)
#   --report-block ID reproduce the `- output:` tail of GAP block ID in the discovery report from that
#                     block's own (unchanged) `- evidence:` command
#   --self-test       fail-closed proof: a mutated scratch copy of the spec must fire each check's
#                     pinned literal, and the pristine copy must exit 0
#   --all             --packages --routes --dto --ops --counts
#
# Exit code 0 = every requested check passed, 1 = at least one check failed, 2 = usage error.
# Env overrides (used by --self-test only): DESIGN_SPEC_FILE, DESIGN_SPEC_REPORT.

set -uo pipefail

TOP="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SELF="$TOP/tools/check_design_spec.sh"
SPEC="${DESIGN_SPEC_FILE:-$TOP/docs/superpowers/specs/2026-10-31-utiltools-api-design.md}"
REPORT="${DESIGN_SPEC_REPORT:-$TOP/docs/superpowers/plans/2026-11-07-utiltools-next-implementation-task.md}"
ROOT="$TOP/src/main/java/com/example/utiltools"

fail=0
ok()  { printf 'PASS %s\n' "$*"; }
bad() { printf 'FAIL %s\n' "$*"; fail=$((fail + 1)); }
err() { printf 'error %s\n' "$*" >&2; exit 2; }

[ -f "$SPEC" ] || { printf 'FAIL spec-missing %s\n' "$SPEC"; exit 1; }
[ -d "$ROOT" ] || { printf 'FAIL src-missing %s\n' "$ROOT"; exit 1; }

# ---------------------------------------------------------------- ground truth
# One `METHOD /path` per controller mapping annotation, base path from the class-level @RequestMapping.
shipped_routes() {
    local f
    while IFS= read -r f; do
        awk '
            { line[NR] = $0 }
            END {
                prefix = ""
                for (i = 1; i <= NR; i++) {
                    if (line[i] ~ /^@RequestMapping\(/) {
                        if (match(line[i], /"[^"]*"/)) {
                            prefix = substr(line[i], RSTART + 1, RLENGTH - 2)
                        }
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
                    if (match(line[i], /"[^"]*"/)) sp = substr(line[i], RSTART + 1, RLENGTH - 2)
                    path = prefix sp
                    gsub(/\/+/, "/", path)
                    print verb " " path
                }
            }
        ' "$f"
    done < <(find "$ROOT" -name '*Controller.java' | LC_ALL=C sort)
}

# Every `METHOD /api/v1/utils/...` occurrence in the spec (duplicates kept: they are repeated mentions).
spec_route_mentions() {
    grep -oE '`(GET|POST|PUT|PATCH|DELETE) /api/v1/utils[^`]*`' "$SPEC" | tr -d '`'
}

# Every OperationType constant declared in the enum.
enum_constants() {
    local enum="$ROOT/audit/model/OperationType.java"
    [ -f "$enum" ] && grep -oE '^    [A-Z][A-Z0-9_]*\(' "$enum" | tr -d '( '
}

# Operation tokens named in §4.3's `Operation` column and in §4.4's first column.
spec_operation_tokens() {
    awk '
        /^### 4\.3/ { sec = "43"; next }
        /^### 4\.4/ { sec = "44"; next }
        /^## /      { sec = "";   next }
        sec == "43" && /^\| [0-9]+ \|/ { print $0; next }
        sec == "44" && /^\| `/ { print $0 }
    ' "$SPEC" | grep -oE '`[A-Z][A-Z0-9_]+`' | tr -d '`' | LC_ALL=C sort -u
}

# §4.4 row bodies, one per line, for the "defined, not routed" labelling check.
catalogue_rows() {
    awk '/^### 4\.4/ { s = 1; next } /^## / { s = 0 } s && /^\| `[A-Z][A-Z0-9_]+`/' "$SPEC"
}

shipped="$(shipped_routes | LC_ALL=C sort -u)"
shipped_n="$(printf '%s\n' "$shipped" | grep -c .)"

# ---------------------------------------------------------------- modes
mode_packages() {
    local d f base dirs=0 files=0 missing=0 spec_pkgs
    for d in $(cd "$ROOT" && ls -d */ | tr -d /); do
        dirs=$((dirs + 1))
        grep -qxE "[├└]── ${d}/" "$SPEC" || { bad "package-not-in-tree $d/"; missing=$((missing + 1)); }
        while IFS= read -r f; do
            files=$((files + 1))
            base="$(basename "$f")"
            grep -qF "$base" "$SPEC" || { bad "file-not-in-tree $d/$base"; missing=$((missing + 1)); }
        done < <(find "$ROOT/$d" -name '*.java' | LC_ALL=C sort)
    done
    spec_pkgs="$(grep -cE '^(├──|└──) ' "$SPEC")"
    printf 'spec-packages=%s pkg-dirs=%s\n' "$spec_pkgs" "$dirs"
    [ "$spec_pkgs" -eq $((dirs + 1)) ] ||
        bad "package-count spec-packages=$spec_pkgs != pkg-dirs+1=$((dirs + 1))"
    [ "$missing" -eq 0 ] && ok "packages dirs=$dirs files=$files"
}

mode_require() {
    local list="$1" name missing=0
    local IFS=','
    for name in $list; do
        [ -n "$name" ] || continue
        grep -qxE "[├└]── ${name}/" "$SPEC" || { bad "package-not-in-tree $name/"; missing=$((missing + 1)); }
    done
    [ "$missing" -eq 0 ] && ok "required-packages all-present"
}

mode_routes() {
    local spec_uniq missing extra
    spec_uniq="$(spec_route_mentions | LC_ALL=C sort -u)"
    missing="$(LC_ALL=C comm -23 <(printf '%s\n' "$shipped") <(printf '%s\n' "$spec_uniq") | grep -c .)"
    extra="$(LC_ALL=C comm -13 <(printf '%s\n' "$shipped") <(printf '%s\n' "$spec_uniq") | grep -c .)"
    while IFS= read -r r; do
        [ -n "$r" ] && bad "route-not-in-spec $r"
    done < <(LC_ALL=C comm -23 <(printf '%s\n' "$shipped") <(printf '%s\n' "$spec_uniq"))
    while IFS= read -r r; do
        [ -n "$r" ] && bad "spec-route-not-shipped $r"
    done < <(LC_ALL=C comm -13 <(printf '%s\n' "$shipped") <(printf '%s\n' "$spec_uniq"))
    [ "$missing" -eq 0 ] && [ "$extra" -eq 0 ] && ok "routes shipped=$shipped_n all-named-in-spec"
}

mode_dto() {
    local names missing=0 n=0 name
    names="$( {
        find "$ROOT" -name '*Controller.java' -print0 |
            xargs -0 grep -hoE '@RequestBody[[:space:]]+[A-Za-z0-9_.]+' |
            awk '{print $2}'
        find "$ROOT" -name '*Controller.java' -print0 |
            xargs -0 grep -hoE 'ApiResponse<[A-Za-z0-9_.]+' |
            sed -e 's/^ApiResponse<//'
    } | LC_ALL=C sort -u)"
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        n=$((n + 1))
        grep -qF "\`$name" "$SPEC" || { bad "dto-not-in-spec $name"; missing=$((missing + 1)); }
    done <<< "$names"
    [ "$missing" -eq 0 ] && ok "dto payload-types=$n all-named-in-spec"
}

mode_ops() {
    local constants missing=0 n=0 name tok routed
    constants="$(enum_constants | LC_ALL=C sort -u)"
    [ -n "$constants" ] || { bad "enum-missing $ROOT/audit/model/OperationType.java"; return; }
    while IFS= read -r name; do
        [ -n "$name" ] || continue
        n=$((n + 1))
        grep -qF "\`$name\`" "$SPEC" || { bad "operation-not-catalogued $name"; missing=$((missing + 1)); }
    done <<< "$constants"
    # Reverse direction: a token the enum does not declare is a documented operation that cannot be
    # journalled — a plausible-looking invention is still an invention.
    while IFS= read -r tok; do
        [ -n "$tok" ] || continue
        printf '%s\n' "$constants" | grep -qxF "$tok" || { bad "unknown-operation $tok"; missing=$((missing + 1)); }
    done < <(spec_operation_tokens)
    # A constant with no emitting route must say so on its §4.4 row instead of carrying a route.
    while IFS= read -r routed; do
        [ -n "$routed" ] || continue
        printf '%s' "$routed" | grep -qE '`(GET|POST|PUT|PATCH|DELETE) /api/v1/utils' && continue
        printf '%s' "$routed" | grep -qi 'defined, not routed' && continue
        bad "operation-unrouted-unlabelled $routed"
        missing=$((missing + 1))
    done < <(catalogue_rows)
    [ "$missing" -eq 0 ] && ok "ops constants=$n all-catalogued"
}

mode_counts() {
    local m u
    m="$(spec_route_mentions | grep -c .)"
    u="$(spec_route_mentions | LC_ALL=C sort -u | grep -c .)"
    printf 'spec-route-mentions=%s spec-route-paths=%s shipped-routes=%s\n' "$m" "$u" "$shipped_n"
    [ "$u" -eq "$shipped_n" ] || bad "counts spec-route-paths=$u != shipped-routes=$shipped_n"
}

mode_report_block() {
    local id="$1" block out_text ev_cmd ev_real
    [ -f "$REPORT" ] || { bad "report-missing $REPORT"; return; }
    block="$(awk -v id="### $id" '
        index($0, id) == 1 { s = 1; next }
        s && /^### / { s = 0 }
        s
    ' "$REPORT")"
    [ -n "$block" ] || { bad "report-block-missing $id"; return; }
    out_text="$(printf '%s\n' "$block" | grep -E '^- output: ' | head -1 | sed -E 's/^- output: //; s/^`//; s/`$//')"
    [ -n "$out_text" ] || { bad "report-output-missing $id"; return; }
    ev_cmd="$(printf '%s\n' "$block" | grep -E '^- evidence: ' | head -1 | sed -E 's/^- evidence: //; s/^`//; s/`$//')"
    [ -n "$ev_cmd" ] || { bad "report-evidence-missing $id"; return; }
    ev_real="$(cd "$TOP" && eval "$ev_cmd" 2>&1)"
    if printf '%s' "$ev_real" | grep -qF -- "$out_text"; then
        ok "report-block $id output-reproduced"
    else
        bad "report-output-drift $id recorded=[$out_text] actual=[$(printf '%s' "$ev_real" | tr '\n' ';')]"
    fi
}

# Fail-closed proof. Each mutation of a scratch copy must fire its pinned literal; the pristine copy
# must exit 0 — so a check that silently stops matching cannot pass as green.
mode_self_test() {
    local tmp rc mutated expect name
    tmp="$(mktemp -d)"
    # shellcheck disable=SC2064
    trap "rm -rf '$tmp'" RETURN

    run_on() { DESIGN_SPEC_FILE="$tmp/spec.md" bash "$SELF" --packages --routes --dto --ops >"$tmp/out" 2>&1; echo $?; }

    cp "$SPEC" "$tmp/spec.md"
    rc="$(run_on)"
    if [ "$rc" -eq 0 ]; then ok "self-test pristine-exits-0"
    else bad "self-test pristine-exits-$rc"; sed -n '1,5p' "$tmp/out"; fi

    # 1. a shipped package entry removed from the tree
    expect="package-not-in-tree"
    cp "$SPEC" "$tmp/spec.md"
    grep -vE '^(├──|└──) text/' "$SPEC" > "$tmp/spec.md"
    assert "package-line-deleted"

    # 2. a file basename removed from the tree
    expect="file-not-in-tree"
    grep -vF 'OpenApiConfig.java' "$SPEC" > "$tmp/spec.md"
    assert "file-line-deleted"

    # 3. a shipped route expunged from the document
    expect="route-not-in-spec"
    grep -vF 'GET /api/v1/utils/audit/reaps' "$SPEC" > "$tmp/spec.md"
    assert "route-line-deleted"

    # 4. a documented route the server does not serve
    expect="spec-route-not-shipped"
    cp "$SPEC" "$tmp/spec.md"
    printf '`GET /api/v1/utils/phantom/nope`\n' >> "$tmp/spec.md"
    assert "phantom-route-added"

    # 5. an operation token the enum does not declare, inserted as a §4.3 row
    expect="unknown-operation"
    awk '{ if ($0 ~ /^### 4\.4/ && !done) {
               print "| 999 | `POST /api/v1/utils/text/transform` | `TextController.transform` | `@PostMapping(\"/transform\")` | `TextTransformRequest` | `TextTransformResponse` | `PHANTOM_OPERATION` |"
               done = 1
           }
           print }' "$SPEC" > "$tmp/spec.md"
    assert "invented-operation-added"

    rm -f "$tmp/spec.md" "$tmp/out"
    rmdir "$tmp" 2>/dev/null
}

assert() { # literal already in $expect, label in $1
    local rc
    rc="$(run_on)"
    if [ "$rc" -ne 0 ] && grep -qF "$expect" "$tmp/out"; then
        ok "self-test $1 fires-$expect"
    else
        bad "self-test $1 expected-$expect rc=$rc"
    fi
}

# ---------------------------------------------------------------- dispatch
modes=()
require_list=""
report_id=""
while [ $# -gt 0 ]; do
    case "$1" in
        --packages|--routes|--dto|--ops|--counts|--self-test) modes+=("$1") ;;
        --require)     require_list="${2:-}"; [ -n "$require_list" ] || err "--require needs a comma list"; shift ;;
        --report-block) report_id="${2:-}"; [ -n "$report_id" ] || err "--report-block needs a GAP id"; shift ;;
        --all)         modes=(--packages --routes --dto --ops --counts) ;;
        -h|--help)     sed -n '2,32p' "${BASH_SOURCE[0]}"; exit 0 ;;
        *)             err "unknown-mode $1" ;;
    esac
    shift
done
[ "${#modes[@]}" -gt 0 ] || [ -n "$require_list" ] || [ -n "$report_id" ] || modes=(--packages --routes --dto --ops --counts)

for m in "${modes[@]:-}"; do
    case "$m" in
        --packages)     mode_packages ;;
        --routes)       mode_routes ;;
        --dto)          mode_dto ;;
        --ops)          mode_ops ;;
        --counts)       mode_counts ;;
        --self-test)    mode_self_test ;;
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

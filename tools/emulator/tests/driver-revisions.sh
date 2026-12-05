# shellcheck shell=bash
if ! declare -F gate_selftest_ready >/dev/null || ! gate_selftest_ready; then
    printf '%s\n' 'Use run-device-gate-selftest.sh to run the gate tests.' >&2
    if (return 0 2>/dev/null); then return 2; fi
    exit 2
fi

check=21
driver_case bad-commit
"${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid tag -am 'Synthetic tag' v0 "$commit"
tag=$("${fixture_git[@]}" rev-parse v0)
driver_run 2 --image newest --commit
line_is 'refused: --commit needs a full commit id' "$t/driver.log"
no_contact
driver_run 2 --image newest --commit "$commit" --commit "$commit"
line_is 'refused: --commit needs a full commit id' "$t/driver.log"
no_contact
for revision in "${commit:0:7}" HEAD "${commit^^}" "$tree" "$tag" "$(printf '%040d' 0)"; do
    driver_run 2 --image newest --commit "$revision"
    line_is 'refused: --commit needs a full commit id' "$t/driver.log"
    no_contact
done
finish_check

check=22
# Give each selected commit its own fixture tree; return to C before any run.
original_branch=$("${fixture_git[@]}" symbolic-ref --short HEAD)
fixture_commit() { "${fixture_git[@]}" -c user.name=Gate -c user.email=gate@example.invalid commit -qm "$1"; }
"${fixture_git[@]}" switch -qc fixture-ignored "$commit"
printf 'ignored.txt\n' >"$repo/.gitignore"
: >"$repo/ignored.txt"
"${fixture_git[@]}" add .gitignore
"${fixture_git[@]}" add -f ignored.txt
fixture_commit 'Tracked ignored file'
d=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -qc fixture-export-ignore "$commit"
printf 'README.md export-ignore\n' >"$repo/.gitattributes"
"${fixture_git[@]}" add .gitattributes
fixture_commit 'Export ignored file'
e=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -qc fixture-replace "$commit"
printf 'replacement README\n' >"$repo/README.md"
"${fixture_git[@]}" add README.md
fixture_commit 'Replacement tree'
f=$("${fixture_git[@]}" rev-parse HEAD)
"${fixture_git[@]}" switch -q "$original_branch"
readme_sha=$("${fixture_git[@]}" show "$commit:README.md" | sha256sum)

source_is_c() {
    cleaned
    provenance_is "SOURCE=$commit" "TREE=$tree" DIRTY=clean
    line_is "${readme_sha%% *}  ./README.md" "$t/gradle-src.txt"
}

driver_case dirty-explicit
printf 'modified in checkout\n' >"$repo/README.md"
printf 'untracked in checkout\n' >"$repo/extra.txt"
driver_run 0 --image newest --commit "$commit"
source_is_c
not_matching '^\./extra\.txt$' "$t/gradle-files.txt"
line_is 'modified in checkout' "$repo/README.md"
line_is 'untracked in checkout' "$repo/extra.txt"
"${fixture_git[@]}" restore -- README.md
rm -f -- "$repo/extra.txt"

for revision in "$d" "$e"; do
    driver_case tree-mismatch
    driver_run 2 --image newest --commit "$revision"
    if written=$(grep -E '^HARNESS_ERROR source-tree [0-9a-f]{40}$' "$t/driver.log"); then
        provenance_is "OUTCOME=$written" "SOURCE=$revision" "TREE=$("${fixture_git[@]}" rev-parse "$revision^{tree}")" DIRTY=-
    else fail_case source-tree-diagnostic; fi
    cleaned
    short_evidence
    absent_path "$t/gradlew.calls"
    absent_path "$t/nix-stage.txt"
done

driver_case replacement
"${fixture_git[@]}" replace "$commit" "$f"
driver_run 0 --image newest --commit "$commit"
source_is_c
"${fixture_git[@]}" replace -d "$commit" >/dev/null

driver_case selector
GIT_DIR=$other/.git GIT_WORK_TREE=$other driver_run 0 --image newest
source_is_c
printf '%s\n' "$rundir/src" develop .#emulator --command bash tools/emulator/run-device-gate.sh \
    --remote "$run" newest "$commit" "$tree" gate | cmp -s -- - "$t/nix-stage.txt" ||
    fail_case default-remote-arguments

# The selected archive has its own entry point with the old launcher arity.
# Stop at that boundary after recording the call. There is no stage export.
"${fixture_git[@]}" switch -qc fixture-legacy-launch "$commit"
cat >"$driver" <<'LEGACY_LAUNCH'
#!/usr/bin/env bash
if [[ $# != 5 || $1 != --launch ]]; then
    printf '%s\n' 'HARNESS_ERROR remote-entry'
    exit 2
fi
printf '%s\n' "$PWD" "$@" >"$GATE_TEST_ROOT/legacy-launch.calls"
printf '%s\n' 'HARNESS_ERROR image'
exit 2
LEGACY_LAUNCH
"${fixture_git[@]}" add -- tools/emulator/run-device-gate.sh
fixture_commit 'Four-argument launcher'
legacy=$("${fixture_git[@]}" rev-parse HEAD)
legacy_tree=$("${fixture_git[@]}" rev-parse 'HEAD^{tree}')
"${fixture_git[@]}" switch -q "$original_branch"

driver_case legacy-launch
driver_run 3 --image newest --commit "$legacy"
printf '%s\n' "$rundir/src" --launch "$run" newest "$legacy" "$legacy_tree" |
    cmp -s -- - "$t/legacy-launch.calls" || fail_case legacy-launch-arguments
line_is '[wpisnik-emulator] HARNESS_ERROR image' "$t/driver.log"
provenance_is "SOURCE=$legacy" "TREE=$legacy_tree" DIRTY=clean
finish_check

#!/usr/bin/env bash
# Runs imports for the Import workflow, ten entries to a batch, each batch committed to main on its own.
#
# Queue mode (LIST empty): works through imports/queue.txt from the top. After each batch the queue
# line is moved on past what was done, in the same commit, so the queue always says what's left and a
# run that stops loses nothing. A finished line is removed and the next one started. When time runs
# short, the workflow starts itself again for what's left (NEXT_RUN=1 in $GITHUB_OUTPUT).
# One-off mode (LIST set, from Run workflow): imports that list's lines and leaves the queue alone.
#
# A queue line: "<list> <how many> [update]": how many is 0 for all, N for the first N, a range of
# lines A-B, or A- for line A to the end (entries added to the list later are taken too); update
# imports entries already here again (else they're skipped). Lists under imports/full/ put new
# series and movies in full/ (the full database only) rather than data/ (core): docs/database.md.
set -uo pipefail

QUEUE=imports/queue.txt
DEADLINE=$(( $(date +%s) + ${BUDGET_MINUTES:-290} * 60 ))
TMP="${RUNNER_TEMP:-$(mktemp -d)}"
NOTES="$TMP/notes.txt"; : > "$NOTES"
ok=0; failed=0; summary=""; TIER=""

entries() { sed 's/#.*//' "$1" | grep -E '^[[:space:]]*(series|movie)[[:space:]]+Q[0-9]+' || true; }

# The number of the queue's first line that isn't a comment, or nothing.
first_line() { awk '{ l = $0; sub(/#.*/, "", l); if (l ~ /[^[:space:]]/) { print NR; exit } }' "$QUEUE"; }

# Imports one list file's entries; true if it went through (its files are then staged, so putting
# data/ and full/ back after a later failure keeps them), else both are put back as last staged.
# TIER is --full for a list under imports/full/, else empty.
import_file() {
    if ./gradlew -q :tools:run --args="import list $1 $2 $TIER" 2>&1 | tee "$TMP/out.txt"; then
        grep '^  - ' "$TMP/out.txt" >> "$NOTES" || true
        git add -A data full
        return 0
    fi
    git checkout -q -- data full && git clean -q -fd data full
    return 1
}

# --full for a list under imports/full/, else nothing.
tier_of() { case "$1" in imports/full/*) echo --full ;; *) echo "" ;; esac; }

# Imports one batch file. A batch that fails is tried again an entry at a time, so one entry that
# can't be imported leaves out only itself (reported); batch_ok=0 when nothing went through.
run_batch() {
    batch_ok=1
    local batch=$1 skip=$2
    echo "::group::$(tr '\n' ' ' < "$batch")"
    if import_file "$batch" "$skip"; then
        ok=$((ok + 1))
    elif [ "$(wc -l < "$batch")" -le 1 ]; then
        echo "::warning::An entry failed and was left out: $(tr '\n' ' ' < "$batch")"
        failed=$((failed + 1))
        batch_ok=0
    else
        echo "The batch failed; trying its entries one at a time."
        local went=0 line
        while IFS= read -r line; do
            printf '%s\n' "$line" > "$TMP/one.txt"
            if import_file "$TMP/one.txt" "$skip"; then
                went=$((went + 1))
            else
                echo "::warning::An entry failed and was left out: $line"
                failed=$((failed + 1))
            fi
        done < "$batch"
        if [ "$went" -gt 0 ]; then ok=$((ok + 1)); else batch_ok=0; fi
    fi
    echo "::endgroup::"
}

# Commits data and the queue and pushes to main. Fails (after putting main back) if main changed
# in a way that can't be put together with this commit; the next run then does the batch again.
commit_and_push() {
    git add -A data full "$QUEUE"
    git commit -q -m "$1" || return 0
    for _ in 1 2 3; do
        if ! git pull -q --rebase --autostash origin main; then
            git rebase --abort 2>/dev/null
            git reset -q --hard origin/main
            echo "::warning::main changed alongside this run (the queue edited?); this batch will be done again."
            return 1
        fi
        git push -q origin HEAD:main && return 0
        sleep 5
    done
    return 1
}

drop_line() { # line number, message
    sed -i "${1}d" "$QUEUE"
    commit_and_push "$2"
}

if [ -n "${LIST:-}" ]; then
    [[ "$LIST" =~ ^imports/(full/)?[A-Za-z0-9._-]+\.txt$ ]] || { echo "::error::Not an import list: '$LIST'"; exit 1; }
    TIER=$(tier_of "$LIST")
    [ -f "$LIST" ] || { echo "::error::No such list: $LIST"; exit 1; }
    [[ "${FIRST:-0}" =~ ^[0-9]+(-[0-9]+)?$ ]] || { echo "::error::Not a number or range: '$FIRST'"; exit 1; }
    skip=--skip-existing; [ "${UPDATE:-false}" = true ] && skip=""
    entries "$LIST" > "$TMP/all.txt"
    case "${FIRST:-0}" in
        *-*) sed -n "${FIRST%-*},${FIRST#*-}p" "$TMP/all.txt" > "$TMP/todo.txt" ;;
        0) cp "$TMP/all.txt" "$TMP/todo.txt" ;;
        *) head -n "$FIRST" "$TMP/all.txt" > "$TMP/todo.txt" ;;
    esac
    mkdir -p "$TMP/batches"; split -l 10 -d -a 4 "$TMP/todo.txt" "$TMP/batches/b"
    for batch in "$TMP"/batches/b*; do
        [ -f "$batch" ] || continue
        run_batch "$batch" "$skip"
        commit_and_push "Import from $LIST: $(grep -o 'Q[0-9]*' "$batch" | tr '\n' ' ')" || true
    done
    summary="Imported from $LIST."
else
    while :; do
        if [ "$(date +%s)" -ge "$DEADLINE" ]; then
            summary="Stopped for time; the next run carries on."
            [ -n "$(first_line)" ] && echo "next_run=1" >> "${GITHUB_OUTPUT:-/dev/null}"
            break
        fi
        n=$(first_line)
        if [ -z "$n" ]; then summary="The queue is done."; break; fi
        read -r list range mode _ < <(sed -n "${n}p" "$QUEUE" | sed 's/#.*//') || true
        range="${range:-0}"
        if ! [[ "$list" =~ ^imports/(full/)?[A-Za-z0-9._-]+\.txt$ ]] || [ ! -f "$list" ] || ! [[ "$range" =~ ^[0-9]+(-[0-9]*)?$ ]] || ! [[ "${mode:-}" =~ ^(update)?$ ]]; then
            echo "::error::Dropped a queue line that isn't '<list> <how many> [update]' for an existing imports/*.txt: $(sed -n "${n}p" "$QUEUE")"
            drop_line "$n" "Import queue: drop a line that can't be read" || break
            continue
        fi
        TIER=$(tier_of "$list")
        skip=--skip-existing; [ "${mode:-}" = update ] && skip=""
        entries "$list" > "$TMP/all.txt"
        total=$(wc -l < "$TMP/all.txt")
        open=""
        case "$range" in
            *-) start=${range%-}; end=$total; open=1 ;;
            *-*) start=${range%-*}; end=${range#*-} ;;
            0) start=1; end=$total; open=1 ;;
            *) start=1; end=$range ;;
        esac
        [ "$end" -gt "$total" ] && end=$total
        [ "$start" -lt 1 ] && start=1
        if [ "$start" -gt "$end" ]; then
            drop_line "$n" "Import queue: $list done" || break
            continue
        fi
        stop=$((start + 9)); [ "$stop" -gt "$end" ] && stop=$end
        sed -n "${start},${stop}p" "$TMP/all.txt" > "$TMP/batch.txt"
        run_batch "$TMP/batch.txt" "$skip"
        if [ "$stop" -ge "$end" ]; then
            sed -i "${n}d" "$QUEUE"
        else
            to=$end; [ -n "$open" ] && to=""
            sed -i "${n}s|.*|$list $((stop + 1))-$to${mode:+ $mode}|" "$QUEUE"
        fi
        message="Import from $list, lines $start-$stop: $(grep -o 'Q[0-9]*' "$TMP/batch.txt" | tr '\n' ' ')"
        [ "$batch_ok" = 1 ] || message="Import queue: $list lines $start-$stop failed and were left out (see the run's log)"
        if ! commit_and_push "$message"; then
            summary="Stopped because main changed alongside the run; the next run carries on."
            echo "next_run=1" >> "${GITHUB_OUTPUT:-/dev/null}"
            break
        fi
    done
fi

{
    echo "## Import"
    echo
    echo "$summary Batches imported: $ok. Entries left out: $failed."
    echo
    if [ -z "${LIST:-}" ]; then
        echo "### Still queued"
        echo
        echo '```'
        sed 's/#.*//' "$QUEUE" | grep -v '^[[:space:]]*$' || echo "(nothing)"
        echo '```'
        echo
    fi
    echo "### Notes for a person to look at"
    echo
    if [ -s "$NOTES" ]; then head -c 60000 "$NOTES"; else echo "None."; fi
} >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"

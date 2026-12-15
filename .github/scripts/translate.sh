#!/usr/bin/env bash
# Translates into English the premises that have none (translate-premises.py), for the Import
# workflow after its batches: formats and validates the result and commits it to main. A translation
# that fails validation is dropped whole and the next run tries again.
set -uo pipefail

MODELS="${MT_MODELS:-$HOME/.cache/nmdb-mt}"
python3 -m venv "$RUNNER_TEMP/mt" || exit 1
"$RUNNER_TEMP/mt/bin/pip" install -q -r .github/scripts/translate-requirements.txt || exit 1
"$RUNNER_TEMP/mt/bin/python" -I .github/scripts/translate-premises.py . "$MODELS" \
    --limit "${TRANSLATE_LIMIT:-400}" --minutes "${TRANSLATE_MINUTES:-15}" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}" || exit 1

[ -n "$(git status --porcelain data)" ] || exit 0
git config user.name "github-actions[bot]"
git config user.email "41898283+github-actions[bot]@users.noreply.github.com"
./gradlew -q :tools:run --args="format" > /dev/null
if ! ./gradlew -q :tools:run --args="validate"; then
    git checkout -- data
    echo "::warning::The translated premises didn't validate and were left out; the next run tries again."
    exit 0
fi
count=$(git status --porcelain data | wc -l)
git add data
git commit -q -m "English premises for $count entries, machine-translated (OPUS-MT)"
for _ in 1 2 3 4; do
    if ! git pull -q --rebase --autostash origin main; then
        git rebase --abort 2>/dev/null
        git reset -q --hard origin/main
        echo "::warning::main changed alongside the translations; the next run translates them again."
        exit 0
    fi
    git push -q origin HEAD:main && exit 0
    sleep 10
done
echo "::warning::The translated premises couldn't be pushed; the next run translates them again."

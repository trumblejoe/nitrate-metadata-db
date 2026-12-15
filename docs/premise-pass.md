# The daily premise pass

Most films' premises come from French, Portuguese or Spanish Wikipedia, as English Wikipedia's film articles retell the whole plot instead. A scheduled Claude task writes them in English once a day, with nobody involved, by following this page. Until it does, the plugin gives a title without an English premise its English overview.

## What it writes

An English premise for every series and film that has a premise in another language but none in English: the story's setup, as a streaming service's details page introduces a title.

- **Perfect English, not a literal translation.** It reads as if written in English by a good editor: idiomatic, clear, well punctuated, in the present tense.
- **The names English viewers know.** Characters, places, organisations and titles as English releases call them (Hiccup and Berk, not the French release's Harold and Beurk; Ash, not Sacha; the League of Shadows, not the Ligue des Ombres). Where there's no English name, the source's stays.
- **Nothing the source doesn't say.** No story, cast, dates, outcomes or facts from memory, even well-known ones. Leave out nothing of substance, and keep about the source's length. Leave out notes about the source's own translation (what a name is in the French release) and Wikipedia's citation tags.
- **Plain text only:** no markdown, quotation marks around the whole text, or notes. Keep paragraph breaks.

Review (the Audit workflow) checks every number in it against the source and raises an alert for one that isn't there (`docs/governance.md`).

## Steps

From the repository's root, on an up-to-date `main`:

1. `python3 -I .github/scripts/premise-pass.py list /tmp/premises` lists the work, up to 600 premises a day, in files of 50 (`in0.json`, `in1.json`…: `id`, `title`, `lang`, `text`). If there are none, stop.
2. For each `in<k>.json`, write `/tmp/premises/out<k>.json`: a JSON array of `{"id": …, "en": …}`, one for each entry, in the same order, following "What it writes" above. With more than two files, hand them to subagents, a few files each, with this page's "What it writes" as their brief.
3. `python3 -I .github/scripts/premise-pass.py apply /tmp/premises` checks each and writes those that pass (marked `ai_generated` with their Wikipedia edition). Look at what it left out; fix and apply again if it's quick, else leave them for tomorrow.
4. `./gradlew -q :tools:run --args="format"`, then `./gradlew -q :tools:run --args="validate"`, which must pass. If it doesn't, fix what it names or drop those files (`git checkout -- <file>`).
5. Commit as the owner, author and committer both: `GIT_COMMITTER_NAME=trumblejoe GIT_COMMITTER_EMAIL=trumblejoe@gmail.com git commit --author="trumblejoe <trumblejoe@gmail.com>" -m "English premises for <n> series and films, written from other Wikipedias"`, staging only `data/`.
6. `git pull --rebase origin main` (the Import workflow commits all day), then `git push origin main`, retrying a few times if main moved.

It changes only premises in `data/`: nothing else, and never a locked entry (the list leaves them out).

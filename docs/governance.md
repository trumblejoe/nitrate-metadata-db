# Protecting the data

Anyone can propose changes; these keep the data trustworthy, and record who changed what.

## Who may change what

| Who | May change |
| --- | --- |
| The owner (`governance/trusted.json`) | Everything, always |
| Trusted people (`governance/trusted.json`, chosen by the owner) | Locked entries; workflows, tools and the plugin, with a warning |
| The Import workflow | What it imported (values credited to Wikidata or Wikipedia), never locked entries |
| Everyone else | Unlocked entries, through pull requests |

**Locks.** A series or movie considered complete and accurate can be locked (`./gradlew :tools:run --args="lock tv-… --reason=\"…\""`, listed in `governance/locks.json`). After that only the owner and trusted people can change it, and imports skip it. `unlock`, `trust <GitHub login>` and `untrust` do the rest. Only the owner may change `governance/`.

## The checks

`nmdb review` looks at a change field by field and reports:

| Severity | What |
| --- | --- |
| Blocked | A locked entry changed by someone not allowed to; `governance/` changed by anyone but the owner; workflows, tools, plugin or licenses changed by someone not trusted; the audit log edited; a person crediting their own value to Wikidata or Wikipedia, or changing a credited value without removing the credit; text that could carry code (markup, scripts, links, invisible characters) |
| Warning | An entry deleted, a fifth or more of an entry's values removed, more than 5 episodes removed, matching ids (IMDb, TheTVDB, TMDB…) changed or removed, an ordering removed, more than 50 entries changed at once, trusted people changing workflows or tools |
| Note | The same things done by the owner or trusted people, for the record |

Who may do what is read from the change's *base*, so a change can't unlock an entry or trust its own author on the way in.

- **Review workflow**: runs on every pull request, posts the findings on it, and fails when something is blocked. It runs the review tools from the base branch, never from the pull request, so a pull request can't change the rules it's checked by.
- **Audit workflow**: runs on every change to `main` (including each Import commit), appends a line per change to `audit/<year>-<month>.jsonl` (time, revisions, who, their role, every entry and field changed, the findings), and opens an issue labelled `audit-alert` when something was blocked or needs a look. GitHub notifies the owner of new issues.
- **Validation** (Build workflow, every push and pull request): plain text only everywhere (no markup, scripts, entities, links or invisible characters), on top of the format checks.

## Settings to turn on (repository Settings, once)

These make the checks binding; without them they only report.

1. **Branches → Add branch ruleset** (or branch protection) for `main`:
   - Require a pull request before merging, with **Require review from Code Owners** (`.github/CODEOWNERS` gives the owner `governance/`, workflows, tools and plugin).
   - Require status checks to pass: **Review**, **validate**, **plugin**.
   - Block force pushes and deletions.
   - Bypass list: the owner, and **GitHub Actions** (so the Import and Audit workflows can commit).
2. **Actions → General → Workflow permissions**: read and write (the Import and Audit workflows commit; the Review workflow comments).
3. **Notifications**: watch the repository (or at least issues) to get audit alerts by email.

Rulesets on a private repository need a paid GitHub plan; on a free plan the checks still run and alert, but can't stop a merge.

## Text and code injection

- The data is plain text, checked by the validator and the review (see `docs/data-format.md`, "Plain text"). Imports clean what Wikidata and Wikipedia send.
- The plugin strips markup and invisible characters again before handing text to Jellyfin, so nothing slips through even if a bad database were installed.
- Workflows never put pull request text (titles, branch names, file contents) into shell commands: values go through environment variables, and pull request code is never run with write access.
- The review's Markdown escapes text from the data before GitHub shows it.

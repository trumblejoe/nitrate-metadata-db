# Protecting the data

Anyone can propose changes; these keep the data trustworthy, and record who changed what.

## Who may change what

| Who | May change |
| --- | --- |
| The owner (`governance/trusted.json`) | Everything, always |
| Trusted people (`governance/trusted.json`, chosen by the owner) | Locked entries; workflows, tools and the plugin, with a warning |
| The Import workflow | What it imported (values credited to Wikidata or Wikipedia), never locked entries |
| Everyone else | Unlocked entries, through pull requests |

**Locks.** A series, movie or collection considered complete and accurate can be locked (`./gradlew :tools:run --args="lock tv-… --reason=\"…\""`, listed in `governance/locks.json`). After that only the owner and trusted people can change it, and imports skip it. `unlock`, `trust <GitHub login>` and `untrust` do the rest. Only the owner may change `governance/`.

## The checks

`nmdb review` looks at a change field by field and reports:

| Severity | What |
| --- | --- |
| Blocked | A locked entry changed by someone not allowed to; `governance/` changed by anyone but the owner; workflows, tools, plugin or licenses changed by someone not trusted; the audit log edited; a person crediting their own value to Wikidata or Wikipedia, or changing a credited value without removing the credit (AI-written text excepted: it rightly names the source it was written from, and is checked against it instead); text that could carry code (markup, scripts, links, invisible characters) |
| Warning | An entry deleted, a fifth or more of an entry's values removed, more than 5 episodes removed, matching ids (IMDb, TheTVDB, TMDB…) changed or removed, an ordering removed, more than 50 entries changed at once, trusted people changing workflows or tools, AI-written text with a name or number its source doesn't have (see below) |
| Note | The same things done by the owner or trusted people, for the record |

**AI-written text is checked against its source** (`AiCheck.kt`): every number in it, and, for text in its source's language (condensed rather than translated), every name, must be in the text it was written from: what the entry keeps (the premise it was translated from, or that edition's overview), else the whole Wikipedia article, which review reads. Anything else may have come from the AI's memory, which the rules forbid, so it's a warning. A translation's names aren't checked (it rightly changes them: "Pologne" is "Poland"), and numbers a source writes in words (ages, round thousands, decades) may come out as digits.

Who may do what is read from the change's *base*, so a change can't unlock an entry or trust its own author on the way in.

- **Review workflow**: runs on every pull request and shows the findings to the contributor. It's for their information: a pull request can change this workflow, so the decision is the Merge workflow's.
- **Merge workflow**: runs from `main` after each Review, checks the pull request again with `main`'s tools (only reading its files), and:
  - **merges it** (squashed, and logged in `audit/`) when it changes only `data/`, validates, and the review finds nothing blocked and nothing to look at;
  - **holds it**, labelled `needs-review` with the findings as a comment, when there's a warning or it changes anything outside `data/`. The owner or a trusted person merges it, or closes it, whenever they get to it;
  - **refuses it**, labelled `blocked` with the reasons, when something is blocked. It's never merged as it is.
- **Audit workflow**: runs on every change to `main` (every push and each Import commit), appends a line per change to `audit/<year>-<month>.jsonl` (time, revisions, who, their role, every entry and field changed, the findings), and **puts back blocked changes automatically**: each file with a blocked change is restored to what it was before, in a commit of its own. It opens an issue labelled `audit-alert` when something was blocked or needs a look; GitHub notifies the owner of new issues. (Files under `.github/workflows/` are the one thing a workflow can't put back; the alert says to.)
- **Release workflow**: publishes only after the Audit or Merge workflow has run, so a blocked change is undone before it could be published.
- **Validation** (Build workflow, every push and pull request): plain text only everywhere (no markup, scripts, entities, links or invisible characters), on top of the format checks.

## No settings needed

All of this lives in the repository's files: no branch protection, rulesets or required reviews to set up or keep in step, and nobody has to approve anything in time. Clean contributions go in on their own, problems are refused or undone on their own, and only the in-between cases wait for a person.

- Watch the repository (at least issues) to get audit alerts by email.
- People with write access to the repository can push to `main` directly. Their pushes are still reviewed, logged and put back when blocked, but someone with write access could also change the workflows themselves, so give write access only to people you'd trust with the repository; everyone else contributes through pull requests (or through the Jellyfin plugin, which opens pull requests for them).

## Text and code injection

- The data is plain text, checked by the validator and the review (see `docs/data-format.md`, "Plain text"). Imports clean what Wikidata and Wikipedia send.
- The plugin strips markup and invisible characters again before handing text to Jellyfin, so nothing slips through even if a bad database were installed.
- Workflows never put pull request text (titles, branch names, file contents) into shell commands: values go through environment variables, and pull request code is never run with write access.
- The review's Markdown escapes text from the data before GitHub shows it.

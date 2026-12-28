# Design (draft)

## Goal

Give Jellyfin servers a dependable, free metadata source for TV and movies, matching what users rely on TheTVDB for today, and do it with data under an open license.

## Decisions

- **Stack:** Kotlin for tooling (same as Nitrate's core). The Jellyfin plugin is C# (Jellyfin plugins must be .NET).
- **Storage:** no database server. Plain files in git are the source of truth, and CI builds a SQLite file from them (see below).
- **Plugin:** a separate plugin in this repo, not part of Nitrate Companion.
- **Licenses:** data under CC BY-SA 4.0, so no one can take it and lock it up again; GPL-3.0 for the plugin (it builds on Jellyfin's libraries); AGPL-3.0 for tooling and any service code. See `LICENSE.md`.
- **AI training:** text and data mining rights are reserved under EU law (Article 4(3) of Directive 2019/790), so the CC BY-SA terms are the only permission to mine or train on the data. The reservation must also be machine-readable: put it in the SQLite file's metadata table, the release manifest and the data dumps, and, if there is ever a website, in `robots.txt` (blocking AI crawlers) and `/.well-known/tdmrep.json`.
- **Hosting:** none. GitHub Actions builds and publishes, and the plugin queries a local copy of the database. The repo is public (since 2026-12-12): anyone can read it and download releases without signing in, and anyone can open a pull request, which waits for the owner or a trusted person unless its author is a collaborator.
- **Smart tags:** series, episodes and movies carry tags from a shared list (`data/tags.json`): themes, moods, settings, eras, styles and content notes. An AI may suggest tags, but only from the openly licensed data we pulled, never from memory, and each suggestion is marked `ai_generated` with its source so people can confirm or remove it, and admins can leave AI tags out.
- **AI-written text:** an AI may condense, fill out or translate summaries, using only facts in our openly licensed sources. Such text stays CC BY-SA, credits its source, and is marked as AI-written (`ai_generated`). No summaries are written from an AI's memory: it may misremember, and it can't show its text isn't drawn from TheTVDB or TMDB. A translation into English aims at natural English, not a literal rendering: it uses the names English-speaking viewers know a work by (Hiccup and Berk, not the French release's Harold and Beurk; Ash, not Sacha), but adds no story, cast or facts its source doesn't give.
- **Sources:** only openly licensed sources listed in `data/sources.json`, each checked before it's added. Every imported value carries its provenance; values without one are contributors'. Imports update only their own values.
- **Editing:** in Nitrate, next to its existing *Manage* metadata screen. Nitrate sends edits to the plugin on the server, and the plugin, signed in to GitHub (device flow), opens the pull request, which CI then validates. All GitHub access stays in the plugin: Nitrate never holds a GitHub token.

## Pieces

### 1. Data, as files in git

- One file per series (with its seasons and episodes) and one per movie and per person, at `data/<folder>/<2 characters of the id>/<id>.json` (format: `data-format.md`). Metadata rarely changes, so git's history is the edit history, and pull requests are the review and moderation step.
- **CI** checks every pull request (`nmdb validate`: canonical form, ids, references to people and genres, duplicate external ids, episode orderings and specials placement). On each push to `main`, the release workflow builds `nitrate-metadata.sqlite` and publishes it as a GitHub Release with a manifest the plugin checks for updates, but only when the data changed (`database.md`).
- Later, if needed: smaller delta files between releases, a website editor that opens pull requests for people without git, and a hosted read API for anyone who wants one.

### 2. Jellyfin provider plugin

Implements Jellyfin's provider interfaces:

| Interface | For |
| --- | --- |
| `IRemoteMetadataProvider<Series, SeriesInfo>` | Series search + metadata |
| `IRemoteMetadataProvider<Season, SeasonInfo>` | Seasons |
| `IRemoteMetadataProvider<Episode, EpisodeInfo>` | Episodes, by number in the chosen ordering, or by air date |
| `IRemoteMetadataProvider<Movie, MovieInfo>` | Movies |
| `IRemoteMetadataProvider<Person, PersonLookupInfo>` | People |
| `IRemoteImageProvider` | Posters, backdrops, logos, banners, thumbs, episode stills |
| `IExternalId` | The `NitrateDb` id, plus links on item pages |

The plugin downloads the SQLite release, keeps it up to date in the background, and answers every lookup locally: no API calls per item, no rate limits, and it works offline.

Plugin settings: preferred language(s), episode ordering, image language preferences, update source (for mirrors).

Lookup should also work from ids the library already has (TVDB, TMDB, IMDb ids in NFOs or folder names like `[tvdbid-12345]`), so moving an existing library over is painless.

## Data model (first pass)

- **Series**: titles and aliases per language, overview (encyclopedic) and premise (the story's setup), status, first/last aired, networks, genres, content ratings by country, runtime, original language/country.
- **Seasons and episodes** with multiple **orderings**: aired, DVD, absolute, alternate/story, and specials placed relative to regular episodes (airs-before/after season/episode). This is TheTVDB's core strength and the main thing to get right.
- **Movies**: titles, overview, premise, tagline, release dates per country, ratings, runtime, studios.
- **Collections**: franchises, film series and lists, films and series together, as records of their own that name their titles (and other collections), with orders such as story order.
- **People and credits**: cast with character names and order, crew with jobs, per series/episode/movie.
- **Artwork**: typed, language-tagged, with size, uploader and vote/score.
- **Tags**: themes, moods, settings, eras, styles and content notes, each marked with its source and whether an AI suggested it.
- **Translations** for every text field.
- **External ids**: TVDB, TMDB, IMDb, Wikidata, AniDB and others, so items can be matched across sources. An item whose ids point to different entries is never matched by itself, and the plugin only adds ids an item lacks, never replacing one another provider set (`plugin/README.md`, "Matching").

## Where the data comes from

- **Wikidata** (CC0, so it can go into a CC BY-SA database) to seed series, movies, people, episode lists and cross-ids, and **Wikipedia** (CC BY-SA 4.0) for summaries and its episode lists, which number seasons Wikidata has incomplete and check Wikidata's episode counts and air dates (read through Wikipedia's API, or for big imports from one pass over Wikimedia's twice-monthly download, never by scraping other sites), through `nmdb import` (see `docs/importing.md`). Every value records its source, so imports never overwrite contributors' work and a source can be taken out again (`nmdb remove-source`).
- **TVmaze** (CC BY-SA 4.0) would fill the episode lists Wikidata lacks (reality and panel shows). Not added yet: the owner wants to start with sources run by non-profits; adding it is one entry in `data/sources.json` and an importer for its API.
- **Community contributions** for everything else, episode data and artwork above all.
- **User libraries**: an opt-in way for Jellyfin admins to submit corrections they made locally.
- Data from TheTVDB, TMDB or IMDb is **not** copied: their terms forbid it, and the database would carry their restrictions. Their ids are stored only to match items, and are taken from Wikidata or TVmaze, not from their APIs.
- Their sites and APIs are **not** used at all, not even to check or compare our data. Checking against them would risk making our data a derivative of theirs. Our sources check each other instead, and people resolve where they disagree.

## Known problems in other databases

What TV metadata commonly gets wrong, and where this project stands:

| Problem | Here |
| --- | --- |
| **Different cuts of a show** (a broadcast run later re-edited for streaming into a different number of episodes) squeezed into one episode list, so one version's files never match | Handled: each cut's episodes are separate entries with their own ordering, sharing the episodes they have in common. A series can have several of each type (two streaming services' versions), each saying who made it, plus any number of fan cuts and their versions. |
| **Alternate orders treated as second-class**: incomplete, unnamed, or missing for whole seasons | Partly: every ordering is checked like `aired` (no duplicates, no unknown episodes, specials placed against seasons that exist) and can say what it is (`name`, `description`). Orderings may still leave episodes out; whether to require complete ones is open. |
| **Specials floating** with no place in the story | Handled: `airs_before_*` / `airs_after_season` per ordering, checked. |
| **Specials all alike**: recaps and featurettes mixed in with films and webisodes, minisodes either split up or lumped together | Handled: each special has a `kind` (bonus kinds apart), and a webisode series is both its installments and one combined special naming them (`parts`), so it can be watched either way. Extended and other cuts of an episode are specials naming it (`cut_of`), so apps can offer them from the episode. |
| **Absolute numbering for anime** | Handled: the `absolute` ordering. |
| **Titles only in one language**, or the original title lost | Handled: every text is per language, with the original language required for titles. |
| **Seasons called something else** (Parts, Volumes, Series) | Handled: season names per ordering and language. |
| **Air dates differ by country** | Not yet: one first-air date per episode. |
| **Which episodes of one cut match another** (to carry watched state across cuts) | Not yet. |
| **Choosing the cut automatically** from the files a library has | Not yet: the admin picks an episode order type in Jellyfin, or an ordering's key in the metadata editor. The plugin could later suggest one by comparing episode counts and runtimes. |

## Decided: home-video editions (schemas 8 and 9, 2026-12)

Series and movies have a small `editions` section, filled in by contributors: format, region, release date, resolution, HDR formats, best audio, disc count, running time, which cut it holds (name and description) and, for series, which ordering its discs follow. Nothing is imported or copied from Blu-ray.com (its terms forbid it). Reviews, scores, prices, cover art, packaging and barcodes stay out, and so does streaming quality. The best available version isn't stored: the build ranks each entry's editions (resolution, then HDR, then audio), and the plugin serves them best first to the apps. Schema 9 added a running time per edition, since cuts differ in length.

## Decided: core and full databases (2026-12-15)

Indexing every title Wikidata knows (about 113,000 films and 19,000 series with an English article) would make each server's first download 1.5–2 GB and the repository far past GitHub's recommended size, mostly for titles few libraries have. So there are two databases (`database.md`, "Core and full"): **core**, which the plugin downloads, holds the titles most libraries have (Discover's backfill down to 15 Wikipedias, new titles, the anime lists, American series down to 8 Wikipedias, anything asked for) with text in English and Japanese only; **full** adds everything else, in every language, from its own folder `full/`, and is published only by hand until the plugin can use it. Dropping the other languages took the download from 161 MB to 116 MB; nearly all of what's left is English (episode summaries alone are 65 MB). The data files keep every language, as full's text and as the sources English premises are written from. `full/` sits in this repository while it's small; it can move to a repository of its own if it grows, since nothing but the tools' folder list names it.

## Decided: the plugin updates itself (2026-12)

Jellyfin installs and updates plugins only from public catalogs, and the repository is private, so the plugin updates itself through its own GitHub sign-in: the Build workflow publishes each changed, tested build to a fixed `plugin` release, and the plugin checks it with every database update, verifies the download and unpacks it beside the running copy for the next restart. Publishing the plugin through the Nitrate Companion's public catalog was the alternative, but would make the plugin downloadable by anyone while the repository is private. The repository is public now (2026-12-12), so a catalog can take over (`backlog.md`).

## Open questions

1. **Artwork:** decided in part (schema 12): the database links to freely licensed pictures where they live, on Wikimedia Commons (posters, logos, people's photos that Wikidata names), with each file's license and author, and the plugin fetches them from Commons; nothing is copied into git or the releases. Commons has few posters of recent titles (most are fair use, which Commons doesn't take), so contributors' own artwork remains open: images are too big for git and GitHub Releases, and uploads would need their own license terms.
2. **Copied text from Nitrate:** Jellyfin's existing metadata mostly came from TheTVDB and TMDB, so Nitrate must send only what the contributor wrote or checked themselves, never fields filled in by those providers.
3. **Review:** collaborators on a personal account's repo can all push to `main`. Decided: no branch protection (the owner can't approve in time, and it's settings to maintain outside the repo). The Merge workflow merges clean pull requests from collaborators, holds everyone else's for a person (the repo is public, so anyone can open one), and the Audit workflow puts back blocked pushes; write access goes only to people trusted with the workflows themselves.

## Decided: fields added in schemas 6 and 7 (2026-12)

From Wikidata, which every import already fetches: series type (scripted, miniseries, reality, documentary, talk show, news, game show, from its classes and genres), official websites, production companies of series, trailers (only YouTube videos Wikidata marks as trailers, stored as video ids, never links), movies' film series (with the TMDB collection id Wikidata gives, for Jellyfin's box sets; records of their own since schema 13, below), people's other names and gender. Episode types (premieres, mid-season and season finales, series finales) aren't in Wikipedia's episode lists as labels, so the build works them out from where each episode falls in the aired order and from its air date. A spoken-languages field was considered and dropped: Nitrate's subtitle scanning tells what each file's tracks hold more reliably than any field could.

## Decided: collections are records (schema 13, 2026-12)

A film's `collection` field could name only one film series, couldn't hold a television series, and repeated the name in every film. A collection is now a record that names its titles: films and series mix, a title can be in several, a series sits inside its franchise so its films are named once, and titles the database doesn't have can be named so apps can show what's missing. Titles don't list their collections; the built database answers that by a lookup. What a person takes out is remembered (`excluded`), since otherwise every import would put it back. Lists (a studio's films, a critics' poll) are kept but marked, so media servers don't file films under them.

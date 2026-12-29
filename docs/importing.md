# Importing from Wikidata and Wikipedia

`rmdb import` fills the database from two openly licensed sources:

| Source | License | What it gives |
| --- | --- | --- |
| [Wikidata](https://www.wikidata.org) | CC0 | Titles in many languages, original language, dates, countries, networks and production companies, genres, runtimes, official websites, trailers (YouTube videos marked as trailers), posters, logos and people's photos on Wikimedia Commons (the file names; see below), content ratings in 16 countries (`Ratings.kt`: the US, Britain, Germany, France, Spain, the Netherlands, Japan, Brazil, South Korea, Mexico, Denmark, India, New Zealand, Ireland, Hungary and Romania, as Jellyfin's words for them), film series, ids in other databases, cast and crew (with their other names and gender), episode lists with seasons |
| [Wikipedia](https://www.wikipedia.org) | CC BY-SA 4.0 | Summaries: the first paragraph of each article, as overviews (and English biographies for people). Premises: the premise section of series and film articles (Premise or Synopsis in English, the same headings in Spanish, French, Portuguese, Italian, German and Dutch), or for an English series without one, the first paragraph of its Overview or Plot section; never a film's Plot, which retells the whole story. English episode lists ("List of … episodes", or for series without one, the article of each season Wikidata lists, as for The Amazing Race): episode summaries, titles and air dates, and the numbering of seasons Wikidata has incomplete |
| [TVmaze](https://www.tvmaze.com) | CC BY-SA 4.0 | Episodes (seasons, titles, air dates, runtimes, summaries) for series neither Wikipedia nor Wikidata gives any, the seasons and episodes their lists lack, and summaries for episodes Wikipedia has none for. Matched by the TVmaze id Wikidata gives, never by searching; never its ids for other databases or its pictures |

```bash
./gradlew :tools:run --args="import series Q29647346"          # one or more Wikidata items
./gradlew :tools:run --args="import movie Q61448040 Q155653"
./gradlew :tools:run --args="import list imports/starter.txt"  # lines like "series Q1079"
./gradlew :tools:run --args="import list imports/starter.txt --wikipedia=en,es,fr"
```

`--wikipedia=` takes summaries from only the editions named (default: 27 major ones). Wikimedia slows down each edition separately, so fewer editions make a large import much faster. Summaries already imported from other editions are kept; import again with them later to update or add them.

It writes the entries and everyone they credit into `data/`, lists notes for a person to look at, and validates the result. Open a pull request with the changes as usual.

## What it promises

- **Every value says where it came from** (`provenance`), and every entry lists its records in the sources (`sources`), so the credit is always right. See [Sources and provenance](data-format.md#sources-and-provenance).
- **People's work is never overwritten.** Importing again updates only values that came from the same source. A value a contributor added or corrected (one without provenance) stays, and the import notes where the source now differs.
- **A source can be taken out again**: `./gradlew :tools:run --args="remove-source wikipedia"` (or `wikipedia:en`, or `wikidata`) removes every value from it and keeps what contributors added.
- **Nothing is guessed.**
  - Dates are used only when Wikidata knows the day (people's dates may be a month or a year).
  - A season is numbered only when every episode in it has a number, 1, 2, 3… with no gaps or repeats. A season with gaps is left out rather than numbered wrong.
  - Where Wikidata groups episodes more than one way (Money Heist has both "parts" and "seasons"), each grouping is checked on its own, and only complete ones are used.
  - English Wikipedia's episode list is read too (from its templates, through Wikipedia's API) and held to the same rule. Where both have a season, Wikidata's numbering is kept, and they must agree on how many episodes it has and when they aired; any difference is noted for a person to check. Where only Wikipedia has a complete season, its numbering is used and credited to Wikipedia, matched to Wikidata's episodes by air date and title where it can be.
  - A guessed list ("List of X episodes" for a series whose article is "X (1996 TV series)") that starts well before the series did, or after it ended, is another series' of the same name and isn't used.
  - The list's episode summaries become English overviews, preferred to the lead of an episode's own article. Titles and air dates fill in only where Wikidata has none.
  - Specials become season 0 of the aired ordering. They are the tables under a "Specials", "Webisodes", "Minisodes", "Shorts" or "Television films" heading; small tables under a heading naming no season in a list that has seasons (a pilot miniseries, a film: "Razor (2007)"); and unnumbered rows inside a season's table. A film in two parts is one special. Each special gets a `kind` from its heading or title (webisode, film, recap, behind the scenes, deleted scenes, extended), and `film` when Wikidata calls it a television film; Wikidata's television films and specials that name the series are matched in too. When a special links to its own article listing installments (a webisode series such as *The Resistance*), each installment becomes a special of its own, placed by its date, and the special itself becomes a combined one whose `parts` name them, coming right after the last; installments called only "Webisode 1" are titled "The Resistance: Webisode 1". An extended special gets `cut_of` when its title without the words saying so ("(Extended Version)", "Uncut", "Director's Cut") is exactly one episode's title. They are numbered in the order they aired, and each is placed among the regular episodes by its air date: before the first episode that aired after it (`airs_before_season`, `airs_before_episode`), or after a season when it came between that season's finale and the next premiere, or after the last season (`airs_after_season`). They are matched to Wikidata's episodes where the date and title agree, and keep their ids on later imports (by Wikidata item, title, then place). A special Wikipedia no longer lists is removed on the next import, unless a contributor added to it. Bonus material that Wikipedia doesn't list as episodes (disc featurettes, recaps, extended cuts, mentioned only in prose) is for contributors to add to season 0 by hand, with its `kind`. A whole season under a heading without a number ("The Accountants (2006)", ten numbered webisodes) is still left out, with a note.
  - Placeholder titles ("Episode 3", "1. epizód") are dropped, as are labels that only repeat the original title in another language.
  - Genres are matched to `data/genres.json` by name; ones with no match are noted. "Film noir" and "silent film" become style tags (`film_noir`, `silent_film`) credited to Wikidata.
- Credits are capped at 20 cast members and 10 people per crew role on a series or movie, and 10 guest stars per episode.
- **A revival with an entry of its own**: Wikidata and Wikipedia count Doctor Who from 1963 to today as one series, where everyone else has three. `imports/numbering/ends.txt` gives the day such a series ends here; what aired later is left out of it. Add a line only when the later series has its own Wikidata item, and import that one after it.
- **A series Wikidata says too little about** (no original language, no TVmaze id) can be linked to its TVmaze show by hand in `imports/numbering/tvmaze-ids.txt`; its language, first air date and episodes then come from TVmaze, credited to it.
- **Only the aired order is imported** (and, for series numbered by TVmaze, Wikipedia's count beside it; see below). Other cuts (DVD, streaming versions, fan cuts) are added by people.

## Notes to look at

The import prints notes such as:

- a season left out because it's incomplete on Wikidata, or has no season number;
- an outside id (TheTVDB, TMDB, IMDb…) left out because another series or movie here already has it: Wikidata often has a franchise's sequels or seasons as items of their own carrying the franchise's ids, which TheTVDB, TMDB and IMDb count as one series. The entry that had the id first keeps it, so Jellyfin matches a library's single series to it;
- a season numbered from Wikipedia's episode list, or where Wikidata and Wikipedia disagree on episode counts or air dates;
- episodes that couldn't be numbered;
- a genre with no match;
- a value kept because a contributor changed it.

These are the places a person should check, add or correct.

## Collections

Every import also makes or updates the collections the imported titles are in (`Collections.kt`), and `--args="import collections --all"` does it for everything here (or name the Wikidata items: `import collections Q462`).

- They come from Wikidata's "part of the series" and "media franchise". A media franchise becomes a `franchise`, a film series or trilogy a `series`, and an item that is a list article a `list`. A series its own films name as their franchise (The X-Files) becomes a franchise holding it and them. Anything else, such as a television time slot, is left out with a note.
- Wikidata is asked for everything in each collection that has a TMDB id, so it also names released titles the database doesn't have, if at least 2 Wikipedias do.
- A series inside a franchise is put inside it: because Wikidata says so, or because all of its titles are in the franchise. A trilogy whose films are all in a longer series goes inside that series the same way. Each title is then named once, in the innermost collection. Lists hold titles directly and are never inside anything.
- A collection needs two titles; one that drops below that is deleted, unless a contributor put something in it.
- What contributors added stays, what they excluded isn't put back, a `kind` or name they corrected is kept, and a title named in an order stays even if Wikidata drops it.

## Choosing what to import

```bash
./gradlew :tools:run --args="suggest-series --limit=1000"
```

ranks the best-known TV series that aren't imported yet (by how many Wikipedia editions have an article on them, from Wikidata) and sorts them by their Wikidata genres into lists in `imports/`:

| List | What's in it |
| --- | --- |
| `scripted-focus.txt` | Scripted drama, science fiction, action and adventure, with crime, thriller, fantasy, mystery, horror, war and western |
| `scripted-other.txt` | Other scripted series: comedy, animation, children's, soaps |
| `reality-major.txt` | Reality and competition series |
| `unscripted-other.txt` | Game, talk, news, documentary, variety and sports shows |
| `unclassified.txt` | Series with no genre on Wikidata |

Each line says why it's there (its name, how many Wikipedias cover it, its genres). Delete lines you don't want before importing.

## Importing on GitHub

Two workflows do the work on GitHub's machines, so nothing has to run on yours:

- **Import** (`.github/workflows/import.yml`, `.github/scripts/import.sh`) imports in batches of 10, validates each batch and commits it to `main`, then the Release workflow publishes the new database. A batch that fails validation is tried again an entry at a time, so an entry that can't be imported leaves out only itself (reported in the run's warnings); each run's summary lists the import notes to look at and what's still queued. **The queue runs itself:** `imports/queue.txt` lists what to import, one line each (`<list> <how many> [update]`: how many is `0` for all, `100` for the first 100, or a range of lines, `301-608`; `update` imports entries already here again to pick up what the sources added since, else they're skipped). Changing the queue on `main` starts a run, which works down it. After every batch the run moves its line on past what was done (`301-608` becomes `311-608`) in the same commit, and removes a line when it's finished, so the queue always says what's left and nothing is lost if a run stops. A run is limited to about 6 hours: near the limit it starts the next run itself, and a daily run picks the queue up if anything ever stopped it. Editing the queue while a run works is fine: if the run's batch clashes with the edit, the edit wins and the next run follows it. Run workflow in the Actions tab with a list imports that list once and leaves the queue alone. Contributors' values and locked entries are left alone as always.
- **Queue** (`.github/workflows/queue.yml`, `rmdb queue`) fills the queue without listing shows by hand. From the Actions tab (Run workflow), choose series or movies and give either **titles**, separated by semicolons (`The Shannara Chronicles; Motherland: Fort Salem`, or Wikidata items like `Q85800564`), each found on Wikidata as the best-known series or film of that name; or a **genre** (`fantasy`, `science fiction`), giving that genre's best-known series or films on Wikidata, ranked by how many Wikipedias have an article on them, up to a limit and above a minimum number of Wikipedias; or a **country** as a Wikidata item (`Q30` is the United States), giving its best-known series or films in the same way. The country is for shows that are well known at home but on too few Wikipedias for Discover's bar of 15, such as American cable series. **Nothing is queued twice:** anything already in the database or already on an import list is left out, and the run's summary says which and why. Titles go on `imports/requested.txt`, genres on `imports/<genre>-series.txt` or `-movie.txt`, countries on `imports/country-<item>-series.txt` or `-movie.txt`; the new entries get an open-ended line in the queue from their first line, ahead of any `update` lines so new shows come before re-imports (`imports/requested.txt 4-`, to the end, so entries added later are taken too), and the Import workflow is started. A line without `update` also skips anything imported meanwhile, so entries are only imported again when a line says `update` (after the importer has improved). Or give **franchises** (`Star Trek; Harry Potter`, or their Wikidata items): every released film and series of each that isn't here yet, both kinds together, however few Wikipedias they're on (`queue franchise --titles="…"`, `imports/franchises.txt`). What a collection excludes is left out. Episodes and seasons, which TMDB sometimes lists as films, are never queued or named as missing (`PART_OF_SERIES_CLASSES`).
- **Discover** (`.github/workflows/discover.yml`, `rmdb discover`) fills the queue every day by itself, so the database keeps growing with nobody asking. For series and for films it takes, in this order: **new** titles, those that started (series: start time or publication date) or were released (films: publication date) in the last 60 days, on at least 2 Wikipedias with English among them, up to 200 of each; then **backfill**, the best-known titles of any year not here yet (100 series and 500 films a day, so the import keeps up with them and the daily refresh), best known first, lowering how well known a title must be (on 60 Wikipedias, then 40, 25, 15, 10, 6, 4, 3) only once everything above is here, so the older catalogue arrives steadily until every title with an English article is in. Series are Wikidata's television series, miniseries, animated, anime and web series, and its television programmes (the talk, variety and reality shows it doesn't call series) that have a number of seasons or episodes and aren't events (award ceremonies, song contests, festivals); films are its films, animated and anime films, and television films, except a television film that is part of a series, which comes with that series as a special (`Queue.kt`, `accepts`). Both go on `imports/discovered-series.txt` and `imports/discovered-movie.txt` with an open-ended queue line. Every Monday it also writes the series here that are still running (continuing, upcoming or with no status, or ended in the last 60 days) to `imports/airing.txt` and queues it with `update` after everything new, so new episodes and seasons arrive; while the last refresh is still queued it's left alone. Every day it also queues a slice of 100 series and 200 films (in id order, rotating by date, so the whole database goes round without any state kept; running series are left to the Monday refresh and locked entries out) on `imports/refresh.txt` with `update`, so every entry catches up with Wikidata, Wikipedia, TVmaze and improvements to the importer in turn; while the last slice is still queued it's left alone. An entry's `retrieved` date can't drive this: it moves only when a value changed. As with Queue, anything already here or on a list is left out, and the Import workflow is started. Run workflow in the Actions tab to do it now with other numbers, or with the airing refresh on another day. It also takes, each day, 50 titles **missing from collections** (`discover franchises`, `imports/discovered-franchises.txt`): those the collections here name but the database doesn't have, best known first. They're core's even below its bar of 15 Wikipedias, down to 5, since a franchise with gaps is worth filling; the rest stay listed as missing.
- **Core and full** (`database.md`, "Core and full"): everything above goes to core (`data/`), and backfill stops at 15 Wikipedias (`CORE_MIN_WIKIPEDIAS`). Run Discover with **Also queue titles for full** to go on below that bar: up to that many older titles of each kind on `imports/full/discovered-series.txt` and `imports/full/discovered-movie.txt`, queued like any list. A queued list under `imports/full/` imports with `--full` (`rmdb import list <file> --full`), so its new titles go to `full/`; entries already here stay where they are, and the people a core entry credits always go to `data/`. The daily run never queues for full. `rmdb move core|full <id>...` moves entries between the two by hand, with their people.
- **Wikipedia download** (`.github/workflows/wikipedia-download.yml`) makes the pass over Wikipedia's download described below on the 5th and 24th of each month, after Wikimedia publishes a new one, and keeps the result on the `wikipedia-cache` release, which Import runs fetch. That release is a pre-release and never "latest", so the Jellyfin plugin never takes it for the database.

Both read `RMDB_USER_AGENT` (or, set before the command's new name, `NMDB_USER_AGENT`) from the repository's Actions variables (or secrets), set under Settings > Secrets and variables > Actions; see [Being polite to Wikimedia](#being-polite-to-wikimedia).

Run one Import at a time (the workflow waits for a running one to finish), so two runs don't each add the same person.

## Wikipedia's download, for big imports

Wikimedia publishes all of English Wikipedia twice a month as one large file (27 GB), made of small compressed blocks with an index of where each starts. One command makes a single pass over it:

```bash
./gradlew :tools:run --args="wikipedia-download"
```

It fetches the file a piece at a time (about 16 MB), keeps only the articles with episode tables and the redirects to them, and throws the rest away, so it needs almost no disk: the result is a small store in `.cache/` (not committed). It takes about an hour and a half, depending on the connection; if it stops, run it again and it carries on where it left off. Once a dump has been read, running it again does nothing until Wikimedia publishes the next one.

While that store is there, imports read English episode lists from it instead of asking Wikipedia's API, so a large import makes far fewer requests. The download can be up to a few weeks old, so an episode list written since then is missed until the next pass. Summaries still come from the API, which gives them as clean text.

The download isn't used for Wikidata: its entries are spread across a far larger file (184 GB), so fetching them one by one from the download is slower than Wikidata's API, which returns 50 at a time.

## Pictures from Wikimedia Commons

Imports take the poster (P3383) and logo (P154) Wikidata names for a series or movie, and the image (P18) it names for a person, and ask [Wikimedia Commons](https://commons.wikimedia.org) for each file's license and author (50 files a request). Only files under CC0, public domain, CC BY or CC BY-SA are kept, with whom to credit; others are left out. The pictures stay on Commons: the database holds their names, and the plugin fetches them from there.

```bash
./gradlew :tools:run --args="fill-images"
```

adds pictures to entries already in `data/` that have none, without importing them again (locked entries are left alone), then validates.

## Episodes from TVmaze

TVmaze's [public API](https://www.tvmaze.com/api) is licensed CC BY-SA 4.0, with a link back to TVmaze as credit (each entry records its TVmaze show and episodes as sources, which the release credits), at up to 20 requests every 10 seconds; the importer makes two a second. Every series import asks TVmaze, by the TVmaze id Wikidata gives (P8600), for:

- the episodes of a series that has none from Wikipedia or an earlier import: its regular episodes in their seasons as the aired order, and the specials TVmaze counts as significant in season 0 (minor ones, such as featurettes, are left out). Names are kept only for English-language series (TVmaze's names for others mix languages) and never placeholders such as "Episode 12";
- the seasons and episodes an incomplete list lacks (`TvMazeSeasons.kt`). A season that's short is completed only when every episode it has is found in TVmaze's season, in the same order, by title or air date. A season that's missing is added only when its dates fall between its neighbours' and the two lists number some other season alike. Where the lists split the seasons differently nothing is added, and the import notes it. Episodes keep their ids, and an order a contributor edited is left alone;
- the order of a season Wikidata or Wikipedia numbers as it was planned or made rather than as it aired: put in air-date order when TVmaze has the same episodes in that order and agrees on the dates that move. Otherwise it stays as it is, with a note, since most dates out of order are mistakes;
- the aired order itself, for the few series in `imports/numbering/tvmaze.txt`: those whose Wikipedia list gives whole stories where each part was released as an episode of its own, or groups seasons by how they were made rather than when they aired. A two-part episode is two episodes, also when both parts aired together as one long broadcast, so a series doesn't belong here just because TVmaze counts such a pair as one. Wikipedia's count stays as the ordering `as-listed` (type `alternate`). Add a series by its Wikidata item; add one only after checking both lists, since anyone whose files follow the old numbers sees them shift;
- the specials of the few series in `imports/numbering/tvmaze-specials.txt`, which no Wikipedia list gives: those TVmaze counts as significant become season 0, in the order they aired; one under 15 minutes is a `webisode`;
- summaries for episodes that have none, matched by season and number in the aired order and only when the air date (within two days) or the title agrees too.

```bash
./gradlew :tools:run --args="fill-tvmaze"
```

does all of this for series already in `data/`, without importing them again (locked series are left alone), then validates; `--only=tv-…,tv-…` does just those series. TVmaze's site asks AI-training and dataset crawlers to keep away from its pages (robots.txt); the importer uses only the public API, which TVmaze offers for any use under CC BY-SA.

## Content ratings

```bash
./gradlew :tools:run --args="fill-ratings"
```

adds the ratings Wikidata records to series and movies already in `data/` that have none, without importing them again (locked entries are left alone), then validates. Wikidata records a rating board's decision as an item (MPA's "PG-13"); `Ratings.kt` maps each one to the word Jellyfin's rating table for that country uses. Ratings with no current equivalent (the US "GP", Britain's "A" and "AA", France's "warning") are left out. Wikidata has far more ratings for films than for series.

## Anime

```bash
./gradlew :tools:run --args="queue series --anime"        # imports/anime-series.txt
./gradlew :tools:run --args="queue movie --anime"         # imports/anime-movie.txt
```

lists anime series (Wikidata class Q63952888) and anime films (Q20650540) with an English Wikipedia article that aren't imported yet, best known first (`--limit=2000`, `--min-wikipedias=1`). Anime films are films for every queue, so they are found by the ordinary movie queues too.

## Being polite to Wikimedia

The importer makes one request at a time, pauses between them, and waits as long as Wikimedia asks when it is told to slow down. Wikimedia limits clients that don't identify themselves more strictly, so a large import can take a while. Their [User-Agent policy](https://meta.wikimedia.org/wiki/User-Agent_policy) asks for a way to contact whoever runs it: set `RMDB_USER_AGENT`, for example `RMDB_USER_AGENT="rmdb-import/0.1 (you@example.org)"`.

## Not imported (yet)

- Episode lists in other Wikipedia editions.
- Wikidata from its download (see above).
- Artwork other than Commons' (see above), ratings in countries Wikidata has no property for (Australia, Canada), and tags other than the two styles above.
- The Japan Media Arts Database (free reuse): Japanese episode titles, air dates and staff for anime, matched by Wikidata's Media Arts Database ids (P7886). Planned; see `docs/backlog.md`.

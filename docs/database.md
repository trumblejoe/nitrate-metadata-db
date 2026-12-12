# The SQLite database

`./gradlew :tools:run --args="build"` turns `data/` into `build/release/`:

| File | What |
| --- | --- |
| `nitrate-metadata.sqlite` | The database. |
| `nitrate-metadata.sqlite.gz` | The same, compressed: this is what releases publish. |
| `nitrate-metadata.patch.json.gz` | The update file: what changed since the release before (see [Update files](#update-files)). Not in the first release, nor when the schema changed or the change is large. |
| `nitrate-metadata.json` | The manifest: schema version, sizes and SHA-256 of both files, the contents hash (`content_sha256`), the update file (`patch`: its file, size, SHA-256 and the contents hash it updates `from`), counts, the commit it was built from, license, credit, the text and data mining reservation, and the sources the data includes, each with its license and the credit it needs. |

The build is **deterministic**: the same data and tools give byte-identical files. The release workflow (`.github/workflows/release.yml`) relies on that: on each push to `main` it builds, compares the database hash with the latest release's manifest, and publishes a new release only when the data changed. Releases are tagged `data-YYYY.MM.DD-<commit>`. Data releases older than 30 days are removed with their tags, always keeping the latest 50, so a server that has fallen a few dozen releases behind can still follow the update files; one further behind downloads the whole database.

## How the plugin gets updates

1. Fetch `https://github.com/trumblejoe/nitrate-metadata-db/releases/latest/download/nitrate-metadata.json`.
2. If the plugin doesn't support the new `schema_version`, keep the database it has and tell the admin to update the plugin.
3. If the local copy's contents hash equals `content_sha256`, it's up to date.
4. Otherwise follow the update files back: this release's `patch.from`, then the release before's (whose `content_sha256` must equal it), and so on until one starts from the local copy's contents (at most 40, and together at most half the size of the whole database). Download them, check each one's size and SHA-256, apply them oldest first to a copy, and swap the copy in only if its contents hash is `content_sha256`.
5. If that isn't possible or fails, download `file`, check its `sha256`, unpack it, check `database_sha256`, and swap it in.

## Update files

The database changes a little with nearly every release, several times a day, so servers download what changed rather than the whole database (`tools/.../Patch.kt` writes them, the plugin's `Database/DatabasePatch.cs` applies them).

**Contents hash.** A patched copy holds the same rows as a fresh build but not the same bytes, so the two are compared by `content_sha256`: SHA-256 over every table (ordinary and virtual, without a virtual table's own storage tables such as `search_data`), by table name, each table's rows ordered by all their columns, each value written as `N` (null), `I<number>;` (a whole number) or `S<byte length>:<UTF-8 bytes>` (text), with `T<table name>\n` before a table and `\n` after each row. Only whole numbers, text and nulls are stored.

**The file** is gzipped JSON, data rather than SQL: the plugin checks every table and column name against the database's own schema and binds every value.

```json
{
  "schema_version": 12, "from": "<contents hash before>", "to": "<contents hash after>",
  "tables": [
    { "name": "texts", "columns": ["entity_id", "field", "lang", "value"], "key": ["entity_id", "field", "lang"],
      "delete": [["tv-…", "overview", "en"]], "insert": [["tv-…", "overview", "en", "…"]] },
    { "name": "search", "columns": ["entity_id", "lang", "text"], "replace_by": "entity_id",
      "replace": ["tv-…"], "insert": [["tv-…", "en", "…"]] }
  ]
}
```

Only tables with changes are listed. An ordinary table's rows are deleted by primary key (a changed row is deleted and inserted again); the title search has no key, so every row of each changed entry is replaced. Deletes and replacements come before inserts, and each file is applied in one transaction. An update file is made only when the schema is unchanged, and published only while it's at most half the size of the whole download.

Release downloads need the repository to be public.

## Schema (version 12)

Bump `SCHEMA_VERSION` in `Build.kt` for any change a plugin has to know about. Ids are the ones from the data files; an id's prefix (`tv-`, `ep-`, `mv-`, `pp-`) says what it names. Dates are ISO text (`2019-03-08`; people's dates can be `1956` or `1956-03`).

| Table | Rows |
| --- | --- |
| `meta` | `schema_version`, `license`, `credit`, `tdm_reservation` |
| `genres` | Genre ids; their names are in `texts` (field `name`). |
| `tags` | `id`, `category` (`theme`, `mood`, `setting`, `time_period`, `style`, `content_note`) |
| `tag_texts` | `tag`, `field` (`name`, `description`), `lang`, `value` |
| `series` | `id`, `original_language`, `type` (`scripted`, `miniseries`, `reality`, `documentary`, `talk_show`, `news`, `game_show`), `status`, `first_aired`, `last_aired`, `year`, `runtime_minutes`, `homepage` |
| `movies` | `id`, `original_language`, `year` (earliest release), `runtime_minutes`, `homepage`, `collection` (the film series' Wikidata item, in `collections`) |
| `collections` | Film series: `id` (Wikidata item), `tmdb` (TMDB collection id, for Jellyfin's box sets); names in `texts` (field `name`) |
| `people` | `id`, `birth_date`, `death_date`, `birth_place`, `gender` (`female`, `male`, `non_binary`) |
| `trailers` | `entity_id` (series or movie), `position`, `site` (`youtube`), `key` (the site's video id) |
| `images` | Pictures on Wikimedia Commons, linked and never copied: `entity_id` (series, movie or person), `position` (best first), `kind` (`poster`, `logo`, `photo`), `file` (the Commons file name without `File:`), `license` (`CC0`, `Public domain`, `CC BY 4.0`, `CC BY-SA 3.0`…), `author` (whom to credit; null for some CC0 and public-domain files), `width`, `height`. The plugin fetches them from `https://commons.wikimedia.org/wiki/Special:FilePath/<file>`. |
| `episodes` | `id`, `series_id`, `aired`, `runtime_minutes`, `kind` (specials only, null when not said: `special`, `film`, `webisode`, `extended`; bonus material: `recap`, `behind_the_scenes`, `deleted_scenes`), `cut_of` (specials only: the episode this is an extended or other cut of; indexed) |
| `episode_parts` | A special that joins others into one viewing (a webisode series): `episode_id`, `position`, `part_id` (an installment, itself a special) |
| `texts` | Localized text of any entry: `entity_id`, `field` (`title`, `overview`, `premise`, `tagline`, `name`, `biography`), `lang`, `value` |
| `aliases` | Other titles of series and movies, and other names of people: `entity_id`, `position`, `lang`, `title` |
| `entity_values` | Ordered lists: `entity_id`, `kind` (`country`, `genre`, `network`, `studio` for production companies of series and movies), `position`, `value` |
| `entity_tags` | `entity_id` (series, episode or movie), `position`, `tag`, `source` (null: added by a contributor), `ai_generated` (1 or 0); indexed by `tag` |
| `sources` | The sources data may come from: `id`, `name`, `license`, `url`, `attribution` |
| `entity_sources` | Each entry's records in sources: `entity_id`, `source` (`wikidata`, `wikipedia:en`), `source_id` (item or article title), `retrieved` |
| `provenance` | Where each value came from: `entity_id`, `field` (`first_aired`, `overview.en`), `source`, `ai_generated`. Values without a row were added by contributors. |
| `locks` | `entity_id`, `locked` (date), `reason`: series and movies marked complete and accurate (`governance/locks.json`); only the owner and trusted people change them |
| `content_ratings` | `entity_id`, `country`, `rating` |
| `external_ids` | `entity_id`, `source`, `value` (indexed by `source, value`) |
| `credits` | `entity_id` (series, episode or movie), `position` (billing order), `person_id`, `role`, `character` |
| `release_dates` | `movie_id`, `position`, `country`, `date`, `type` |
| `orderings` | `series_id`, `ordering` (its key), `type`, `is_default` (the one Jellyfin's episode order of that type uses; never a fan cut), `version`, `replaces`, `released` |
| `ordering_makers` | `series_id`, `ordering`, `position`, `name` or `person_id` |
| `ordering_texts` | `series_id`, `ordering`, `field` (`name`, `description`), `lang`, `value` |
| `seasons` | `series_id`, `ordering`, `number` |
| `season_texts` | `series_id`, `ordering`, `number`, `field` (`name`, `overview`), `lang`, `value` |
| `episode_numbers` | `series_id`, `ordering`, `season`, `number`, `episode_id`, `type` (aired ordering only: `series_premiere`, `season_premiere`, `mid_season_finale`, `season_finale`, `series_finale`; worked out from where the episode falls and its air date, `EpisodeTypes.kt`. A running series' latest season has no finale until the series ends.) |
| `special_placements` | `series_id`, `ordering`, `episode_id`, `airs_before_season`, `airs_before_episode`, `airs_after_season` |
| `editions` | Home-video releases of series and movies: `entity_id`, `edition` (its key), `format`, `country`, `regions` (comma-separated: `A,B`, `2`, `free`), `released`, `resolution`, `hdr` (comma-separated, best first: `dolby_vision,hdr10`), `audio_format`, `audio_channels`, `discs`, `runtime_minutes` (the running time on these discs), `ordering` (series only), `rank` (the entry's editions best first, 1 being the best there is: by resolution, then the best HDR format, then audio, then format; ties by key) |
| `edition_texts` | `entity_id`, `edition`, `field` (`cut_name`, `cut_description`), `lang`, `value` |
| `search` | FTS5 over titles, aliases and people's names in every language: `entity_id`, `lang`, `text`. Accents are ignored. |

## Lookups the plugin needs

```sql
-- Match by an id the library already has (NFO, folder name like [tvdbid-81189]):
SELECT entity_id FROM external_ids WHERE source = 'tvdb' AND value = '81189' AND entity_id LIKE 'tv-%';

-- Search by title, then rank by year:
SELECT DISTINCT s.entity_id, coalesce(se.year, m.year) AS year
FROM search s LEFT JOIN series se ON se.id = s.entity_id LEFT JOIN movies m ON m.id = s.entity_id
WHERE search MATCH 'lighthouse keepers' AND s.entity_id LIKE 'tv-%';

-- The ordering to use: the series' chosen key (its NitrateDbOrder), else the default of the
-- type Jellyfin's episode order asks for, else aired:
SELECT ordering FROM orderings WHERE series_id = ? AND type = 'digital' AND is_default = 1;

-- Episode by number in that ordering:
SELECT episode_id FROM episode_numbers
WHERE series_id = ? AND ordering = 'aired' AND season = 2 AND number = 1;

-- Episode by air date (daily shows):
SELECT id FROM episodes WHERE series_id = ? AND aired = '2019-03-08';

-- Text in the preferred language, falling back to the original language:
SELECT value FROM texts WHERE entity_id = ? AND field = 'overview' AND lang IN (?, ?)
ORDER BY lang = ? DESC LIMIT 1;
```

# The SQLite database

`./gradlew :tools:run --args="build"` turns `data/` into `build/release/`:

| File | What |
| --- | --- |
| `nitrate-metadata.sqlite` | The database. |
| `nitrate-metadata.sqlite.gz` | The same, compressed: this is what releases publish. |
| `nitrate-metadata.json` | The manifest: schema version, sizes and SHA-256 of both files, counts, the commit it was built from, license, credit, the text and data mining reservation, and the sources the data includes, each with its license and the credit it needs. |

The build is **deterministic**: the same data and tools give byte-identical files. The release workflow (`.github/workflows/release.yml`) relies on that: on each push to `main` it builds, compares the database hash with the latest release's manifest, and publishes a new release only when the data changed. Releases are tagged `data-YYYY.MM.DD-<commit>`.

## How the plugin gets updates

1. Fetch `https://github.com/trumblejoe/nitrate-metadata-db/releases/latest/download/nitrate-metadata.json`.
2. If `database_sha256` differs from the local copy's and the plugin supports `schema_version`, download `file` from the same release, check its `sha256`, unpack it, check `database_sha256`, and swap it in.
3. If the plugin doesn't support the new `schema_version`, keep the database it has and tell the admin to update the plugin.

Release downloads need the repository to be public.

## Schema (version 11)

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

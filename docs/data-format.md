# Data format

The data is plain JSON files under `data/`, one per series, movie and person. The Kotlin models in `tools/src/main/kotlin/dev/nitrate/metadata/Model.kt` define them, and `validate` enforces every rule below.

## Layout and ids

```
data/
  genres.json
  series/3k/tv-3k9x2m7q.json
  movies/8f/mv-8f2h4j6k.json
  people/a1/pp-a1b2c3d4.json
```

- Ids are a prefix and 8 random characters (lower-case Crockford base32: digits and letters without i, l, o, u): `tv-` series, `mv-` movies, `pp-` people, `ep-` episodes. They never change once merged; the Jellyfin plugin stores them as the item's `NitrateDb` id.
- Ids are random so that two pull requests never take the same one. Get one with `./gradlew :tools:run --args="new-id tv"`.
- A file lives at `<folder>/<characters 1–2 of the id>/<id>.json`, so no folder grows too large.
- Episodes live inside their series' file, but their ids are unique across the whole database.

## Canonical form

Every file has exactly one accepted form: two-space indent, fields in the documented order, map keys sorted, empty and default fields left out, and a final newline. That keeps diffs small and reviews easy. `./gradlew :tools:run --args="format"` rewrites files into it, and `validate` fails on any file that isn't.

Unknown fields are errors, so a typo never silently loses data.

## Common values

| Value | Form |
| --- | --- |
| Localized text (`title`, `overview`, `name`, …) | An object from language tag to text: `{"en": "Fog", "fr": "Brouillard"}`. Tags look like `en`, `pt-BR`, `zh-Hant`. No leading or trailing spaces. |
| Date | `2019-03-08`. People's `birth_date` and `death_date` may also be `1956-03` or `1956`. |
| Country | ISO 3166-1 alpha-2, upper case: `US`, `GB`. |
| Genre | An id from `data/genres.json`. Add a genre there (with an English name) before using it. |
| `content_ratings` | Country to rating: `{"US": "TV-MA", "GB": "15"}`. |
| `external_ids` | Ids in other databases, used **only for matching** (see below). |

### External ids

| Entry | Allowed sources |
| --- | --- |
| Series | `tvdb`, `tmdb`, `imdb` (`tt…`), `wikidata` (`Q…`), `anidb`, `tvmaze` |
| Episode | `tvdb`, `tmdb`, `imdb` (`tt…`) |
| Movie | `tmdb`, `imdb` (`tt…`), `wikidata` (`Q…`), `tvdb`, `anidb` |
| Person | `tmdb`, `imdb` (`nm…`), `wikidata` (`Q…`), `tvdb` |

Each external id can belong to only one entry of a kind, which catches duplicate entries.

### Credits

```json
{ "person": "pp-a1b2c3d4", "role": "actor", "character": "Maud" }
```

Roles are Jellyfin's: `actor`, `guest_star`, `director`, `writer`, `producer`, `creator`, `composer`, `editor`. Cast are listed in billing order. Only actors and guest stars have a `character`, and guest stars are credited on episodes, not on the series. The person must exist in `data/people/`.

## Series

A series file holds the series, all of its episodes, and one or more **orderings** that number them.

- `episodes` describes each episode once: title, overview, `aired`, `runtime_minutes`, `external_ids`, `credits`. Episodes have no numbers of their own.
- `orderings` numbers the episodes, keyed by name: `aired`, `dvd`, `absolute`, `alternate`, `regional` (Jellyfin's episode-order names). Each ordering is a list of seasons; each season lists episode ids, and **an episode's number is its position in the list** (the first is episode 1).
- `aired`, the original broadcast order, is required and must place every episode. Specials go in season 0.
- Other orderings may leave episodes out, and may treat them differently. In the example, the DVD release counts the special as a regular episode.
- An episode appears at most once per ordering. `absolute` has a single season, 1.
- `specials` places season 0 episodes among the regular ones, as Jellyfin's fields do: `airs_before_season` (with an optional `airs_before_episode`) or `airs_after_season`. The seasons and episodes it names must exist in that ordering.

Series fields, in order: `id`, `title` (must include the `original_language`), `original_language`, `aliases` (`[{"lang": "en", "title": "…"}]`), `overview`, `status` (`continuing`, `ended`, `upcoming`), `first_aired`, `last_aired`, `countries`, `networks`, `genres`, `runtime_minutes`, `content_ratings`, `external_ids`, `credits`, `episodes`, `orderings`.

Example (a made-up series):

```json
{
  "id": "tv-3k9x2m7q",
  "title": {
    "en": "The Lighthouse Keepers",
    "fr": "Les Gardiens du phare"
  },
  "original_language": "en",
  "overview": {
    "en": "Two keepers on a remote island."
  },
  "status": "ended",
  "first_aired": "2019-03-01",
  "last_aired": "2020-04-10",
  "countries": [
    "GB"
  ],
  "networks": [
    "Example One"
  ],
  "genres": [
    "drama",
    "mystery"
  ],
  "runtime_minutes": 45,
  "content_ratings": {
    "GB": "15"
  },
  "external_ids": {
    "imdb": "tt9990001",
    "tvdb": "999001"
  },
  "credits": [
    {
      "person": "pp-a1b2c3d4",
      "role": "actor",
      "character": "Maud"
    },
    {
      "person": "pp-e5f6g7h8",
      "role": "creator"
    }
  ],
  "episodes": [
    {
      "id": "ep-7d1q9w3e",
      "title": {
        "en": "Arrival"
      },
      "aired": "2019-03-01"
    },
    {
      "id": "ep-m4n8b2v6",
      "title": {
        "en": "Fog"
      },
      "aired": "2019-03-08",
      "credits": [
        {
          "person": "pp-e5f6g7h8",
          "role": "guest_star",
          "character": "The Pilot"
        }
      ]
    },
    {
      "id": "ep-h3k5r7t9",
      "title": {
        "en": "Return"
      },
      "aired": "2020-04-03"
    },
    {
      "id": "ep-x2c4z6p8",
      "title": {
        "en": "Winter Night"
      },
      "aired": "2019-12-24"
    }
  ],
  "orderings": {
    "aired": {
      "seasons": [
        {
          "number": 0,
          "name": {
            "en": "Specials"
          },
          "episodes": [
            "ep-x2c4z6p8"
          ]
        },
        {
          "number": 1,
          "episodes": [
            "ep-7d1q9w3e",
            "ep-m4n8b2v6"
          ]
        },
        {
          "number": 2,
          "episodes": [
            "ep-h3k5r7t9"
          ]
        }
      ],
      "specials": {
        "ep-x2c4z6p8": {
          "airs_before_season": 2,
          "airs_before_episode": 1
        }
      }
    },
    "dvd": {
      "seasons": [
        {
          "number": 1,
          "episodes": [
            "ep-7d1q9w3e",
            "ep-m4n8b2v6",
            "ep-x2c4z6p8",
            "ep-h3k5r7t9"
          ]
        }
      ]
    }
  }
}
```

## Movie

Fields, in order: `id`, `title`, `original_language`, `aliases`, `overview`, `tagline`, `release_dates`, `runtime_minutes`, `countries`, `studios`, `genres`, `content_ratings`, `external_ids`, `credits`. A release date has a `country`, a `date` and a `type`: `premiere`, `theatrical`, `digital`, `physical` or `tv`.

```json
{
  "id": "mv-8f2h4j6k",
  "title": {
    "en": "The Lighthouse Keepers: The Film"
  },
  "original_language": "en",
  "tagline": {
    "en": "One more night."
  },
  "release_dates": [
    {
      "country": "GB",
      "date": "2021-10-01",
      "type": "theatrical"
    }
  ],
  "runtime_minutes": 104,
  "genres": [
    "drama"
  ],
  "external_ids": {
    "tmdb": "999002"
  },
  "credits": [
    {
      "person": "pp-a1b2c3d4",
      "role": "actor",
      "character": "Maud"
    },
    {
      "person": "pp-e5f6g7h8",
      "role": "director"
    }
  ]
}
```

## Person

Fields, in order: `id`, `name` (as written in each language or script), `birth_date`, `death_date`, `birth_place`, `biography`, `external_ids`.

```json
{
  "id": "pp-e5f6g7h8",
  "name": {
    "en": "Bruno Sample"
  },
  "birth_date": "1971-02-11",
  "external_ids": {
    "imdb": "nm9990001"
  }
}
```

## Not yet in the format

- **Artwork**: waiting on the artwork decision (see `design.md`).
- **Collections** (film series) and **multi-part episodes** told apart from two-part stories.
- An editor-friendly JSON Schema, generated from the models.

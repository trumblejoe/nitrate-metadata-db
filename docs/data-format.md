# Data format

The data is plain JSON files under `data/`, one per series, movie, person and collection. Entries in the full database only are under `full/`, in the same format and layout (`series/`, `movies/`, `people/`; no collections, genres, tags or sources of their own), and an entry is in one of the two, never both (`database.md`, "Core and full"). The Kotlin models in `tools/src/main/kotlin/dev/nitrate/metadata/Model.kt` define them, and `validate` enforces every rule below.

## Layout and ids

```
data/
  genres.json
  tags.json
  sources.json
  series/3k/tv-3k9x2m7q.json
  movies/8f/mv-8f2h4j6k.json
  people/a1/pp-a1b2c3d4.json
  collections/2n/co-2n4p6r8t.json
```

- Ids are a prefix and 8 random characters (lower-case Crockford base32: digits and letters without i, l, o, u): `tv-` series, `mv-` movies, `pp-` people, `co-` collections, `ep-` episodes. They never change once merged; the Jellyfin plugin stores them as the item's `NitrateDb` id.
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
| Tags | A list of tags from `data/tags.json`; see [Tags](#tags). |
| `content_ratings` | Country to rating: `{"US": "TV-MA", "GB": "15"}`, written as Jellyfin's rating table for that country writes it (`Emby.Server.Implementations/Localization/Ratings/<country>.json`: `"DE": "16"`, `"RO": "AP-12"`), so parental controls can read it. The plugin hands a rating other than the US one to Jellyfin with its country (`DE-16`). |
| `external_ids` | Ids in other databases, used **only for matching** (see below). |

### External ids

| Entry | Allowed sources |
| --- | --- |
| Series | `tvdb`, `tmdb`, `imdb` (`tt…`), `wikidata` (`Q…`), `anidb`, `tvmaze` |
| Episode | `tvdb`, `tmdb`, `imdb` (`tt…`), `wikidata` (`Q…`), `tvmaze` |
| Movie | `tmdb`, `imdb` (`tt…`), `wikidata` (`Q…`), `tvdb`, `anidb` |
| Person | `tmdb`, `imdb` (`nm…`), `wikidata` (`Q…`), `tvdb` |
| Collection | `wikidata` (`Q…`), `tmdb` (the TMDB collection) |

Each external id can belong to only one entry of a kind, which catches duplicate entries.

### Credits

```json
{ "person": "pp-a1b2c3d4", "role": "actor", "character": "Maud" }
```

Roles are Jellyfin's: `actor`, `guest_star`, `director`, `writer`, `producer`, `creator`, `composer`, `editor`. Cast are listed in billing order. Only actors and guest stars have a `character`, and guest stars are credited on episodes, not on the series. The person must exist in `data/people/`.

## Series

A series file holds the series, all of its episodes, and one or more **orderings** that number them.

- `episodes` describes each episode once: title, overview, `aired`, `runtime_minutes`, `kind`, `parts`, `cut_of`, `tags`, `external_ids` (`tvdb`, `tmdb`, `imdb`, `wikidata`, `tvmaze`), `credits`, `sources`, `provenance`. Episodes have no numbers of their own.
- `orderings` numbers the episodes. Each ordering is a list of seasons; each season lists episode ids, and **an episode's number is its position in the list** (the first is episode 1). Specials go in season 0.
- Orderings are **keyed by a short name chosen for the series**: lower case words joined by hyphens, such as `aired`, `netflix`, `uk-discs` or `fan-condensed-v2`. The key is how a Jellyfin admin chooses one, so keep it stable once merged.
- Each ordering has a **`type`**:

  | Type | What it is | In Jellyfin |
  | --- | --- | --- |
  | `aired` | The order episodes were first released in. **Required; exactly one.** | *Aired*, and the fallback for everything else |
  | `dvd` | A disc release | *DVD* |
  | `absolute` | One long run, a single season 1 (anime) | *Absolute* |
  | `digital` | A streaming service's version | *Digital* |
  | `tv` | A broadcaster's version | *TV* |
  | `alternate`, `regional` | Other official orders | *Alternate*, *Regional* |
  | `fan` | A fan edit | Only when chosen for the series (below) |

- A series can have **several orderings of a type** (two streaming services' versions, US and UK discs). Then one of them must say `"default": true`: that is the one Jellyfin's episode-order setting uses. Fan cuts are never the default.
- **Every episode must be in at least one ordering**, and appears at most once per ordering. An ordering may leave episodes out and may treat them differently: in the example, the US discs count the special as a regular episode.
- **Different cuts.** When a version of the show was edited differently, so its episodes start and end in different places (a broadcast run of long episodes later re-cut into shorter ones for streaming, or a fan edit), its episodes are separate entries, and only its ordering lists them. Episodes several versions share (later seasons made once) are listed by each.
- What an ordering is, and who made it:

  | Field | |
  | --- | --- |
  | `name`, `description` | Localized: "Netflix version (re-cut)", and what differs. |
  | `made_by` | Who made it: `{"name": "Netflix"}` for a company or group, `{"person": "pp-…"}` for someone in `data/people`. |
  | `released` | When: `2017-12-20`, `2017-12` or `2017`. |
  | `version` | For a cut released more than once: `"2.0"`. |
  | `replaces` | The key of the earlier ordering this one supersedes (a fan cut's previous version), of the same type. |

- `absolute` orderings have a single season, 1.
- A special (an episode in season 0 of some ordering) may say what it is with `kind`: `special` (the default when not said), `film` (a TV film), `webisode` (a web or mini-episode), `extended` (a longer cut of an episode), or bonus material: `recap`, `behind_the_scenes`, `deleted_scenes`. Apps can show bonus material apart from the story. `kind` and `parts` are only for specials.
- `parts` lists, in order, the specials a combined special joins into one viewing: a webisode series is one special per installment, plus one combined special naming them all. Parts must be other specials of the series, at least two, without repeats, and not combined specials themselves.
- `cut_of` names the episode a special is another cut of: an extended, uncut or director's cut version, so apps can offer it from that episode. It names an episode of the same series (regular or special) that isn't a cut itself; a cut's `kind`, if given, is `extended`, and a combined special can't be a cut. Movies' cuts are editions instead (see [Editions](#editions)).
- `specials` places season 0 episodes among the regular ones, as Jellyfin's fields do: `airs_before_season` (with an optional `airs_before_episode`) or `airs_after_season`. The seasons and episodes it names must exist in that ordering.

See `data/series/kb/tv-kb1m46vc.json`, a made-up test series with a broadcast cut, two streaming versions (one a re-cut with its own episodes), and two versions of a fan cut.

### Fan cuts

Fan cuts are welcome as metadata: what the cut is, who made it, which episodes it has and in what order, so a library holding one gets the right titles and numbers. They need a `name` and a `made_by` (the editor, as a person or a name), and different editors' cuts, or new versions of one, are separate orderings (`replaces` links a new version to the one before). **The database never says where to get a fan cut**: no links, no file names, no hashes.

### Cuts, languages, dubs and subtitles

Three different things vary between versions of a show, and only the first two are metadata:

| What varies | Example | Where it lives |
| --- | --- | --- |
| **The cut**: where episodes start and end | 15 long broadcast episodes vs 22 shorter streaming ones | Separate episodes, each listed by its own ordering. |
| **The language of the text**: titles, overviews, season names | "Capítulo 1" / "Chapter 1" | Localized text on every entry; Jellyfin picks the library's metadata language. |
| **Audio and subtitle tracks**: dubs, subtitles | Spanish audio with English subtitles, or the English dub | In the video files. Jellyfin reads them from the files, and players choose; the database has nothing to say about them. |

So a Spanish Blu-ray with an English dub is the broadcast cut (same episodes, same ordering) with an extra audio track, and needs no ordering of its own unless its discs number the episodes differently (then it is `dvd`). The streaming version is a `digital` ordering (say `netflix`, made by Netflix), whether watched in Spanish with subtitles or dubbed in English; a library set to English shows its English titles, one set to Spanish its Spanish ones.

Series fields, in order: `id`, `title` (must include the `original_language`), `original_language`, `aliases` (`[{"lang": "en", "title": "…"}]`), `overview`, `premise`, `type`, `status` (`continuing`, `ended`, `upcoming`), `first_aired`, `last_aired`, `countries`, `networks`, `studios` (production companies), `genres`, `tags`, `runtime_minutes`, `homepage`, `trailers`, `images`, `content_ratings`, `external_ids`, `credits`, `episodes`, `orderings`, `editions` (see [Editions](#editions)).

- `overview` and `premise` are two kinds of description. `overview` is about the title, as an encyclopedia gives it: who made it, who stars, what it's based on and what it's about. `premise` is the story's setup, as a details page introduces it: who, where and what's at stake, with no cast or production and nothing past the setup. Jellyfin's overview is the premise, else the encyclopedic `overview` (the plugin's Overview text: Premise, else overview; Premise only leaves titles without a premise to the next provider, and None leaves them all), in the library's language, else English. A premise may be AI-written: condensed from the entry's own Wikipedia summary, or translated into English from the premise another edition of Wikipedia gives (most films' premises come from French, Portuguese or Spanish Wikipedia, as English Wikipedia's film articles retell the whole plot), marked `ai_generated` with that source, never from an AI's memory. A translation reads as natural English, with the names English viewers know (characters, places, titles), and no facts beyond its source. Imports keep an AI-written premise and replace it only with Wikipedia's own. Movies have both too.
- `type`: `scripted`, `miniseries`, `reality`, `documentary`, `talk_show`, `news` or `game_show`. Imports take it from Wikidata's classes (miniseries) and genres; left out when they don't say.
- `homepage`: the official website, a plain `http://` or `https://` address of at most 500 characters with no user name or password in it. It's the only link an entry may hold; a contributor's change to it is held for a look.
- `trailers`: `[{"site": "youtube", "key": "dQw4w9WgXcQ"}]`, the site and its id for the video, never a link (the plugin makes the address). Only videos Wikidata marks as trailers are imported, never other videos of a title, which can be the whole film.
- `images`: pictures on [Wikimedia Commons](https://commons.wikimedia.org), linked and never copied: `[{"kind": "poster", "file": "Example poster.jpg", "license": "CC BY-SA 4.0", "author": "Jane Photographer", "width": 3000, "height": 4500}]`. `kind` is `poster` or `logo` (series and movies) or `photo` (people); `file` is the Commons file name without `File:`; `license` is what the file's Commons page states, one of `CC0`, `Public domain`, `CC BY 1.0` to `4.0` or `CC BY-SA 1.0` to `4.0` (never a non-commercial or no-derivatives license, never fair use); `author` is whom to credit, in plain text, and may be left out only for CC0 and public-domain files; `width` and `height` are the original's, when known. Best first. Imports and `fill-images` take them from Wikidata (P3383 poster, P154 logo, P18 a person's image) and Commons, and record each file as a `wikimedia-commons` source.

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
  "tags": [
    {
      "tag": "island"
    },
    {
      "tag": "isolation",
      "source": "wikipedia:en",
      "ai_generated": true
    }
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
      "type": "aired",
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
      "type": "dvd",
      "name": {
        "en": "US discs"
      },
      "default": true,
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
    },
    "dvd-uk": {
      "type": "dvd",
      "name": {
        "en": "UK discs"
      },
      "description": {
        "en": "Two discs: the special closes the second."
      },
      "seasons": [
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
            "ep-h3k5r7t9",
            "ep-x2c4z6p8"
          ]
        }
      ]
    },
    "fan-no-special": {
      "type": "fan",
      "name": {
        "en": "Without the special"
      },
      "description": {
        "en": "The three regular episodes as one season."
      },
      "made_by": [
        {
          "name": "Example Fan Edits"
        }
      ],
      "version": "1.0",
      "released": "2021",
      "seasons": [
        {
          "number": 1,
          "episodes": [
            "ep-7d1q9w3e",
            "ep-m4n8b2v6",
            "ep-h3k5r7t9"
          ]
        }
      ]
    }
  }
}
```

## Movie

Fields, in order: `id`, `title`, `original_language`, `aliases`, `overview`, `premise`, `tagline`, `release_dates`, `runtime_minutes`, `countries`, `studios`, `genres`, `tags`, `homepage`, `trailers`, `images`, `content_ratings`, `external_ids`, `credits`, `editions` (see [Editions](#editions)), `sources`, `provenance`. A release date has a `country`, a `date` and a `type`: `premiere`, `theatrical`, `digital`, `physical` or `tv`. `homepage`, `trailers` and `images` are as for series.

A movie or series says nothing about the collections it's in: a collection names its titles (see [Collection](#collection)).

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
  "tags": [
    {
      "tag": "island"
    }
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

Fields, in order: `id`, `name` (as written in each language or script), `other_names`, `gender`, `birth_date`, `death_date`, `birth_place`, `biography`, `images` (photos only, as for series), `external_ids`, `sources`, `provenance`.

- `other_names`: `[{"lang": "en", "name": "…"}]`, names the person is also known by (birth names, stage names, other spellings), never one that is already their `name` in that language.
- `gender`: `female`, `male` or `non_binary`, as the person identifies (trans women are `female`, trans men `male`). Left out when unknown or anything else.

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

## Tags

Tags say what a series, episode or movie is about, beyond its genres. Each tag is defined once in `data/tags.json`, with an id, a `category`, a `name` per language (English required) and a `description` saying when to use it (English required):

| Category | For | Examples |
| --- | --- | --- |
| `theme` | What it's about | Heist, Time travel, Found family |
| `mood` | How it feels | Tense, Cozy, Dark |
| `setting` | Where it takes place | Space, Small town, Hospital |
| `time_period` | When it takes place | The 1980s, Victorian era, Near future |
| `style` | How it's made | Anthology, Mockumentary, Based on a book |
| `content_note` | What viewers may want to know beforehand | Flashing lights, Graphic violence |

An entry lists the tags that fit, most important first:

```json
"tags": [
  { "tag": "island" },
  { "tag": "isolation", "source": "wikipedia:en", "ai_generated": true }
]
```

- `source` says what the tag is based on: one of the sources in `data/sources.json`, such as `wikidata` or `wikipedia:en` (see [Sources and provenance](#sources-and-provenance)). Leave it out when you add a tag from your own knowledge of the work.
- `ai_generated: true` marks a tag an AI suggested, rather than one a person chose. It must name its `source`: AI suggestions are based on the data we pulled, never on what the AI remembers. A person can confirm one by removing `ai_generated`.
- Add a new tag to `data/tags.json` before using it. Prefer an existing tag, and keep descriptions concrete, so people and the AI apply tags the same way.

## Sources and provenance

Every value can say where it came from, so the credit is always right, imports never overwrite people's work, and a source's data can be taken out again.

**`data/sources.json`** lists the sources data may come from: only openly licensed ones whose license lets their data into a CC BY-SA database. Each has an `id`, a `name`, its `license` (SPDX), its `url`, the `terms_url` where its terms were read and the date they were last checked (`terms_checked`), the `attribution` it needs, and `language_editions: true` if it has editions per language. Today: `wikidata` (CC0) and `wikipedia` (CC BY-SA 4.0, named with its edition: `wikipedia:en`, `wikipedia:es`). Adding a source means checking its license first.

On a series, episode, movie or person:

```json
"sources": [
  { "source": "wikidata", "id": "Q29647346", "retrieved": "2026-12-06" },
  { "source": "wikipedia:en", "id": "Money Heist", "retrieved": "2026-12-06" }
],
"provenance": {
  "first_aired": { "source": "wikidata" },
  "overview.en": { "source": "wikipedia:en" },
  "title.es": { "source": "wikidata" }
}
```

- `sources` are the entry's records in each source: the item or article it came from, and when values from it were last taken.
- `provenance` says where each value came from, keyed by the field (`first_aired`, `genres`, `credits`), or for text and maps the field and its key (`overview.en`, `external_ids.imdb`, `orderings.aired`). Each must name a value the entry has and a source it lists in `sources`.
- **A value without provenance was added by a contributor.** When you correct an imported value, remove its provenance entry: it's yours now, and imports will leave it alone.
- `ai_generated: true` marks text an AI wrote, condensed or translated from its `source`. Only `overview`, `premise`, `tagline` and `biography` may be AI-written.
- Episodes have their own `sources` and `provenance`. Tags, and what a collection contains, carry their source themselves.

## Collection

A franchise, a film series or a list, as a record of its own that names what's in it. A title can be in several, films and series mix, and none of the titles' own files change.

Fields, in order: `id`, `kind`, `name`, `overview`, `contains`, `excluded`, `orders`, `external_ids`, `sources`, `provenance`.

- `kind`: `franchise` (everything of one story or world: Star Wars), `series` (films, or series, that follow one another: The Dark Knight trilogy) or `list` (titles put together for another reason: a studio's films, a critics' poll). Media servers make box sets from the first two, never from lists.
- `contains`: each item is one of
  - a title or a collection here: `{"id": "mv-8f2h4j6k"}`;
  - a title the database doesn't have yet, by `type` (`movie` or `series`), `title`, `released` (a day, month or year) and at least one external id. Apps show it as missing. Once the title is added it counts as that entry, and the next import names it by its id.

  `source` says which source put an item there; one without it is a contributor's, and imports never take it out.
- **Collections inside collections**: "The Skywalker Saga" is inside "Star Wars", and its films are named only there. Nothing can be inside itself, however deep.
- `excluded`: ids, or Wikidata items, that imports must not put (back) in. **When you take out a title an import added, add it here**, or the next import adds it again (the review says so).
- `orders`: orders other than release order, by key: `story`, or a name such as `machete`, each with an optional `name` and its `items`: ids of titles in the collection or in those inside it, or the Wikidata item of one not here. Release order has none: it's worked out from the titles' dates.
- Collections live in `data/` only. One may name titles in `full/`; core's database lists those by name, as titles it doesn't have.

```json
{
  "id": "co-5s7v9x1z",
  "kind": "franchise",
  "name": {
    "en": "The Island Stories"
  },
  "overview": {
    "en": "Every story set on the island."
  },
  "contains": [
    {
      "id": "co-2n4p6r8t"
    },
    {
      "id": "tv-3k9x2m7q"
    }
  ],
  "excluded": [
    "mv-yfj8k60k"
  ],
  "orders": {
    "story": {
      "name": {
        "en": "Story order"
      },
      "items": [
        "mv-8f2h4j6k",
        "tv-3k9x2m7q",
        "Q999000004"
      ]
    }
  },
  "external_ids": {
    "wikidata": "Q999000005"
  }
}
```

## Editions

Series and movies can list their home-video releases (Blu-ray, DVD), so people can see the best version there is and what each release holds. Contributors add them by hand; imports never add or change them (no open source we may copy has them: Blu-ray.com's terms forbid copying). Facts about the discs only: no reviews, scores, prices, cover art, packaging or barcodes. Streaming quality is left out.

`editions` is keyed like orderings, by a short name chosen for the entry (lower case words joined by hyphens: `us-bluray`, `uk-4k-extended`):

```json
"editions": {
  "us-4k-extended": {
    "format": "uhd_bluray",
    "country": "US",
    "regions": ["free"],
    "released": "2022",
    "resolution": "2160p",
    "hdr": ["dolby_vision", "hdr10"],
    "audio": {"format": "dolby_atmos", "channels": "7.1.4"},
    "discs": 2,
    "runtime_minutes": 213,
    "cut_name": {"en": "Extended Edition"},
    "cut_description": {"en": "Adds twelve minutes of scenes cut from the cinema release."}
  }
}
```

| Field | |
| --- | --- |
| `format` | Required: `uhd_bluray`, `bluray`, `bluray_3d`, `hd_dvd` or `dvd`. |
| `country` | Where it was released (ISO 3166-1 alpha-2). |
| `regions` | Disc regions it plays in: `A`, `B`, `C` for Blu-ray (and Ultra HD and 3D), `1` to `8` for DVD, or `free` alone for region-free. HD DVD had no regions: use `free` or leave it out. |
| `released` | When it came out: `2017-12-20`, `2017-12` or `2017`. |
| `resolution` | `2160p` (Ultra HD Blu-ray only), `1080p`, `1080i`, `720p` (Blu-ray, 3D and HD DVD), `576p`, `576i`, `480p`, `480i`. |
| `hdr` | Ultra HD Blu-ray only: `dolby_vision`, `hdr10_plus`, `hdr10`, `hlg`, as many as it carries. |
| `audio` | Its best audio track: `format` (`dolby_atmos`, `dts_x`, `dolby_truehd`, `dts_hd_ma`, `lpcm`, `dolby_digital_plus`, `dts`, `dolby_digital`, `mpeg`) and `channels` (`2.0`, `5.1`, `7.1`, or with height speakers `7.1.4`). |
| `discs` | How many discs. |
| `runtime_minutes` | How long it runs on these discs: a movie's cut, or a series' episodes in all. Worth giving when a cut is longer or shorter than the entry's own `runtime_minutes`. |
| `cut_name`, `cut_description` | Which cut it holds and what differs in it, per language. Leave both out for the cut first released; a description needs a name. |
| `ordering` | Series only: the key of the ordering its discs follow (`dvd`, `aired`). |

The best edition isn't stored: the database ranks each entry's editions by resolution, then the best HDR format, then the best audio, then the format (`docs/database.md`).

## Not yet in the format

- **Artwork**: waiting on the artwork decision (see `design.md`).
- **Multi-part episodes** told apart from two-part stories.
- **Which episodes of one cut correspond to which of another** (for carrying watched state across), and **air dates per country**.
- An editor-friendly JSON Schema, generated from the models.

## Locks and trusted people

`governance/` (outside `data/`, changed only by the owner) says who may change what:

- `trusted.json`: `owner`, the repository owner's GitHub login, who may always change everything, and `trusted`, the people (`github`, `added`, optional `note`) the owner trusts to change locked entries.
- `locks.json`: series and movies considered complete and accurate (`entry`, `locked`, `by`, `reason`). Only the owner and trusted people may change a locked entry; imports leave it alone.

`nmdb lock <id> --reason="…"`, `nmdb unlock <id>`, `nmdb trust <login>` and `nmdb untrust <login>` edit them. The Review workflow enforces them on every pull request and the Audit workflow on every change to `main`.

## Plain text

Every string in the data is plain text: no HTML or XML markup or entities, no script addresses, no links (except the sources' own addresses in `sources.json`), no control characters, and no invisible characters that change how text reads (bidirectional overrides, zero-width spaces). Apps show this text in web pages, so this keeps it from carrying code.


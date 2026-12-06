# Design (draft)

## Goal

Give Jellyfin servers a dependable, free metadata source for TV and movies, matching what users rely on TheTVDB for today, and do it with data under an open license.

## Pieces

### 1. Metadata service

- Public **read API** (versioned, e.g. `/v1/...`), cacheable, rate-limited, usable without an account. API keys are optional and free, only used to raise limits.
- **Write side** for contributors: accounts, edits with history, moderation and revert. Everything versioned.
- Bulk **data dumps** published on a schedule so mirrors and offline use are possible.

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

Plugin settings: preferred language(s), episode ordering, image language preferences, optional API key / custom server URL (for mirrors or self-hosting).

Lookup should also work from ids the library already has (TVDB, TMDB, IMDb ids in NFOs or folder names like `[tvdbid-12345]`), so moving an existing library over is painless.

## Data model (first pass)

- **Series**: titles and aliases per language, overview, status, first/last aired, networks, genres, content ratings by country, runtime, original language/country.
- **Seasons and episodes** with multiple **orderings**: aired, DVD, absolute, alternate/story, and specials placed relative to regular episodes (airs-before/after season/episode). This is TheTVDB's core strength and the main thing to get right.
- **Movies**: titles, overview, tagline, release dates per country, collections, ratings, runtime, studios.
- **People and credits**: cast with character names and order, crew with jobs, per series/episode/movie.
- **Artwork**: typed, language-tagged, with size, uploader and vote/score.
- **Translations** for every text field.
- **External ids**: TVDB, TMDB, IMDb, Wikidata, AniDB and others, so items can be matched across sources.

## Where the data comes from

- **Wikidata** (CC0) to seed series, movies, people and cross-ids.
- **Community contributions** for everything else, episode data and artwork above all.
- **User libraries**: an opt-in way for Jellyfin admins to submit corrections they made locally.
- Data from TheTVDB, TMDB or IMDb is **not** copied: their terms forbid it, and the database would carry their restrictions. Their ids are stored only to match items.

## Open questions

1. **Service stack**: Kotlin + Ktor (same as Nitrate's core), or something else? Database: PostgreSQL is the default assumption.
2. **Licenses**: code (e.g. AGPL-3.0 for the service, GPL-3.0 for the plugin, since it builds on Jellyfin's libraries), data (CC0 like Wikidata/MusicBrainz core, or CC BY-SA?), and artwork (uploads need their own license terms).
3. **Plugin location**: a separate plugin in this repo, or part of Nitrate Companion?
4. **Hosting and costs**: where the public API runs, and how its bandwidth (images especially) gets paid for.
5. **Editing UI**: website, inside Nitrate's admin tools, or both?

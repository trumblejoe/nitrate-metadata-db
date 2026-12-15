# Nitrate Metadata DB

An open, community-maintained metadata database for TV shows and movies, built to feed **Jellyfin servers** the metadata they need: titles, overviews, seasons and episodes (with every episode ordering), cast and crew, and external ids. Artwork isn't included yet; Jellyfin's other image plugins can supply it in the meantime.

> Why: TheTVDB keeps raising prices and could become unusable for self-hosters. Jellyfin's TV libraries depend on it more than anything else. This project is meant to replace it with data that no one can put behind a paywall.

## How it reaches Jellyfin

```
 Contributors ──► pull requests (files in git) ──► CI builds SQLite release ──► Jellyfin plugin (local copy) ──► Jellyfin server ──► any Jellyfin client
```

1. **The data**: plain files in this repo, reviewed through pull requests. GitHub Actions validates them and publishes a SQLite database with each release.
2. **A Jellyfin metadata provider plugin**: shows up next to TheTVDB and TheMovieDb in a library's *Metadata downloaders*. It downloads the database, keeps it up to date, and answers lookups locally. It identifies items, fetches series/season/episode/movie/person metadata, and adds a `NitrateDb` external id.

Because the data goes in through the server, every Jellyfin client benefits, Nitrate included.

## Status

Early. The data format, its validator, the SQLite release pipeline, the Jellyfin plugin and an importer from Wikidata and Wikipedia are in place; a first set of shows and movies is imported, and the editor in Nitrate is next.

- [`docs/design.md`](docs/design.md): the design, decisions and open questions
- [`docs/data-format.md`](docs/data-format.md): how entries are written
- [`docs/importing.md`](docs/importing.md): importing from Wikidata and Wikipedia, and how every value records its source
- [`docs/premise-pass.md`](docs/premise-pass.md): the daily pass that writes English premises from other Wikipedias
- [`docs/database.md`](docs/database.md): the core and full databases, the SQLite schema, and how the plugin gets updates
- [`plugin/README.md`](plugin/README.md): the Jellyfin plugin, its setup and installation

## License

- **Data:** [CC BY-SA 4.0](LICENSES/CC-BY-SA-4.0.txt). Credit "Nitrate Metadata DB contributors" and keep changes to the data under the same license.
- **Jellyfin plugin:** GPL-3.0. **Tooling and service code:** AGPL-3.0.
- **No AI training without the license:** text and data mining rights are reserved under EU law. Training on this data, or mining it, is allowed only on CC BY-SA 4.0's terms, attribution and share-alike included.

Details in [`LICENSE.md`](LICENSE.md).

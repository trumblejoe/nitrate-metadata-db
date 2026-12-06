# Nitrate Metadata DB

An open, community-maintained metadata database for TV shows and movies, built to feed **Jellyfin servers** the metadata they need: titles, overviews, seasons and episodes (with every episode ordering), cast and crew, artwork and external ids.

> Why: TheTVDB keeps raising prices and could become unusable for self-hosters. Jellyfin's TV libraries depend on it more than anything else. This project is meant to replace it with data that no one can put behind a paywall.

## How it reaches Jellyfin

```
 Contributors / importers ──► Nitrate Metadata DB (service + API) ◄── Jellyfin metadata provider plugin ──► Jellyfin server ──► any Jellyfin client
```

1. **The database and API**: stores the metadata and serves it over a public read API.
2. **A Jellyfin metadata provider plugin**: shows up next to TheTVDB and TheMovieDb in a library's *Metadata downloaders* and *Image fetchers*. It identifies items, fetches series/season/episode/movie/person metadata and artwork, and adds a `NitrateDb` external id.

Because the data goes in through the server, every Jellyfin client benefits, Nitrate included.

## Status

Planning. See [`docs/design.md`](docs/design.md) for the draft design and open questions.

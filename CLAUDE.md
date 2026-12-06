# Nitrate Metadata DB

Open metadata database for TV and movies, feeding Jellyfin servers through a Jellyfin metadata provider plugin. Sister project of Nitrate (github.com/trumblejoe/nitrate), the Jellyfin client.

- Design and open questions: `docs/design.md`. Keep it up to date when decisions are made.
- Never copy data from TheTVDB, TMDB, IMDb or other sources whose terms forbid it; store their ids only for matching.
- The plugin talks to Jellyfin's provider interfaces; keep everything Jellyfin-specific there, so the service stays usable by other media servers.
- Licenses (`LICENSE.md`): `data/` and everything built from it is CC BY-SA 4.0 with a text-and-data-mining reservation, `plugin/` is GPL-3.0, everything else AGPL-3.0. Every build of the data (SQLite, dumps, manifests) carries the license, the credit line and the reservation in machine-readable form. Only import data whose license allows it into CC BY-SA (CC0 and public domain do; CC BY-NC or "free for personal use" do not).

# Nitrate Metadata DB

Open metadata database for TV and movies, feeding Jellyfin servers through a Jellyfin metadata provider plugin. Sister project of Nitrate (github.com/trumblejoe/nitrate), the Jellyfin client.

- Design and open questions: `docs/design.md`. Keep it up to date when decisions are made.
- Never copy data from TheTVDB, TMDB, IMDb or other sources whose terms forbid it; store their ids only for matching.
- The plugin talks to Jellyfin's provider interfaces; keep everything Jellyfin-specific there, so the service stays usable by other media servers.

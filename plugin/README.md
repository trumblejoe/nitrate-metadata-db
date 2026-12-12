# Jellyfin plugin

Gives Jellyfin series, season, episode, movie and person metadata from the Nitrate Metadata DB. It reads a local copy of the database, kept up to date from the repository's releases, so lookups never wait on the network.

- `Nitrate.MetadataDb/`: the plugin (C#, .NET 10, against Jellyfin 12.4's packages; GPL-3.0).
- `Nitrate.MetadataDb.Tests/`: its tests, over a database built from `examples/` (`Fixtures/`).

```bash
dotnet test plugin/Nitrate.MetadataDb.Tests
```

## What it does

| Part | Where |
| --- | --- |
| Metadata providers for series, seasons, episodes, movies and people | `Providers/` |
| The `NitrateDb` id in Jellyfin's metadata editor, and a link to the entry's file | `Providers/ExternalIds.cs` |
| Reading the database | `Database/MetadataDatabase.cs` |
| Updating it from the latest release (checked against the manifest's hashes before it replaces the copy in use) | `Database/DatabaseUpdater.cs`, the scheduled task *Update the Nitrate Metadata DB* |
| Signing in to GitHub (device flow), kept on the server in its own owner-only file | `GitHub/` |
| The dashboard page and the admin API (`/NitrateMetadataDb/...`) for Nitrate | `Configuration/configPage.html`, `Api/` |
| Reviewing entries: values and their sources, gaps, coverage of the libraries | `Api/ReviewController.cs`, `Api/Review.cs` |

**Matching.** An item is matched by its `NitrateDb` id, else by the TheTVDB, TMDB, IMDb, TVmaze, AniDB and Wikidata ids it already has, else by title. Every one of those ids the database knows must point to the same entry: when they point to different entries the item is not matched at all (not even by title), and is listed under **Provider ID problems** on the plugin's page as *Conflicting IDs*; *Identify* then offers every entry they point to (for films IMDb's first, then TMDB's; for series TheTVDB's, then TVmaze's), and choosing one settles it. Ids the database doesn't know don't count. A title match is used automatically only when it is exact and the year is within one; otherwise *Identify* lists the candidates. People are matched by id (the same rule) or by a name only one person has.

**Provider ids are only added, never replaced.** A matched item gets its `NitrateDb` id and every outside id the database has that the item doesn't have yet. An id the item already has with another value (set by another provider or an admin) is left as it is and listed as *Different IDs*, with the database's value and the entry the item's value points to, if any: remove the item's id in the metadata editor and refresh if it's wrong, or correct the entry if ours is. The notes (`id-notes.json` in the plugin's folder, the newest 500) go when the item next matches cleanly, or with **Clear the list**.

**Episodes** are found by season and number in the series' ordering, else by their own id, else by air date. The ordering is:

1. the one chosen for the series in Jellyfin's metadata editor, in the **Nitrate Metadata DB episode order** field (an ordering's key, such as `netflix` or `fan-condensed-v2`; fan cuts are chosen only this way);
2. else the default ordering of the type the series' **episode order** setting names (Aired, DVD, Absolute, Digital, TV, Alternate or Regional);
3. else the aired ordering. Specials get Jellyfin's *airs before/after* fields. A file holding several episodes gets all their names.

**Tags.** Series, episodes and movies get the database's tags as Jellyfin tags, in the library's language where a tag has it. On the plugin's page, admins can turn tags off, leave out content notes, or leave out tags an AI suggested.

**Languages.** Text comes in the library's metadata language, else another variant of it, else the original language, else English.

## The admin API

All routes need a signed-in user: the review routes a metadata editor or server admin, `Me` and editions anyone, the rest a server admin. The review routes answer in camelCase JSON.

| Route | |
| --- | --- |
| `GET /NitrateMetadataDb/Me` | `{ isAdmin, isEditor }` for the signed-in user, so apps know whether to offer the review screens. |
| `GET /NitrateMetadataDb/IdNotes`, `DELETE /NitrateMetadataDb/IdNotes` | The provider ID problems, newest first: `Problem` (`conflict`: not matched; `differs`: matched to `Entry`, the item's ids kept), `Kind` (`tv`, `mv`, `pp`, `ep`), `Title`, `Year`, `Path`, `Ids` (`Key`, `Value` and the `Entry` it points to), `Database` (the database's value per key, for `differs`) and `Seen`; or clears them. Administrators only. |
| `GET /NitrateMetadataDb/Search?q=&kind=&year=` | Finds series, movies and people by title or name in any language (every word must match; exact titles first, then the closest `year`), or by an outside id (Wikidata `Q…`, IMDb `tt…`/`nm…`), up to 20 of each kind; `kind` is `tv`, `mv` or `pp` (all when not given). Each result has its `NitrateDb` id, what it is, its title (English when it has one), every title by language and its year. Any signed-in user; the plugin's page offers it as **Find an entry**, with buttons to copy the id or review the entry. |
| `GET /NitrateMetadataDb/Entries/{id}/Review` | One series, movie or person (by its `NitrateDb` id) for review: every value with its source (`contributor` when a person added it) and whether an AI wrote it, its records in sources with links, its lock, what it's missing, coverage counts and a 0–100 score; for a series also the episodes missing a title, overview, air date or aired number (up to 500). 400 for a malformed or episode id, 404 when there's no such entry. |
| `GET /NitrateMetadataDb/Coverage?limit=100` | The series and movies in this server's libraries that have a `NitrateDb` id, least complete first (score and top gaps; at most 1000). |
| `GET /NitrateMetadataDb/Status` | The database in use, the last update, and the GitHub sign-in. |
| `GET /NitrateMetadataDb/Series/{id}/Orderings` | A series' orderings (by its `NitrateDb` id): key, type, default, name, description, who made it, version, release and episode count, for choosing one. |
| `GET /NitrateMetadataDb/Series/{id}/Specials?ordering=` | A series' specials (season 0) in an ordering, its aired one by default: number, title, air date, running time, `kind`, whether it is bonus material (recap, behind the scenes, deleted scenes), the parts a combined special joins, the episode an extended version is a cut of, and where it falls among the episodes. Any signed-in user. |
| `GET /NitrateMetadataDb/Entries/{id}/Editions` | A series' or movie's home-video editions (by its `NitrateDb` id), best first: rank, format, country, regions, release, resolution, HDR formats, best audio, disc count, running time, the ordering a series' discs follow, and the cut's name and description. An empty list when it has none. |
| `POST /NitrateMetadataDb/Database/Update` | Checks for a newer database now. |
| `POST /NitrateMetadataDb/GitHub/SignIn` | Starts signing in; the answer has the code to enter and where. |
| `POST /NitrateMetadataDb/GitHub/SignOut` | Signs out. |

The GitHub token never leaves the server: the apps ask the plugin, and the plugin talks to GitHub.

## Review for metadata editors

Jellyfin has no permission for editing metadata, so the plugin's page has a **Metadata editors** list: tick the users who may review entries (administrators always may). The review routes above are for the plugin's page (**Review an entry**) and for client apps such as Nitrate. Each review and coverage request is logged, at Information level, with the user's name and the id asked for. Editing itself, sending changes back to the repository, isn't built yet.

**Text safety.** The repository rejects markup in its data, but as a second line of defence everything the plugin hands to Jellyfin (titles, overviews, taglines, biographies, names, tag names, characters, networks, studios) is cleaned by `TextSafety.cs`: anything that looks like an HTML tag, control characters other than newlines, bidirectional overrides and isolates, zero-width spaces and byte order marks are removed. The dashboard page builds everything from data with `textContent`, never as HTML. Official websites are handed on only if they're plain `http`/`https` addresses with no user name or password, and trailers are built from YouTube video ids the plugin checks itself; the database holds no other links. Movies in a film series get Jellyfin's collection name and TMDB collection id, so Jellyfin's automatic box sets group them.

## Setting up GitHub sign-in

While the repository is private, the plugin needs a GitHub sign-in to download releases. It signs in through a GitHub App, which you create once:

1. On GitHub: **Settings → Developer settings → GitHub Apps → New GitHub App**.
2. Name it (e.g. *Nitrate Metadata DB*), set the homepage to the repository, and clear **Webhook → Active**.
3. Tick **Enable Device Flow**.
4. Under **Repository permissions**, set **Contents** to *Read-only*. (Sending contributions will later need *Read and write*, plus **Pull requests** *Read and write*.)
5. Under **Where can this GitHub App be installed?**, choose **Only on this account**, and create the app.
6. On the app's page, under **Optional features**, opt out of **User-to-server token expiration**, so servers stay signed in (refreshing an expiring token needs the app's secret, which servers don't have).
7. Note the app's **Client ID**, then **Install App** on the `nitrate-metadata-db` repository only.

Then, in Jellyfin: **Dashboard → Plugins → Nitrate Metadata DB**, enter the client id, save, choose **Sign in with GitHub**, and enter the code shown at github.com/login/device. Each server's admin signs in with their own GitHub account, which must be a collaborator on the repository while it is private.

## Installing (while the repository is private)

Jellyfin can't install from a private repository's catalog, so the first install is by hand:

1. Download `nitrate-metadata-db-plugin.zip` from the repository's **Plugin (latest build)** release on GitHub (or the `nitrate-metadata-db-plugin` artifact of the latest successful **Build** run).
2. Unzip it into a folder named `Nitrate Metadata DB` in the server's `plugins` folder (for example `/var/lib/jellyfin/plugins/Nitrate Metadata DB/`), and restart Jellyfin.
3. Set up GitHub sign-in (above), then **Check for an update now** on the plugin's page.
4. In each library's settings, tick **Nitrate Metadata DB** under the metadata downloaders and move it to the top to prefer it.

## Updates

After that the plugin updates itself, since Jellyfin's catalogs can't reach a private repository. Every push to main that changes the plugin and passes the Build workflow puts the new build in the repository's `plugin` release (`nitrate-metadata-db-plugin.zip` and `plugin.json`, with its version, size, SHA-256 and the Jellyfin version it needs). The plugin's update task (when the server starts and every 12 hours) and **Check for an update now** read that release through the GitHub sign-in, before updating the database. A newer build is downloaded, checked against `plugin.json` (size, SHA-256, that it is this plugin and that version), and unpacked into a new folder beside the running one (`Nitrate Metadata DB_<version>`), as Jellyfin's own installer does. Jellyfin loads the newest version at the next restart; the dashboard shows that a restart is needed. A build that needs a newer Jellyfin is left alone. Switching off automatic updates on the plugin's page under My Plugins stops the automatic checks; **Check for an update now** still installs. Code: `Updates/PluginUpdater.cs`.

Once the repository is public, the plugin will also be offered through a plugin catalog, and signing in will only be needed for contributing.

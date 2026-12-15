# Data

Everything here is under [CC BY-SA 4.0](../LICENSES/CC-BY-SA-4.0.txt), with text and data mining rights reserved (see [`LICENSE.md`](../LICENSE.md)). By contributing you license your contribution the same way.

- `series/`, `movies/`, `people/`: one JSON file per entry, at `<folder>/<2 characters of the id>/<id>.json`. These are core's entries, the database the Jellyfin plugin downloads; entries in the full database only are in [`../full/`](../full/README.md), in the same format.
- `genres.json`: the genres entries may use.
- `sources.json`: the openly licensed sources data may come from, with their licenses and the credit they need.
- `tags.json`: the tags entries may use (themes, moods, settings, eras, styles, content notes), each with a description of when to use it.

The format is described in [`docs/data-format.md`](../docs/data-format.md). Before opening a pull request:

```bash
./gradlew :tools:run --args="format"     # put files in canonical form
./gradlew :tools:run --args="validate"   # check everything
```

Imported values say where they came from (`provenance`); when you correct one, remove its provenance entry so the next import leaves your value alone. See [`docs/importing.md`](../docs/importing.md).

Only add what you know from a source that allows it: your own knowledge, the work itself, or openly licensed sources such as Wikidata. Never copy from TheTVDB, TMDB, IMDb or similar sites; their ids may be added for matching only, and don't look entries up there to check your work either. Fan cuts are welcome as metadata, but never say where to get one.

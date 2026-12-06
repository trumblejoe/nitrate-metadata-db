# Data

Everything here is under [CC BY-SA 4.0](../LICENSES/CC-BY-SA-4.0.txt), with text and data mining rights reserved (see [`LICENSE.md`](../LICENSE.md)). By contributing you license your contribution the same way.

- `series/`, `movies/`, `people/`: one JSON file per entry, at `<folder>/<2 characters of the id>/<id>.json`.
- `genres.json`: the genres entries may use.
- `tags.json`: the tags entries may use (themes, moods, settings, eras, styles, content notes), each with a description of when to use it.

The format is described in [`docs/data-format.md`](../docs/data-format.md). Before opening a pull request:

```bash
./gradlew :tools:run --args="format"     # put files in canonical form
./gradlew :tools:run --args="validate"   # check everything
```

Only add what you know from a source that allows it: your own knowledge, the work itself, or openly licensed sources such as Wikidata. Never copy from TheTVDB, TMDB, IMDb or similar sites; their ids may be added for matching only, and don't look entries up there to check your work either. Fan cuts are welcome as metadata, but never say where to get one.

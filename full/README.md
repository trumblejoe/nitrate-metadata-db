# full/

Entries in the **full** database only: series, movies and people that aren't in core. Same format and
layout as `data/` (`series/`, `movies/`, `people/`, each file at the path its id gives), and the same
checks, sources and licence. An entry is in `data/` or here, never both.

- **Core** (`data/`) is what the Jellyfin plugin downloads: the titles most libraries have, with text
  in English and Japanese only.
- **Full** is built from `data/` and `full/` together, with text in every language, and published
  only by hand (the Release full workflow) until the plugin can use it.

Import lists under `imports/full/` put new titles here; `nmdb move core|full <id>...` moves entries
between the two, and people follow the titles crediting them. See `docs/database.md`, "Core and full".

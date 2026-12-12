# Backlog

Open work, one item per entry, removed when done (git history and the other docs record what was finished).

- **Entry editor: copying and linked entries (larger feature, its own session).** There's no way today to create an entry except writing its JSON by hand with an id from `nmdb new-id`, and nothing in Nitrate edits metadata yet. Wanted:
  - **Copy** an episode or movie as the start of a new one: a new id, keeping the fields a contributor chooses, and dropping external ids, sources and provenance (copied text becomes the contributor's, and must never carry an import's provenance or anything Jellyfin got from TheTVDB or TMDB; `design.md`, open question 2).
  - **Create a linked entry** from an existing one: an extended cut of this episode (a season 0 special with `kind: extended` and `cut_of`), installments and their combined special (`parts`), a movie edition or a series edition (`editions`), the next film in a film series (`collection`).
  - **Where:** `nmdb` commands first (copy, new special/cut/edition from an entry), so contributors without the apps can use them; then plugin admin routes that turn an edit into a pull request through the plugin's GitHub sign-in (`nmdb review` and the Merge workflow check it as usual); then Nitrate screens, which may mean redesigning how Nitrate shows an entry's details for editing.
- **Specials still for contributors:** featurettes, recaps and extended cuts that Wikipedia mentions only in prose (for Battlestar Galactica 2004: The Series Lowdown, the extended Pegasus, the extended Razor, the season 3 recap) are added to season 0 by hand, with their `kind` and `cut_of`.
- **"The Accountants (2006)"-style webisode seasons:** a whole season of numbered webisodes under a heading with no season number is still left out of imports, with a note.
- **Nitrate screens for editions and specials:** the plugin serves `Entries/{id}/Editions` and `Series/{id}/Specials` (kind, bonus, parts, cut_of); Nitrate doesn't show them yet.
- **Plugin on more Jellyfin servers:** it has only run on the owner's server so far.
- **Japan Media Arts Database importer for anime:** its monthly dataset (github.com/mediaarts-db/dataset, free reuse; credit it with the version, and note our edits) has 6,176 anime series (an207) and 199,358 TV episodes (an201): Japanese episode titles, air dates, staff and studios, no synopses. Match series by Wikidata's Media Arts Database id (P7886, on only 15 of ours today) or by title and first air date; add it to `data/sources.json` with its terms; Japanese titles go in as `ja`, never translated by machine.
- **Commons pictures for every entry:** run `nmdb fill-images` over the whole database (and check how many titles Commons has posters for: few recent ones, since most posters are fair use).

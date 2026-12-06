# Licenses

This repository holds parts under different licenses. The full texts are in [`LICENSES/`](LICENSES).

| Part | Where | License |
| --- | --- | --- |
| Metadata (the database: every data file, and the SQLite builds and dumps made from them) | `data/` and release assets | [CC BY-SA 4.0](LICENSES/CC-BY-SA-4.0.txt) |
| Jellyfin plugin | `plugin/` | [GPL-3.0](LICENSES/GPL-3.0-only.txt) (it builds on Jellyfin's libraries) |
| Tooling and any service code | everything else | [AGPL-3.0](LICENSES/AGPL-3.0-only.txt) |

Credit the data as: **"Nitrate Metadata DB contributors, CC BY-SA 4.0"**, with a link to this repository.

## Data from other sources

Some of the data comes from openly licensed sources, listed in [`data/sources.json`](data/sources.json): Wikidata (CC0) and Wikipedia (CC BY-SA 4.0). Every entry records which of its values came from where, and the release manifest lists the sources it includes with the credit each needs. Wikipedia text stays credited to its articles' contributors.

## Text and data mining, including AI training

The rights holders of the metadata expressly reserve their rights over text and data mining under Article 4(3) of Directive (EU) 2019/790, and under any similar law elsewhere. This covers mining, scraping, and using the data to train, fine-tune or evaluate machine-learning or AI models.

The reservation is made for this project's contributions. Data taken from other sources keeps their terms: Wikidata's values are CC0 and carry no reservation, and Wikipedia's text is under its contributors' CC BY-SA 4.0.

This reservation adds nothing to the CC BY-SA 4.0 terms. It means that the license is the only permission given: anyone who mines the data, or trains on it, must meet every condition of CC BY-SA 4.0, attribution and share-alike included. They may not rely on a text and data mining exception instead.

## Contributions

By contributing to `data/`, you license your contribution under CC BY-SA 4.0 and join the reservation above. Contributions to the plugin are under GPL-3.0, and to anything else under AGPL-3.0.

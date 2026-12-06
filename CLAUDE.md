# Nitrate Metadata DB

Open metadata database for TV and movies, feeding Jellyfin servers through a Jellyfin metadata provider plugin. Sister project of Nitrate (github.com/trumblejoe/nitrate), the Jellyfin client.

- Design and open questions: `docs/design.md`. Keep it up to date when decisions are made.
- Never copy data from TheTVDB, TMDB, IMDb or other sources whose terms forbid it; store their ids only for matching.
- The plugin talks to Jellyfin's provider interfaces; keep everything Jellyfin-specific there, so the service stays usable by other media servers.
- Licenses (`LICENSE.md`): `data/` and everything built from it is CC BY-SA 4.0 with a text-and-data-mining reservation, `plugin/` is GPL-3.0, everything else AGPL-3.0. Every build of the data (SQLite, dumps, manifests) carries the license, the credit line and the reservation in machine-readable form. Only import data whose license allows it into CC BY-SA (CC0 and public domain do; CC BY-NC or "free for personal use" do not).
- Data format: `docs/data-format.md`, defined by the models in `tools/src/main/kotlin/dev/nitrate/metadata/Model.kt` and enforced by `Validator.kt`. Change all three together, and add a test to `ValidatorTest` for every rule.
- Commands: `./gradlew :tools:test`, `./gradlew :tools:run --args="validate"`, `--args="format"`, `--args="build"`, `--args="new-id tv|mv|pp|ep"`. CI (`.github/workflows/build.yml`) runs the tests and `validate` on every push and pull request; `release.yml` publishes the database when it changed.
- Kotlin and kotlinx.serialization versions follow Nitrate's (`gradle/libs.versions.toml`); JDK 21 to build, bytecode for 17.
- The SQLite database (`Build.kt`, `docs/database.md`) must stay deterministic: insert rows in sorted order and store nothing time- or machine-dependent, or every push would publish a release. Bump `SCHEMA_VERSION` for any change the plugin must know about, and keep `docs/database.md` in step.

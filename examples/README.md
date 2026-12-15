# Examples

The made-up entries from [`docs/data-format.md`](../docs/data-format.md), as a repository of their own (`examples/data/`). The plugin's tests use the database built from them:

```bash
GITHUB_SHA= ./gradlew :tools:run --args="build examples plugin/Nitrate.MetadataDb.Tests/Fixtures --all-languages"
```

It's built like core but keeps text in every language (`--all-languages`), since the plugin's tests check how it chooses between them (`docs/database.md`, "Core and full"). CI rebuilds it and fails if the checked-in copy differs, so the plugin is always tested against what the tools build today.

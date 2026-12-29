using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.Data.Sqlite;

namespace Nitrate.MetadataDb.Database;

/// <summary>
/// Reads the local copy of the database (schema: the repository's <c>docs/database.md</c>). Each
/// read opens the file afresh, read-only and unpooled, so the updater can swap in a new copy at
/// any time.
/// </summary>
public sealed partial class MetadataDatabase
{
    /// <summary>The schema versions this plugin reads.</summary>
    public const int SupportedSchemaVersion = 13;

    private readonly string _path;

    /// <summary>Initializes a new instance of the <see cref="MetadataDatabase"/> class.</summary>
    public MetadataDatabase(string path)
    {
        _path = path;
    }

    /// <summary>Gets a value indicating whether a database has been downloaded.</summary>
    public bool Exists => File.Exists(_path);

    /// <summary>The entry an external id (<c>tvdb</c>, <c>tmdb</c>, <c>imdb</c>, …) belongs to, among entries of one kind (<c>tv</c>, <c>mv</c>, <c>pp</c>, <c>ep</c>).</summary>
    public string? FindByExternalId(string kind, string source, string value) =>
        Read(c => Scalar(c, "SELECT entity_id FROM external_ids WHERE source = $source AND value = $value AND entity_id LIKE $kind ORDER BY entity_id LIMIT 1",
            ("$source", source), ("$value", value), ("$kind", kind + "-%")));

    /// <summary>The series an episode belongs to, or null if there's no such episode.</summary>
    public string? SeriesOf(string episodeId) =>
        Read(c => Scalar(c, "SELECT series_id FROM episodes WHERE id = $id", ("$id", episodeId)));

    /// <summary>Gets a value indicating whether an entry with this id exists.</summary>
    public bool Contains(string id)
    {
        var table = TableFor(id);
        return table is not null && Read(c => Scalar(c, $"SELECT id FROM {table} WHERE id = $id", ("$id", id))) is not null;
    }

    /// <summary>
    /// Entries of one kind (<c>tv</c>, <c>mv</c>, <c>pp</c>) whose titles or names contain every word of
    /// <paramref name="name"/>, best first: an exact title before a partial one, then the closest year.
    /// </summary>
    public IReadOnlyList<SearchHit> Search(string kind, string name, int? year, int limit = 10)
    {
        var words = Word().Matches(name).Select(m => "\"" + m.Value + "\"").ToList();
        if (words.Count == 0)
        {
            return [];
        }

        var wanted = Normalize(name);
        return Read(c =>
        {
            var ids = new List<string>();
            using (var command = Command(c, "SELECT entity_id, min(rank) AS r FROM search WHERE search MATCH $q AND entity_id LIKE $kind GROUP BY entity_id ORDER BY r LIMIT 50",
                ("$q", string.Join(' ', words)), ("$kind", kind + "-%")))
            using (var reader = command.ExecuteReader())
            {
                while (reader.Read())
                {
                    ids.Add(reader.GetString(0));
                }
            }

            var hits = ids.Select((id, position) => (Hit: Hit(c, id, kind, wanted), Position: position));

            return hits
                .OrderByDescending(h => h.Hit.ExactTitle)
                .ThenBy(h => year is null || h.Hit.Year is null ? 0 : Math.Abs(h.Hit.Year.Value - year.Value))
                .ThenBy(h => h.Position)
                .Take(limit)
                .Select(h => h.Hit)
                .ToList();
        }) ?? [];
    }

    /// <summary>An entry as a search result (its titles or names and year), or null if there's no such entry.</summary>
    public SearchHit? Describe(string id)
    {
        var kind = id.Length > 3 ? id[..2] : string.Empty;
        return Contains(id) ? Read(c => Hit(c, id, kind, null)) : null;
    }

    private static SearchHit Hit(SqliteConnection c, string id, string kind, string? wanted)
    {
        var titles = Localized(c, id, kind == "pp" ? "name" : "title");
        var aliases = Strings(c, "SELECT title FROM aliases WHERE entity_id = $id", id);
        var exact = wanted is not null && titles.All.Values.Concat(aliases).Any(t => Normalize(t) == wanted);
        int? year = kind switch
        {
            "tv" => IntOrNull(Scalar(c, "SELECT year FROM series WHERE id = $id", ("$id", id))),
            "mv" => IntOrNull(Scalar(c, "SELECT year FROM movies WHERE id = $id", ("$id", id))),
            _ => null,
        };
        return new SearchHit(id, titles, year, exact);
    }

    /// <summary>A series, or null.</summary>
    public SeriesRecord? Series(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT original_language, status, first_aired, last_aired, year, runtime_minutes, homepage, type FROM series WHERE id = $id", ("$id", id));
        using var r = command.ExecuteReader();
        if (!r.Read())
        {
            return null;
        }

        return new SeriesRecord(
            id, r.GetString(0), StringOrNull(r, 1), StringOrNull(r, 2), StringOrNull(r, 3), IntOrNull(r, 4), IntOrNull(r, 5),
            Texts(c, id), ExternalIds(c, id), Genres(c, id), Values(c, id, "network"), Values(c, id, "country"),
            Pairs(c, "SELECT country, rating FROM content_ratings WHERE entity_id = $id", id), Credits(c, id), Tags(c, id),
            Values(c, id, "studio"), TextSafety.SafeUrl(StringOrNull(r, 6)), Trailers(c, id), StringOrNull(r, 7));
    });

    /// <summary>A movie, or null.</summary>
    public MovieRecord? Movie(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT original_language, year, runtime_minutes, homepage FROM movies WHERE id = $id", ("$id", id));
        using var r = command.ExecuteReader();
        if (!r.Read())
        {
            return null;
        }

        var releases = new List<ReleaseRecord>();
        using (var rc = Command(c, "SELECT country, date, type FROM release_dates WHERE movie_id = $id ORDER BY position", ("$id", id)))
        using (var rr = rc.ExecuteReader())
        {
            while (rr.Read())
            {
                releases.Add(new ReleaseRecord(rr.GetString(0), rr.GetString(1), rr.GetString(2)));
            }
        }

        return new MovieRecord(
            id, r.GetString(0), IntOrNull(r, 1), IntOrNull(r, 2), Texts(c, id), ExternalIds(c, id), Genres(c, id),
            Values(c, id, "studio"), Values(c, id, "country"),
            Pairs(c, "SELECT country, rating FROM content_ratings WHERE entity_id = $id", id), releases, Credits(c, id), Tags(c, id),
            TextSafety.SafeUrl(StringOrNull(r, 3)), Trailers(c, id), FiledUnder(c, id));
    });

    /// <summary>Every collection, by id.</summary>
    public IReadOnlyList<CollectionDetails> Collections() => Read(c => !HasCollections(c) ? [] :
        Strings(c, "SELECT id FROM collections WHERE $id = '' ORDER BY id", string.Empty).Select(id => Collection(c, id)).OfType<CollectionDetails>().ToList()) ?? [];

    /// <summary>A collection, or null.</summary>
    public CollectionDetails? Collection(string id) => Read(c => HasCollections(c) ? Collection(c, id) : null);

    /// <summary>The collections a movie, series or collection is directly in, by id.</summary>
    public IReadOnlyList<CollectionDetails> CollectionsOf(string id) => Read(c => !HasCollections(c) ? [] :
        Strings(c, "SELECT DISTINCT collection_id FROM collection_items WHERE item_id = $id ORDER BY collection_id", id)
            .Select(collection => Collection(c, collection)).OfType<CollectionDetails>().ToList()) ?? [];

    /// <summary>Every movie and series in a collection, by id: its titles, when it came out, and its outside ids.</summary>
    public IReadOnlyDictionary<string, CollectedTitle> CollectedTitles() => Read(c =>
    {
        const string Collected = "(SELECT item_id FROM collection_items WHERE item_id IS NOT NULL AND type <> 'collection')";
        var titles = new Dictionary<string, Dictionary<string, string>>(StringComparer.Ordinal);
        var ids = new Dictionary<string, Dictionary<string, string>>(StringComparer.Ordinal);
        void Fill(string sql, Dictionary<string, Dictionary<string, string>> into)
        {
            using var command = Command(c, sql);
            using var r = command.ExecuteReader();
            while (r.Read())
            {
                if (!into.TryGetValue(r.GetString(0), out var values))
                {
                    into[r.GetString(0)] = values = new Dictionary<string, string>(StringComparer.Ordinal);
                }

                values[r.GetString(1)] = r.GetString(2);
            }
        }

        Fill($"SELECT entity_id, lang, value FROM texts WHERE field = 'title' AND entity_id IN {Collected}", titles);
        Fill($"SELECT entity_id, source, value FROM external_ids WHERE entity_id IN {Collected}", ids);
        var released = new Dictionary<string, string>(StringComparer.Ordinal);
        using (var command = Command(c, $"""
            SELECT m.id, coalesce(min(d.date), CAST(m.year AS TEXT)) FROM movies m LEFT JOIN release_dates d ON d.movie_id = m.id WHERE m.id IN {Collected} GROUP BY m.id
            UNION ALL SELECT id, coalesce(first_aired, CAST(year AS TEXT)) FROM series WHERE id IN {Collected}
            """))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                if (StringOrNull(r, 1) is { } date)
                {
                    released[r.GetString(0)] = date;
                }
            }
        }

        return (IReadOnlyDictionary<string, CollectedTitle>)titles.ToDictionary(
            t => t.Key,
            t => new CollectedTitle(new Localized(t.Value), released.GetValueOrDefault(t.Key), ids.GetValueOrDefault(t.Key) ?? []),
            StringComparer.Ordinal);
    }) ?? new Dictionary<string, CollectedTitle>();

    private static CollectionDetails? Collection(SqliteConnection c, string id)
    {
        if (Scalar(c, "SELECT kind FROM collections WHERE id = $id", ("$id", id)) is not { } kind)
        {
            return null;
        }

        var items = new List<CollectionItemRecord>();
        using (var command = Command(c, "SELECT item_id, type, title, released, wikidata, tmdb, imdb, tvdb FROM collection_items WHERE collection_id = $id ORDER BY position", ("$id", id)))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                var ids = new Dictionary<string, string>(StringComparer.Ordinal);
                for (var i = 4; i < r.FieldCount; i++)
                {
                    if (StringOrNull(r, i) is { } value)
                    {
                        ids[r.GetName(i)] = value;
                    }
                }

                items.Add(new CollectionItemRecord(StringOrNull(r, 0), r.GetString(1), TextSafety.Clean(StringOrNull(r, 2)), StringOrNull(r, 3), ids));
            }
        }

        var orders = new Dictionary<string, CollectionOrderRecord>(StringComparer.Ordinal);
        foreach (var key in Strings(c, "SELECT DISTINCT ordering FROM collection_orders WHERE collection_id = $id ORDER BY ordering", id))
        {
            using var names = Command(c, "SELECT lang, value FROM collection_order_names WHERE collection_id = $id AND ordering = $key", ("$id", id), ("$key", key));
            using var nr = names.ExecuteReader();
            var name = new Dictionary<string, string>(StringComparer.Ordinal);
            while (nr.Read())
            {
                name[nr.GetString(0)] = TextSafety.Clean(nr.GetString(1)) ?? string.Empty;
            }

            using var listed = Command(c, "SELECT item FROM collection_orders WHERE collection_id = $id AND ordering = $key ORDER BY position", ("$id", id), ("$key", key));
            using var lr = listed.ExecuteReader();
            var order = new List<string>();
            while (lr.Read())
            {
                order.Add(lr.GetString(0));
            }

            orders[key] = new CollectionOrderRecord(new Localized(name), order);
        }

        return new CollectionDetails(id, kind, Texts(c, id), ExternalIds(c, id), items, orders);
    }

    /// <summary>A person, or null.</summary>
    public PersonRecord? Person(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT birth_date, death_date, birth_place FROM people WHERE id = $id", ("$id", id));
        using var r = command.ExecuteReader();
        return r.Read()
            ? new PersonRecord(id, StringOrNull(r, 0), StringOrNull(r, 1), StringOrNull(r, 2), Texts(c, id), ExternalIds(c, id))
            : null;
    });

    /// <summary>The pictures of a series, movie or person on Wikimedia Commons, best first.</summary>
    /// <param name="id">The entry's id.</param>
    /// <returns>Its pictures, perhaps none.</returns>
    public IReadOnlyList<ImageRecord> Images(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT kind, file, license, author, width, height FROM images WHERE entity_id = $id ORDER BY position", ("$id", id));
        using var r = command.ExecuteReader();
        var list = new List<ImageRecord>();
        while (r.Read())
        {
            list.Add(new ImageRecord(r.GetString(0), r.GetString(1), r.GetString(2), StringOrNull(r, 3), IntOrNull(r, 4), IntOrNull(r, 5)));
        }

        return (IReadOnlyList<ImageRecord>)list;
    }) ?? [];

    /// <summary>A season of a series in an ordering, or null.</summary>
    public SeasonRecord? Season(string seriesId, string ordering, int number) => Read(c =>
    {
        if (Scalar(c, "SELECT number FROM seasons WHERE series_id = $s AND ordering = $o AND number = $n", ("$s", seriesId), ("$o", ordering), ("$n", number)) is null)
        {
            return null;
        }

        var name = SeasonText(c, seriesId, ordering, number, "name");
        var overview = SeasonText(c, seriesId, ordering, number, "overview");
        var count = IntOrNull(Scalar(c, "SELECT count(*) FROM episode_numbers WHERE series_id = $s AND ordering = $o AND season = $n", ("$s", seriesId), ("$o", ordering), ("$n", number))) ?? 0;
        return new SeasonRecord(seriesId, ordering, number, name, overview, count);
    });

    /// <summary>A series' orderings, by key.</summary>
    public IReadOnlyList<OrderingRecord> Orderings(string seriesId) => Read(c =>
    {
        var rows = new List<(string Key, string Type, bool IsDefault, string? Version, string? Replaces, string? Released)>();
        using (var command = Command(c, "SELECT ordering, type, is_default, version, replaces, released FROM orderings WHERE series_id = $s ORDER BY ordering", ("$s", seriesId)))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                rows.Add((r.GetString(0), r.GetString(1), r.GetInt32(2) == 1, StringOrNull(r, 3), StringOrNull(r, 4), StringOrNull(r, 5)));
            }
        }

        return rows.Select(row =>
        {
            var makers = new List<MakerRecord>();
            using (var command = Command(c, "SELECT name, person_id FROM ordering_makers WHERE series_id = $s AND ordering = $o ORDER BY position", ("$s", seriesId), ("$o", row.Key)))
            using (var r = command.ExecuteReader())
            {
                while (r.Read())
                {
                    var person = StringOrNull(r, 1);
                    makers.Add(new MakerRecord(StringOrNull(r, 0), person, person is null ? Database.Localized.Empty : Localized(c, person, "name")));
                }
            }

            return new OrderingRecord(row.Key, row.Type, row.IsDefault, OrderingText(c, seriesId, row.Key, "name"), OrderingText(c, seriesId, row.Key, "description"),
                makers, row.Version, row.Replaces, row.Released);
        }).ToList();
    }) ?? [];

    /// <summary>A series' or movie's editions (by its <c>NitrateDb</c> id), best first.</summary>
    public IReadOnlyList<EditionRecord> Editions(string entityId) => Read(c =>
    {
        var editions = new List<EditionRecord>();
        using (var command = Command(c, "SELECT edition, format, country, regions, released, resolution, hdr, audio_format, audio_channels, discs, runtime_minutes, ordering, rank FROM editions WHERE entity_id = $e ORDER BY rank", ("$e", entityId)))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                editions.Add(new EditionRecord(
                    r.GetString(0), r.GetString(1), StringOrNull(r, 2), List(StringOrNull(r, 3)), StringOrNull(r, 4), StringOrNull(r, 5),
                    List(StringOrNull(r, 6)), StringOrNull(r, 7), StringOrNull(r, 8), IntOrNull(r, 9), IntOrNull(r, 10), StringOrNull(r, 11), r.GetInt32(12),
                    Database.Localized.Empty, Database.Localized.Empty));
            }
        }

        return editions.Select(e => e with { CutName = EditionText(c, entityId, e.Key, "cut_name"), CutDescription = EditionText(c, entityId, e.Key, "cut_description") }).ToList();
    }) ?? [];

    /// <summary>How many episodes an ordering of a series numbers.</summary>
    public int EpisodeCount(string seriesId, string ordering) =>
        IntOrNull(Read(c => Scalar(c, "SELECT count(*) FROM episode_numbers WHERE series_id = $s AND ordering = $o", ("$s", seriesId), ("$o", ordering)))) ?? 0;

    /// <summary>How many episodes each season of an ordering has, by season number (0: specials).</summary>
    public IReadOnlyList<SeasonCount> SeasonCounts(string seriesId, string ordering) => Read(c =>
    {
        using var command = Command(c, "SELECT season, count(*) FROM episode_numbers WHERE series_id = $s AND ordering = $o GROUP BY season ORDER BY season", ("$s", seriesId), ("$o", ordering));
        using var r = command.ExecuteReader();
        var seasons = new List<SeasonCount>();
        while (r.Read())
        {
            seasons.Add(new SeasonCount(r.GetInt32(0), r.GetInt32(1)));
        }

        return seasons;
    }) ?? [];

    /// <summary>The episode at a season and number in an ordering, or null.</summary>
    public EpisodeRecord? EpisodeByNumber(string seriesId, string ordering, int season, int number)
    {
        var id = Read(c => Scalar(c, "SELECT episode_id FROM episode_numbers WHERE series_id = $s AND ordering = $o AND season = $season AND number = $n",
            ("$s", seriesId), ("$o", ordering), ("$season", season), ("$n", number)));
        return id is null ? null : Episode(id, ordering);
    }

    /// <summary>The episode of a series first aired on a date (for daily shows), or null if none or several.</summary>
    public EpisodeRecord? EpisodeByAirDate(string seriesId, DateOnly aired, string ordering)
    {
        var ids = Read(c => Strings(c, "SELECT id FROM episodes WHERE series_id = $id AND aired = '" + aired.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture) + "'", seriesId)) ?? [];
        return ids.Count == 1 ? Episode(ids[0], ordering) : null;
    }

    /// <summary>An episode, numbered in <paramref name="ordering"/> (no number if it isn't in it), or null.</summary>
    public EpisodeRecord? Episode(string id, string ordering) => Read(c =>
    {
        string seriesId;
        string? aired;
        int? runtime;
        string? kind, cutOf;
        using (var command = Command(c, "SELECT series_id, aired, runtime_minutes, kind, cut_of FROM episodes WHERE id = $id", ("$id", id)))
        using (var r = command.ExecuteReader())
        {
            if (!r.Read())
            {
                return null;
            }

            seriesId = r.GetString(0);
            aired = StringOrNull(r, 1);
            runtime = IntOrNull(r, 2);
            kind = StringOrNull(r, 3);
            cutOf = StringOrNull(r, 4);
        }

        int? season = null, number = null;
        using (var command = Command(c, "SELECT season, number FROM episode_numbers WHERE episode_id = $id AND ordering = $o", ("$id", id), ("$o", ordering)))
        using (var r = command.ExecuteReader())
        {
            if (r.Read())
            {
                season = r.GetInt32(0);
                number = r.GetInt32(1);
            }
        }

        SpecialPlacementRecord? placement = null;
        using (var command = Command(c, "SELECT airs_before_season, airs_before_episode, airs_after_season FROM special_placements WHERE episode_id = $id AND ordering = $o", ("$id", id), ("$o", ordering)))
        using (var r = command.ExecuteReader())
        {
            if (r.Read())
            {
                placement = new SpecialPlacementRecord(IntOrNull(r, 0), IntOrNull(r, 1), IntOrNull(r, 2));
            }
        }

        var parts = Strings(c, "SELECT part_id FROM episode_parts WHERE episode_id = $id ORDER BY position", id);
        return new EpisodeRecord(id, seriesId, aired, runtime, Texts(c, id), ExternalIds(c, id), Credits(c, id), season, number, placement, Tags(c, id), kind, parts, cutOf);
    });

    /// <summary>An entry's outside ids by source (<c>imdb</c>, <c>tvdb</c>…), empty if it has none or doesn't exist.</summary>
    public IReadOnlyDictionary<string, string> ExternalIdsOf(string id) => Read(c => ExternalIds(c, id)) ?? new Dictionary<string, string>();

    /// <summary>The seasons an ordering of a series numbers, in order, with how many episodes each has.</summary>
    public IReadOnlyList<(int Season, int Episodes)> Seasons(string seriesId, string ordering) => Read(c =>
    {
        using var command = Command(c, "SELECT season, count(*) FROM episode_numbers WHERE series_id = $s AND ordering = $o GROUP BY season ORDER BY season", ("$s", seriesId), ("$o", ordering));
        using var r = command.ExecuteReader();
        var list = new List<(int, int)>();
        while (r.Read())
        {
            list.Add((r.GetInt32(0), r.GetInt32(1)));
        }

        return list;
    }) ?? [];

    /// <summary>One page of a season's episodes in an ordering, by number: <paramref name="limit"/> of them after the first <paramref name="offset"/>.</summary>
    public IReadOnlyList<EpisodeRecord> EpisodesInSeason(string seriesId, string ordering, int season, int offset, int limit)
    {
        var ids = Read(c =>
        {
            using var command = Command(c, "SELECT episode_id FROM episode_numbers WHERE series_id = $s AND ordering = $o AND season = $season ORDER BY number LIMIT $limit OFFSET $offset",
                ("$s", seriesId), ("$o", ordering), ("$season", season), ("$limit", limit), ("$offset", offset));
            using var r = command.ExecuteReader();
            var list = new List<string>();
            while (r.Read())
            {
                list.Add(r.GetString(0));
            }

            return list;
        }) ?? [];
        return ids.Select(id => Episode(id, ordering)).OfType<EpisodeRecord>().ToList();
    }

    /// <summary>A series' specials (season 0) in <paramref name="ordering"/>, by number.</summary>
    public IReadOnlyList<EpisodeRecord> Specials(string seriesId, string ordering)
    {
        var ids = Read(c =>
        {
            using var command = Command(c, "SELECT episode_id FROM episode_numbers WHERE series_id = $s AND ordering = $o AND season = 0 ORDER BY number", ("$s", seriesId), ("$o", ordering));
            using var r = command.ExecuteReader();
            var list = new List<string>();
            while (r.Read())
            {
                list.Add(r.GetString(0));
            }

            return list;
        }) ?? [];
        return ids.Select(id => Episode(id, ordering)).OfType<EpisodeRecord>().ToList();
    }

    /// <summary>Where each of an entry's values came from, by provenance key (<c>title.en</c>, <c>first_aired</c>). Values without one were added by contributors.</summary>
    public IReadOnlyDictionary<string, ProvenanceRecord> Provenance(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT field, source, ai_generated FROM provenance WHERE entity_id = $id ORDER BY field", ("$id", id));
        using var r = command.ExecuteReader();
        var rows = new Dictionary<string, ProvenanceRecord>(StringComparer.Ordinal);
        while (r.Read())
        {
            rows[r.GetString(0)] = new ProvenanceRecord(r.GetString(1), r.GetInt32(2) != 0);
        }

        return rows;
    }) ?? new Dictionary<string, ProvenanceRecord>();

    /// <summary>An entry's records in sources (a Wikidata item, a Wikipedia article), by source and id.</summary>
    public IReadOnlyList<EntrySourceRecord> EntrySources(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT source, source_id, retrieved FROM entity_sources WHERE entity_id = $id ORDER BY source, source_id", ("$id", id));
        using var r = command.ExecuteReader();
        var rows = new List<EntrySourceRecord>();
        while (r.Read())
        {
            rows.Add(new EntrySourceRecord(r.GetString(0), r.GetString(1), r.GetString(2)));
        }

        return rows;
    }) ?? [];

    /// <summary>The lock on a series or movie marked complete, or null.</summary>
    public LockRecord? Lock(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT locked, reason FROM locks WHERE entity_id = $id", ("$id", id));
        using var r = command.ExecuteReader();
        return r.Read() ? new LockRecord(r.GetString(0), r.GetString(1)) : null;
    });

    /// <summary>An entry's other titles, in order.</summary>
    public IReadOnlyList<AliasRecord> Aliases(string id) => Read(c =>
    {
        using var command = Command(c, "SELECT lang, title FROM aliases WHERE entity_id = $id ORDER BY position", ("$id", id));
        using var r = command.ExecuteReader();
        var rows = new List<AliasRecord>();
        while (r.Read())
        {
            rows.Add(new AliasRecord(r.GetString(0), r.GetString(1)));
        }

        return rows;
    }) ?? [];

    /// <summary>The key of a series' aired ordering (its default one if it has several), or null.</summary>
    public string? AiredOrdering(string seriesId) =>
        Read(c => Scalar(c, "SELECT ordering FROM orderings WHERE series_id = $s AND type = 'aired' ORDER BY is_default DESC, ordering = 'aired' DESC, ordering LIMIT 1", ("$s", seriesId)));

    /// <summary>
    /// How complete a series, movie or person is: the languages of its titles (names) and overviews
    /// (biographies), its genres and credits, and, for a series, how many episodes have a title,
    /// overview and air date and are numbered in the aired ordering. Null if there's no such entry.
    /// </summary>
    public CoverageRecord? Coverage(string id) => Read(c =>
    {
        var kind = id.Length > 3 ? id[..2] : string.Empty;
        var original = kind switch
        {
            "tv" => Scalar(c, "SELECT original_language FROM series WHERE id = $id", ("$id", id)),
            "mv" => Scalar(c, "SELECT original_language FROM movies WHERE id = $id", ("$id", id)),
            "pp" => Scalar(c, "SELECT '' FROM people WHERE id = $id", ("$id", id)),
            _ => null,
        };
        if (original is null)
        {
            return null;
        }

        var person = kind == "pp";
        var titles = Strings(c, "SELECT lang FROM texts WHERE entity_id = $id AND field = '" + (person ? "name" : "title") + "' ORDER BY lang", id);
        var overviews = Strings(c, "SELECT lang FROM texts WHERE entity_id = $id AND field = '" + (person ? "biography" : "overview") + "' ORDER BY lang", id);
        var genres = IntOrNull(Scalar(c, "SELECT count(*) FROM entity_values WHERE entity_id = $id AND kind = 'genre'", ("$id", id))) ?? 0;
        var credits = IntOrNull(Scalar(c, "SELECT count(*) FROM credits WHERE entity_id = $id", ("$id", id))) ?? 0;
        int episodes = 0, withTitle = 0, withOverview = 0, withAired = 0, numbered = 0;
        string? aired = null;
        if (kind == "tv")
        {
            aired = Scalar(c, "SELECT ordering FROM orderings WHERE series_id = $s AND type = 'aired' ORDER BY is_default DESC, ordering = 'aired' DESC, ordering LIMIT 1", ("$s", id));
            using var command = Command(c, EpisodeCountsSql, ("$s", id), ("$o", aired ?? string.Empty));
            using var r = command.ExecuteReader();
            if (r.Read())
            {
                episodes = r.GetInt32(0);
                withTitle = IntOrNull(r, 1) ?? 0;
                withOverview = IntOrNull(r, 2) ?? 0;
                withAired = IntOrNull(r, 3) ?? 0;
                numbered = IntOrNull(r, 4) ?? 0;
            }
        }

        return new CoverageRecord(id, original.Length == 0 ? null : original, titles, overviews, genres, credits, aired, episodes, withTitle, withOverview, withAired, numbered);
    });

    /// <summary>
    /// Each episode of a series: whether it has a title, an overview and an air date, and its season
    /// and number in <paramref name="ordering"/> (none if it isn't in it); numbered ones first, in order.
    /// </summary>
    public IReadOnlyList<EpisodeCoverageRecord> EpisodeCoverage(string seriesId, string? ordering) => Read(c =>
    {
        using var command = Command(c, """
            SELECT e.id, n.season, n.number,
                   EXISTS (SELECT 1 FROM texts t WHERE t.entity_id = e.id AND t.field = 'title'),
                   EXISTS (SELECT 1 FROM texts t WHERE t.entity_id = e.id AND t.field = 'overview'),
                   e.aired IS NOT NULL AND e.aired <> ''
            FROM episodes e
            LEFT JOIN episode_numbers n ON n.episode_id = e.id AND n.series_id = e.series_id AND n.ordering = $o
            WHERE e.series_id = $s
            ORDER BY n.season IS NULL, n.season, n.number, e.aired, e.id
            """, ("$s", seriesId), ("$o", ordering ?? string.Empty));
        using var r = command.ExecuteReader();
        var rows = new List<EpisodeCoverageRecord>();
        while (r.Read())
        {
            rows.Add(new EpisodeCoverageRecord(r.GetString(0), IntOrNull(r, 1), IntOrNull(r, 2), r.GetInt32(3) != 0, r.GetInt32(4) != 0, r.GetInt32(5) != 0));
        }

        return rows;
    }) ?? [];

    /// <summary>The database's <c>meta</c> values (license, credit, schema version, reservation).</summary>
    public IReadOnlyDictionary<string, string> Meta() =>
        Read(c => Pairs(c, "SELECT key, value FROM meta WHERE $id = $id", string.Empty)) ?? new Dictionary<string, string>();

    /// <summary>Opens a database file read-only and returns its schema version, or null if it isn't one.</summary>
    public static int? SchemaVersionOf(string path)
    {
        try
        {
            using var c = Open(path);
            return IntOrNull(Scalar(c, "SELECT value FROM meta WHERE key = 'schema_version'"));
        }
        catch (SqliteException)
        {
            return null;
        }
    }

    /// <summary>Lower case, without accents or punctuation, single spaces: how titles are compared.</summary>
    internal static string Normalize(string text)
    {
        var builder = new StringBuilder(text.Length);
        foreach (var ch in text.Normalize(NormalizationForm.FormD))
        {
            var category = CharUnicodeInfo.GetUnicodeCategory(ch);
            if (category == UnicodeCategory.NonSpacingMark)
            {
                continue;
            }

            builder.Append(char.IsLetterOrDigit(ch) ? char.ToLowerInvariant(ch) : ' ');
        }

        return string.Join(' ', builder.ToString().Split(' ', StringSplitOptions.RemoveEmptyEntries));
    }

    private const string EpisodeCountsSql = """
        SELECT count(*),
               sum(EXISTS (SELECT 1 FROM texts t WHERE t.entity_id = e.id AND t.field = 'title')),
               sum(EXISTS (SELECT 1 FROM texts t WHERE t.entity_id = e.id AND t.field = 'overview')),
               sum(e.aired IS NOT NULL AND e.aired <> ''),
               sum(EXISTS (SELECT 1 FROM episode_numbers n WHERE n.episode_id = e.id AND n.series_id = e.series_id AND n.ordering = $o))
        FROM episodes e
        WHERE e.series_id = $s
        """;

    private static string? TableFor(string id) => id.Length > 3 ? id[..3] switch
    {
        "tv-" => "series",
        "mv-" => "movies",
        "pp-" => "people",
        "ep-" => "episodes",
        "co-" => "collections",
        _ => null,
    } : null;

    private static SqliteConnection Open(string path)
    {
        var connection = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Mode = SqliteOpenMode.ReadOnly, Pooling = false }.ToString());
        connection.Open();
        return connection;
    }

    private T? Read<T>(Func<SqliteConnection, T?> read)
    {
        if (!Exists)
        {
            return default;
        }

        using var connection = Open(_path);
        return read(connection);
    }

    private static SqliteCommand Command(SqliteConnection c, string sql, params (string Name, object Value)[] args)
    {
        var command = c.CreateCommand();
        command.CommandText = sql;
        foreach (var (name, value) in args)
        {
            command.Parameters.AddWithValue(name, value);
        }

        return command;
    }

    private static string? Scalar(SqliteConnection c, string sql, params (string Name, object Value)[] args)
    {
        using var command = Command(c, sql, args);
        return command.ExecuteScalar() switch
        {
            null or DBNull => null,
            var value => Convert.ToString(value, CultureInfo.InvariantCulture),
        };
    }

    /// <summary>The entry's trailers as addresses, from the site ids the database holds.</summary>
    private static List<string> Trailers(SqliteConnection c, string id) =>
        Strings(c, "SELECT key FROM trailers WHERE entity_id = $id AND site = 'youtube' ORDER BY position", id)
            .Select(TextSafety.YouTubeUrl).OfType<string>().ToList();

    /// <summary>
    /// The collection to file a movie under in Jellyfin, which knows only one: a film series before a
    /// franchise, one TMDB has before one it doesn't, and never a list (a studio's films, a poll).
    /// </summary>
    private static CollectionRecord? FiledUnder(SqliteConnection c, string movie)
    {
        if (!HasCollections(c))
        {
            return null;
        }

        var id = Strings(
            c,
            """
            SELECT c.id FROM collection_items i JOIN collections c ON c.id = i.collection_id
            LEFT JOIN external_ids e ON e.entity_id = c.id AND e.source = 'tmdb'
            WHERE i.item_id = $id AND c.kind IN ('series', 'franchise')
            ORDER BY c.kind = 'series' DESC, e.value IS NOT NULL DESC, c.id LIMIT 1
            """,
            movie).FirstOrDefault();
        return id is not null && Texts(c, id).GetValueOrDefault("name") is { } name
            ? new CollectionRecord(id, name, ExternalIds(c, id).GetValueOrDefault("tmdb"))
            : null;
    }

    /// <summary>
    /// Whether the database has collections as records of their own (schema 13). One from before stays in
    /// use after a plugin update until the next is downloaded, and everything else in it still reads.
    /// </summary>
    private static bool HasCollections(SqliteConnection c) =>
        Scalar(c, "SELECT 1 FROM sqlite_master WHERE name = 'collection_items'") is not null;

    private static List<string> Strings(SqliteConnection c, string sql, string id)
    {
        using var command = Command(c, sql, ("$id", id));
        using var r = command.ExecuteReader();
        var list = new List<string>();
        while (r.Read())
        {
            list.Add(r.GetString(0));
        }

        return list;
    }

    private static Dictionary<string, string> Pairs(SqliteConnection c, string sql, string id)
    {
        using var command = Command(c, sql, ("$id", id));
        using var r = command.ExecuteReader();
        var pairs = new Dictionary<string, string>(StringComparer.Ordinal);
        while (r.Read())
        {
            pairs[r.GetString(0)] = r.GetString(1);
        }

        return pairs;
    }

    private static Dictionary<string, Localized> Texts(SqliteConnection c, string id)
    {
        using var command = Command(c, "SELECT field, lang, value FROM texts WHERE entity_id = $id", ("$id", id));
        using var r = command.ExecuteReader();
        var fields = new Dictionary<string, Dictionary<string, string>>(StringComparer.Ordinal);
        while (r.Read())
        {
            var field = r.GetString(0);
            if (!fields.TryGetValue(field, out var byLanguage))
            {
                fields[field] = byLanguage = new Dictionary<string, string>(StringComparer.Ordinal);
            }

            byLanguage[r.GetString(1)] = r.GetString(2);
        }

        return fields.ToDictionary(f => f.Key, f => new Localized(f.Value), StringComparer.Ordinal);
    }

    private static Localized Localized(SqliteConnection c, string id, string field) =>
        new(Pairs(c, "SELECT lang, value FROM texts WHERE entity_id = $id AND field = '" + field + "'", id));

    private static Localized SeasonText(SqliteConnection c, string seriesId, string ordering, int number, string field)
    {
        using var command = Command(c, "SELECT lang, value FROM season_texts WHERE series_id = $s AND ordering = $o AND number = $n AND field = $f",
            ("$s", seriesId), ("$o", ordering), ("$n", number), ("$f", field));
        using var r = command.ExecuteReader();
        var byLanguage = new Dictionary<string, string>(StringComparer.Ordinal);
        while (r.Read())
        {
            byLanguage[r.GetString(0)] = r.GetString(1);
        }

        return new Localized(byLanguage);
    }

    private static Localized OrderingText(SqliteConnection c, string seriesId, string ordering, string field)
    {
        using var command = Command(c, "SELECT lang, value FROM ordering_texts WHERE series_id = $s AND ordering = $o AND field = $f",
            ("$s", seriesId), ("$o", ordering), ("$f", field));
        using var r = command.ExecuteReader();
        var byLanguage = new Dictionary<string, string>(StringComparer.Ordinal);
        while (r.Read())
        {
            byLanguage[r.GetString(0)] = r.GetString(1);
        }

        return new Localized(byLanguage);
    }

    private static Localized EditionText(SqliteConnection c, string entityId, string edition, string field)
    {
        using var command = Command(c, "SELECT lang, value FROM edition_texts WHERE entity_id = $e AND edition = $k AND field = $f",
            ("$e", entityId), ("$k", edition), ("$f", field));
        using var r = command.ExecuteReader();
        var byLanguage = new Dictionary<string, string>(StringComparer.Ordinal);
        while (r.Read())
        {
            byLanguage[r.GetString(0)] = r.GetString(1);
        }

        return new Localized(byLanguage);
    }

    private static IReadOnlyList<string> List(string? commaSeparated) =>
        string.IsNullOrEmpty(commaSeparated) ? [] : commaSeparated.Split(',');

    private static Dictionary<string, string> ExternalIds(SqliteConnection c, string id) =>
        Pairs(c, "SELECT source, value FROM external_ids WHERE entity_id = $id", id);

    private static List<string> Values(SqliteConnection c, string id, string kind) =>
        Strings(c, "SELECT value FROM entity_values WHERE entity_id = $id AND kind = '" + kind + "' ORDER BY position", id);

    private static List<Localized> Genres(SqliteConnection c, string id) =>
        Values(c, id, "genre").Select(g => Localized(c, g, "name")).Where(l => l.All.Count > 0).ToList();

    private static List<TagRecord> Tags(SqliteConnection c, string id)
    {
        var rows = new List<(string Tag, string Category, string? Source, bool Ai)>();
        using (var command = Command(c, "SELECT t.tag, g.category, t.source, t.ai_generated FROM entity_tags t JOIN tags g ON g.id = t.tag WHERE t.entity_id = $id ORDER BY t.position", ("$id", id)))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                rows.Add((r.GetString(0), r.GetString(1), StringOrNull(r, 2), r.GetInt32(3) != 0));
            }
        }

        return rows.Select(row => new TagRecord(row.Tag, row.Category, TagName(c, row.Tag), row.Source, row.Ai)).ToList();
    }

    private static Localized TagName(SqliteConnection c, string tag)
    {
        using var command = Command(c, "SELECT lang, value FROM tag_texts WHERE tag = $t AND field = 'name'", ("$t", tag));
        using var r = command.ExecuteReader();
        var byLanguage = new Dictionary<string, string>(StringComparer.Ordinal);
        while (r.Read())
        {
            byLanguage[r.GetString(0)] = r.GetString(1);
        }

        return new Localized(byLanguage);
    }

    private static List<CreditRecord> Credits(SqliteConnection c, string id)
    {
        var rows = new List<(string Person, string Role, string? Character)>();
        using (var command = Command(c, "SELECT person_id, role, character FROM credits WHERE entity_id = $id ORDER BY position", ("$id", id)))
        using (var r = command.ExecuteReader())
        {
            while (r.Read())
            {
                rows.Add((r.GetString(0), r.GetString(1), StringOrNull(r, 2)));
            }
        }

        return rows.Select(row => new CreditRecord(row.Person, row.Role, row.Character, Localized(c, row.Person, "name"), ExternalIds(c, row.Person))).ToList();
    }

    private static string? StringOrNull(SqliteDataReader r, int i) => r.IsDBNull(i) ? null : r.GetString(i);

    private static int? IntOrNull(SqliteDataReader r, int i) => r.IsDBNull(i) ? null : r.GetInt32(i);

    private static int? IntOrNull(string? value) => int.TryParse(value, NumberStyles.Integer, CultureInfo.InvariantCulture, out var n) ? n : null;

    [GeneratedRegex(@"[\p{L}\p{N}]+")]
    private static partial Regex Word();
}

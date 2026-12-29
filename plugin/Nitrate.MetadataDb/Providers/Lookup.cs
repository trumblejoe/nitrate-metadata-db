using System.Globalization;
using Jellyfin.Data.Enums;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>Finding entries for Jellyfin's items, and turning what's found into Jellyfin's fields.</summary>
internal static class Lookup
{
    /// <summary>
    /// The tag names to give an item, in <paramref name="lang"/> where the tag has it, following the
    /// plugin's settings (<paramref name="config"/>, or the current configuration).
    /// </summary>
    internal static string[] Tags(IEnumerable<TagRecord> tags, string? lang, PluginConfiguration? config = null)
    {
        config ??= Plugin.Instance?.Configuration ?? new PluginConfiguration();
        if (!config.AddTags)
        {
            return [];
        }

        return tags
            .Where(t => config.AddContentNotes || t.Category != "content_note")
            .Where(t => config.AddAiTags || !t.AiGenerated)
            .Select(t => t.Name.Text(lang, null))
            .OfType<string>()
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .ToArray();
    }

    /// <summary>
    /// The overview to give a series or movie, following the plugin's Overview text setting
    /// (<paramref name="config"/>, or the current configuration): its premise, else its encyclopedic
    /// overview (<see cref="Description"/>); or its premise only; or nothing, so that the library's next
    /// provider fills it. Always in the reader's language (<paramref name="lang"/>), else English.
    /// </summary>
    internal static string? Overview(Entry entry, string? lang, string? original, PluginConfiguration? config = null)
    {
        config ??= Plugin.Instance?.Configuration ?? new PluginConfiguration();
        return config.OverviewText switch
        {
            OverviewTexts.None => null,
            OverviewTexts.PremiseOnly => entry.Text("premise").Prose(lang),
            _ => Description(entry, lang, original),
        };
    }

    /// <summary>
    /// What an Identify result says about a title, whatever the setting: its premise, else its
    /// encyclopedic overview, in the reader's language; else the same in English; else nothing.
    /// </summary>
    internal static string? Description(Entry entry, string? lang, string? original) =>
        entry.Text("premise").In(lang)?.Text ?? entry.Text("overview").In(lang)?.Text
            ?? entry.Text("premise").In("en")?.Text ?? entry.Text("overview").In("en")?.Text;

    /// <summary>
    /// Text safe to hand to Jellyfin (<see cref="TextSafety"/>). Localized text is cleaned as it is
    /// read; this is for the plain strings: characters, networks, studios, places.
    /// </summary>
    internal static string? Safe(string? text) => TextSafety.Clean(text);

    /// <inheritdoc cref="Safe(string?)"/>
    internal static string[] Safe(IEnumerable<string> texts) => TextSafety.Clean(texts);

    /// <summary>Trailer addresses as Jellyfin's remote trailers (already checked when read from the database).</summary>
    internal static MediaUrl[] Trailers(IReadOnlyList<string>? urls) =>
        (urls ?? []).Select(u => new MediaUrl { Url = u, Name = "Trailer" }).ToArray();

    /// <summary>Jellyfin's provider id keys for the database's external id sources.</summary>
    internal static readonly IReadOnlyDictionary<string, string> JellyfinKeys = new Dictionary<string, string>(StringComparer.Ordinal)
    {
        ["tvdb"] = nameof(MetadataProvider.Tvdb),
        ["tmdb"] = nameof(MetadataProvider.Tmdb),
        ["imdb"] = nameof(MetadataProvider.Imdb),
        ["tvmaze"] = nameof(MetadataProvider.TvMaze),
        ["anidb"] = "AniDB",
        ["wikidata"] = "Wikidata",
    };

    /// <summary>
    /// The order an item's ids are listed in for each kind (<c>tv</c>, <c>mv</c>, <c>pp</c>,
    /// <c>ep</c>), the most dependable source for that kind first: in conflict notes and in Identify's
    /// candidates. Matching itself never picks one id over another: they must all agree.
    /// </summary>
    internal static IReadOnlyList<string> SourceOrder(string kind) => kind switch
    {
        "mv" => ["imdb", "tmdb", "wikidata", "tvdb", "anidb"],
        "pp" => ["imdb", "tmdb", "wikidata", "tvdb"],
        _ => ["tvdb", "tvmaze", "imdb", "tmdb", "anidb", "wikidata"],
    };

    /// <summary>
    /// The entry of one kind (<c>tv</c>, <c>mv</c>, <c>pp</c>) that an item's provider ids point to:
    /// its own <c>NitrateDb</c> id, else the one entry every external id the database knows points to.
    /// Ids pointing to different entries match nothing (<see cref="IdMatch.Conflict"/>).
    /// </summary>
    internal static IdMatch Match(MetadataDatabase db, string kind, IReadOnlyDictionary<string, string>? providerIds)
    {
        if (providerIds is null)
        {
            return new IdMatch(null, []);
        }

        if (Get(providerIds, Names.ProviderIdKey) is { } own && own.StartsWith(kind + "-", StringComparison.Ordinal) && db.Contains(own))
        {
            return new IdMatch(own, []);
        }

        var pointers = SourceOrder(kind)
            .Select(source => Get(providerIds, JellyfinKeys[source]) is { } value ? new IdPointer(JellyfinKeys[source], value, db.FindByExternalId(kind, source, value)) : null)
            .OfType<IdPointer>()
            .ToList();
        var match = new IdMatch(null, pointers);
        return match.Entries.Count == 1 ? match with { Id = match.Entries[0] } : match;
    }

    /// <summary>The entry an item's provider ids point to (<see cref="Match"/>), or null.</summary>
    internal static string? ById(MetadataDatabase db, string kind, IHasProviderIds item) => Match(db, kind, item.ProviderIds).Id;

    /// <inheritdoc cref="ById(MetadataDatabase, string, IHasProviderIds)"/>
    internal static string? ById(MetadataDatabase db, string kind, IReadOnlyDictionary<string, string>? providerIds) => Match(db, kind, providerIds).Id;

    /// <summary>
    /// The entries Identify offers for an item: the one its ids point to; or, when they disagree,
    /// every entry they point to and then the title's hits; else the title's hits.
    /// </summary>
    internal static List<string> Candidates(MetadataDatabase db, string kind, ItemLookupInfo info)
    {
        var match = Match(db, kind, info.ProviderIds);
        if (match.Id is { } id)
        {
            return [id];
        }

        var byTitle = db.Search(kind, info.Name ?? string.Empty, kind == "pp" ? null : info.Year).Select(h => h.Id);
        return match.Entries.Concat(byTitle).Distinct(StringComparer.Ordinal).ToList();
    }

    /// <summary>
    /// An item's entry by id, else by a title search confident enough to use without asking: the best
    /// hit has exactly the item's title, and its year is within one of the item's (when both are known).
    /// Ids that point to different entries match nothing, not even by title: the item is noted
    /// (<paramref name="notes"/>) for an admin to choose in Identify.
    /// </summary>
    internal static string? Resolve(MetadataDatabase db, string kind, ItemLookupInfo info, out bool byId, IdNotes? notes = null)
    {
        byId = true;
        var match = Match(db, kind, info.ProviderIds);
        if (match.Conflict)
        {
            notes?.Add("conflict", kind, info.Name ?? string.Empty, info.Year, info.Path, null, match.Pointers);
            return null;
        }

        notes?.Clear(kind, info.Name ?? string.Empty, info.Year, info.Path, "conflict");
        if (match.Id is { } id)
        {
            return id;
        }

        byId = false;
        if (string.IsNullOrWhiteSpace(info.Name))
        {
            return null;
        }

        var best = db.Search(kind, info.Name, info.Year, limit: 1).FirstOrDefault();
        return best is not null && best.ExactTitle && (info.Year is null || best.Year is null || Math.Abs(best.Year.Value - info.Year.Value) <= 1)
            ? best.Id
            : null;
    }

    /// <summary>An id by its key, whatever its case, or null.</summary>
    internal static string? Get(IReadOnlyDictionary<string, string>? providerIds, string key) =>
        providerIds?.FirstOrDefault(p => string.Equals(p.Key, key, StringComparison.OrdinalIgnoreCase)).Value is { Length: > 0 } v ? v.Trim() : null;

    /// <summary>The type of ordering Jellyfin's display order asks for (unknown ones read as aired).</summary>
    internal static string Ordering(string? displayOrder) => displayOrder?.Trim().ToLowerInvariant() switch
    {
        "dvd" => "dvd",
        "absolute" => "absolute",
        "digital" => "digital",
        "tv" => "tv",
        "alternate" => "alternate",
        "regional" => "regional",
        _ => "aired",
    };

    /// <summary>
    /// The ordering to use for a series: the one chosen for it in Jellyfin's metadata editor
    /// (<see cref="Names.OrderingKey"/>), else the default of the type its episode order setting asks
    /// for, else the aired ordering.
    /// </summary>
    internal static string OrderingFor(MetadataDatabase db, string seriesId, string? displayOrder, IReadOnlyDictionary<string, string>? seriesProviderIds)
    {
        var orderings = db.Orderings(seriesId);
        var chosen = seriesProviderIds?.FirstOrDefault(p => string.Equals(p.Key, Names.OrderingKey, StringComparison.OrdinalIgnoreCase)).Value?.Trim();
        if (!string.IsNullOrEmpty(chosen) && orderings.Any(o => o.Key == chosen))
        {
            return chosen;
        }

        var type = Ordering(displayOrder);
        return orderings.FirstOrDefault(o => o.Type == type && o.IsDefault)?.Key
            ?? orderings.FirstOrDefault(o => o.Type == "aired")?.Key
            ?? "aired";
    }

    /// <summary>
    /// Sets the item's provider ids: its own, and every external id the database has for it that the
    /// item doesn't have yet (<paramref name="existing"/>: the ids it came with). An id the item already
    /// has differently is left as it is, never replaced (another provider or an admin set it), and
    /// noted (<paramref name="notes"/>) with the entry the item's own value points to, if any.
    /// </summary>
    internal static void SetIds(
        IHasProviderIds item,
        string id,
        IReadOnlyDictionary<string, string> externalIds,
        ItemLookupInfo? existing = null,
        MetadataDatabase? db = null,
        IdNotes? notes = null)
    {
        item.ProviderIds[Names.ProviderIdKey] = id;
        var kept = new List<IdPointer>();
        var ours = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        foreach (var (source, value) in externalIds)
        {
            if (!JellyfinKeys.TryGetValue(source, out var key))
            {
                continue;
            }

            if (Get(existing?.ProviderIds, key) is { } theirs && !string.Equals(theirs, value.Trim(), StringComparison.OrdinalIgnoreCase))
            {
                kept.Add(new IdPointer(key, theirs, db?.FindByExternalId(KindOf(id), source, theirs)));
                ours[key] = value;
                continue;
            }

            item.ProviderIds[key] = value;
        }

        if (notes is null || existing is null)
        {
            return;
        }

        if (kept.Count > 0)
        {
            notes.Add("differs", KindOf(id), existing.Name ?? string.Empty, existing.Year, existing.Path, id, kept, ours);
        }
        else
        {
            notes.Clear(KindOf(id), existing.Name ?? string.Empty, existing.Year, existing.Path, "differs");
        }
    }

    /// <summary>The kind of an entry (<c>tv</c>, <c>mv</c>, <c>pp</c>, <c>ep</c>) from its id.</summary>
    internal static string KindOf(string id) => id.Length > 2 ? id[..2] : id;

    /// <summary>Provider ids for a search result.</summary>
    internal static Dictionary<string, string> Ids(string id, IReadOnlyDictionary<string, string> externalIds)
    {
        var ids = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase) { [Names.ProviderIdKey] = id };
        foreach (var (source, value) in externalIds)
        {
            if (JellyfinKeys.TryGetValue(source, out var key))
            {
                ids[key] = value;
            }
        }

        return ids;
    }

    /// <summary>A full ISO date as a UTC date and time, or null (partial dates like <c>1956</c> give null).</summary>
    internal static DateTime? Date(string? value) =>
        DateTime.TryParseExact(value, "yyyy-MM-dd", CultureInfo.InvariantCulture, DateTimeStyles.AdjustToUniversal | DateTimeStyles.AssumeUniversal, out var date)
            ? date
            : null;

    /// <summary>Minutes as Jellyfin's ticks.</summary>
    internal static long? Ticks(int? minutes) => minutes is { } m ? TimeSpan.FromMinutes(m).Ticks : null;

    /// <summary>The content rating for the library's country, else the United States', else none.</summary>
    /// <summary>
    /// The rating for the library's country, else the US one, as Jellyfin reads it: a US rating as it
    /// is ("PG-13"), any other with its country ("DE-16"), so Jellyfin looks it up in that country's table.
    /// </summary>
    internal static string? Rating(IReadOnlyDictionary<string, string> ratings, string? country)
    {
        var code = country?.ToUpperInvariant();
        if (code is null || !ratings.TryGetValue(code, out var rating))
        {
            code = "US";
            rating = ratings.GetValueOrDefault(code);
        }

        return rating is null ? null : code == "US" ? rating : code + "-" + rating;
    }

    /// <summary>Country codes as English country names, which is how Jellyfin stores production locations.</summary>
    internal static string[] Countries(IEnumerable<string> codes) => codes.Select(code =>
    {
        try
        {
            return new RegionInfo(code).EnglishName;
        }
        catch (ArgumentException)
        {
            return code;
        }
    }).ToArray();

    /// <summary>Adds the credits to a result as Jellyfin's people, in billing order.</summary>
    internal static void AddPeople<T>(MetadataResult<T> result, IEnumerable<CreditRecord> credits, string? language)
    {
        var order = 0;
        foreach (var credit in credits)
        {
            if (credit.PersonName.Text(language, null) is not { } name)
            {
                continue;
            }

            var kind = Kind(credit.Role);
            result.AddPerson(new PersonInfo
            {
                Name = name,
                Type = kind,
                Role = kind is PersonKind.Actor or PersonKind.GuestStar ? Safe(credit.Character) ?? string.Empty : string.Empty,
                SortOrder = order++,
                ProviderIds = Ids(credit.PersonId, credit.PersonExternalIds),
            });
        }
    }

    /// <summary>Jellyfin's kind of person for a role.</summary>
    internal static PersonKind Kind(string role) => role switch
    {
        "actor" => PersonKind.Actor,
        "guest_star" => PersonKind.GuestStar,
        "director" => PersonKind.Director,
        "writer" => PersonKind.Writer,
        "producer" => PersonKind.Producer,
        "creator" => PersonKind.Creator,
        "composer" => PersonKind.Composer,
        "editor" => PersonKind.Editor,
        _ => PersonKind.Unknown,
    };

    /// <summary>Search results are text only for now: the database has no artwork yet.</summary>
    internal static Task<HttpResponseMessage> NoImage() => Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.NotFound));

    /// <summary>A search result for an entry.</summary>
    internal static RemoteSearchResult Result(string id, Localized titles, string? original, int? year, string? overview, IReadOnlyDictionary<string, string> externalIds, string? language) => new()
    {
        Name = titles.Text(language, original),
        ProductionYear = year,
        Overview = overview,
        ProviderIds = Ids(id, externalIds),
        SearchProviderName = Names.Provider,
    };
}

/// <summary>
/// What an item's provider ids say: <see cref="Id"/> is the entry they point to, when its own
/// <c>NitrateDb</c> id names one or every id the database knows points to the same one;
/// <see cref="Pointers"/> lists each id and the entry it points to (none when the item's own id decided).
/// </summary>
internal sealed record IdMatch(string? Id, IReadOnlyList<IdPointer> Pointers)
{
    /// <summary>Gets the different entries the ids point to.</summary>
    public IReadOnlyList<string> Entries => Pointers.Select(p => p.Entry).OfType<string>().Distinct(StringComparer.Ordinal).ToList();

    /// <summary>Gets a value indicating whether the ids point to more than one entry.</summary>
    public bool Conflict => Id is null && Entries.Count > 1;
}

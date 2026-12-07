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
    /// The entry of one kind (<c>tv</c>, <c>mv</c>, <c>pp</c>) that an item's provider ids point to:
    /// its own <c>NitrateDb</c> id, else any external id the database knows.
    /// </summary>
    internal static string? ById(MetadataDatabase db, string kind, IHasProviderIds item) => ById(db, kind, item.ProviderIds);

    /// <inheritdoc cref="ById(MetadataDatabase, string, IHasProviderIds)"/>
    internal static string? ById(MetadataDatabase db, string kind, IReadOnlyDictionary<string, string>? providerIds)
    {
        if (providerIds is null)
        {
            return null;
        }

        string? Get(string key) => providerIds.FirstOrDefault(p => string.Equals(p.Key, key, StringComparison.OrdinalIgnoreCase)).Value is { Length: > 0 } v ? v.Trim() : null;

        if (Get(Names.ProviderIdKey) is { } own && own.StartsWith(kind + "-", StringComparison.Ordinal) && db.Contains(own))
        {
            return own;
        }

        foreach (var (source, key) in JellyfinKeys)
        {
            if (Get(key) is { } value && db.FindByExternalId(kind, source, value) is { } found)
            {
                return found;
            }
        }

        return null;
    }

    /// <summary>
    /// An item's entry by id, else by a title search confident enough to use without asking: the best
    /// hit has exactly the item's title, and its year is within one of the item's (when both are known).
    /// </summary>
    internal static string? Resolve(MetadataDatabase db, string kind, ItemLookupInfo info, out bool byId)
    {
        byId = true;
        if (ById(db, kind, info) is { } id)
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

    /// <summary>Sets the item's provider ids: its own and every external id the database has for it.</summary>
    internal static void SetIds(IHasProviderIds item, string id, IReadOnlyDictionary<string, string> externalIds)
    {
        item.ProviderIds[Names.ProviderIdKey] = id;
        foreach (var (source, value) in externalIds)
        {
            if (JellyfinKeys.TryGetValue(source, out var key))
            {
                item.ProviderIds[key] = value;
            }
        }
    }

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
    internal static string? Rating(IReadOnlyDictionary<string, string> ratings, string? country) =>
        (country is not null && ratings.TryGetValue(country.ToUpperInvariant(), out var r)) ? r : ratings.GetValueOrDefault("US");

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

using Jellyfin.Data.Enums;
using Jellyfin.Database.Implementations.Entities;
using MediaBrowser.Controller.Configuration;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Library;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;

namespace Nitrate.MetadataDb.Api;

/// <summary>
/// A series, movie or person in this server's libraries, as search and the entry view show it:
/// <see cref="Matched"/> when it carries the entry's <c>NitrateDb</c> id, else <see cref="LinkedBy"/>
/// names the outside id (<c>Imdb</c>, <c>Tvdb</c>…) it shares with the entry, or <c>title</c>.
/// </summary>
public sealed record LibraryLink(Guid ItemId, string Name, int? Year, string Kind, bool Matched, string? LinkedBy, string? NitrateDbId);

/// <summary>
/// The library questions the plugin's pages ask, only ever about what the signed-in user may see.
/// Virtual so tests can answer from a list.
/// </summary>
public class LibraryItems
{
    private readonly ILibraryManager? _library;
    private readonly IServerConfigurationManager? _config;

    /// <summary>Initializes a new instance of the <see cref="LibraryItems"/> class.</summary>
    public LibraryItems(ILibraryManager library, IServerConfigurationManager config)
    {
        _library = library;
        _config = config;
    }

    /// <summary>Initializes a new instance of the <see cref="LibraryItems"/> class for tests.</summary>
    protected LibraryItems()
    {
    }

    /// <summary>Gets the server's metadata language (Dashboard, General), else null.</summary>
    public virtual string? ServerLanguage => _config?.Configuration.PreferredMetadataLanguage;

    /// <summary>The series, movies or people (<paramref name="kind"/> <c>tv</c>, <c>mv</c>, <c>pp</c>) with any of these provider ids.</summary>
    public virtual IReadOnlyList<BaseItem> WithAnyId(User user, string kind, IReadOnlyDictionary<string, string> providerIds, int limit = 10) =>
        providerIds.Count == 0 || _library is null ? [] : _library.GetItemList(new InternalItemsQuery(user)
        {
            IncludeItemTypes = [TypeOf(kind)],
            Recursive = true,
            HasAnyProviderId = providerIds.ToDictionary(p => p.Key, p => p.Value),
            Limit = limit,
        });

    /// <summary>The series, movies and people of these kinds whose names match <paramref name="term"/>.</summary>
    public virtual IReadOnlyList<BaseItem> Search(User user, IReadOnlyList<string> kinds, string term, int limit) =>
        _library is null || kinds.Count == 0 ? [] : _library.GetItemList(new InternalItemsQuery(user)
        {
            IncludeItemTypes = kinds.Select(TypeOf).ToArray(),
            Recursive = true,
            SearchTerm = term,
            Limit = limit,
        });

    /// <summary>A library item by its id, if the user may see it.</summary>
    public virtual BaseItem? ItemById(User user, Guid id) =>
        _library?.GetItemById(id) is { } item && item.IsVisible(user) ? item : null;

    /// <summary>What a refresh would hand the providers for an item (its name, year, ids, library language), or null for kinds the plugin doesn't fill.</summary>
    public virtual MediaBrowser.Controller.Providers.ItemLookupInfo? LookupOf(BaseItem item) => item switch
    {
        MediaBrowser.Controller.Entities.TV.Series s => s.GetLookupInfo(),
        MediaBrowser.Controller.Entities.TV.Season s => s.GetLookupInfo(),
        MediaBrowser.Controller.Entities.TV.Episode e => e.GetLookupInfo(),
        MediaBrowser.Controller.Entities.Movies.Movie m => m.GetLookupInfo(),
        Person p => p.GetLookupInfo(),
        _ => null,
    };

    /// <summary>The metadata language of the library an item is in (else the server's).</summary>
    public virtual string? LanguageOf(BaseItem item) => item.GetPreferredMetadataLanguage();

    /// <summary>The kind of entry an item would be: <c>tv</c>, <c>mv</c>, <c>pp</c>, or null.</summary>
    public static string? KindOf(BaseItem item) => item switch
    {
        MediaBrowser.Controller.Entities.TV.Series => "tv",
        MediaBrowser.Controller.Entities.Movies.Movie => "mv",
        Person => "pp",
        _ => null,
    };

    /// <summary>
    /// The library items that are an entry: those carrying its <c>NitrateDb</c> id, or any outside id it has.
    /// </summary>
    public IReadOnlyList<LibraryLink> LinksTo(User user, MetadataDatabase db, string entryId)
    {
        var ids = EntryIds(db, entryId);
        return WithAnyId(user, Lookup.KindOf(entryId), ids).Select(item => Link(item, entryId, ids)).ToList();
    }

    /// <summary>An entry's provider ids as Jellyfin keys them, its own <c>NitrateDb</c> id among them.</summary>
    public static Dictionary<string, string> EntryIds(MetadataDatabase db, string entryId)
    {
        var ids = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase) { [Names.ProviderIdKey] = entryId };
        foreach (var (source, value) in db.ExternalIdsOf(entryId))
        {
            if (Lookup.JellyfinKeys.TryGetValue(source, out var key))
            {
                ids[key] = value;
            }
        }

        return ids;
    }

    /// <summary>How an item is tied to an entry, given the entry's provider ids (its own among them).</summary>
    public static LibraryLink Link(BaseItem item, string? entryId, IReadOnlyDictionary<string, string>? entryIds)
    {
        var own = item.ProviderIds.FirstOrDefault(p => string.Equals(p.Key, Names.ProviderIdKey, StringComparison.OrdinalIgnoreCase)).Value?.Trim();
        var matched = entryId is not null && string.Equals(own, entryId, StringComparison.Ordinal);
        var by = matched ? Names.ProviderIdKey
            : entryIds?.Where(e => !string.Equals(e.Key, Names.ProviderIdKey, StringComparison.OrdinalIgnoreCase))
                .FirstOrDefault(e => item.ProviderIds.Any(p => string.Equals(p.Key, e.Key, StringComparison.OrdinalIgnoreCase) && string.Equals(p.Value?.Trim(), e.Value, StringComparison.OrdinalIgnoreCase))).Key;
        return new LibraryLink(item.Id, item.Name ?? string.Empty, item.ProductionYear, KindOf(item) ?? string.Empty, matched, by, string.IsNullOrEmpty(own) ? null : own);
    }

    private static BaseItemKind TypeOf(string kind) => kind switch
    {
        "tv" => BaseItemKind.Series,
        "mv" => BaseItemKind.Movie,
        _ => BaseItemKind.Person,
    };
}

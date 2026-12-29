using MediaBrowser.Controller.BaseItemManager;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Library;
using MediaBrowser.Controller.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>
/// Takes away the outside ids an episode has from another episode of its series: those it was given
/// under another episode order, before the series was set to a version cut differently, or by a
/// provider that knows only the broadcast numbering. Jellyfin only adds and replaces ids as it merges
/// what providers find, so an id the new episode has nothing for would otherwise stay for good.
/// Everything here works on the item's own ids, which are also the ones Jellyfin looks it up by.
/// </summary>
internal static class EpisodeIds
{
    /// <summary>
    /// Before a refresh that replaces everything: when the item is about to become another episode of its
    /// series, every id it has is the old episode's, known to the database or not. Taken away here, no
    /// provider looks the item up by them.
    /// </summary>
    internal static bool BeforeReplacing(MetadataDatabase db, EpisodeInfo info)
    {
        var episodes = EpisodeProvider.Find(db, info);
        if (episodes.Count == 0)
        {
            return false;
        }

        var becomesAnother = Lookup.Get(info.ProviderIds, Names.ProviderIdKey) is { } own
            && own != episodes[0].Id
            && db.SeriesOf(own) == episodes[0].SeriesId;
        return Remove(info.ProviderIds, (source, value) => becomesAnother
            ? !Same(episodes[0].ExternalIds.GetValueOrDefault(source), value)
            : IsAnothers(db, episodes, source, value));
    }

    /// <summary>
    /// After a refresh: what a provider that numbers the series differently has just put (back) on the
    /// item. Only once the item is the episode its number says: one whose details weren't replaced
    /// keeps the ids that go with them.
    /// </summary>
    internal static bool AfterRefresh(MetadataDatabase db, EpisodeInfo info)
    {
        var episodes = EpisodeProvider.Find(db, info);
        return episodes.Count > 0
            && Lookup.Get(info.ProviderIds, Names.ProviderIdKey) == episodes[0].Id
            && Remove(info.ProviderIds, (source, value) => IsAnothers(db, episodes, source, value));
    }

    // The database has the id on another episode of the series, and none of its own to give instead.
    // Where it has its own, which of the two is right is an admin's to say (IdNotes, "differs").
    private static bool IsAnothers(MetadataDatabase db, List<EpisodeRecord> episodes, string source, string value) =>
        !episodes[0].ExternalIds.ContainsKey(source)
        && db.FindByExternalId("ep", source, value) is { } owner
        && episodes.All(e => e.Id != owner)
        && db.SeriesOf(owner) == episodes[0].SeriesId;

    private static bool Same(string? a, string b) => string.Equals(a?.Trim(), b, StringComparison.OrdinalIgnoreCase);

    private static bool Remove(Dictionary<string, string> ids, Func<string, string, bool> wrong)
    {
        var keys = Lookup.JellyfinKeys
            .Where(k => Lookup.Get(ids, k.Value) is { } value && wrong(k.Key, value))
            .Select(k => k.Value)
            .ToList();
        foreach (var key in ids.Keys.Where(k => keys.Contains(k, StringComparer.OrdinalIgnoreCase)).ToList())
        {
            ids.Remove(key);
        }

        return keys.Count > 0;
    }

    /// <summary>Whether the item's library gets its episodes from this plugin (the steps below run whatever a library's downloaders are).</summary>
    internal static bool Enabled(ILibraryManager library, IBaseItemManager items, Episode item) =>
        items.IsMetadataFetcherEnabled(item, library.GetLibraryOptions(item).GetTypeOptions(nameof(Episode)), Names.Provider);
}

/// <summary>Runs <see cref="EpisodeIds.BeforeReplacing"/> before the providers do.</summary>
public class EpisodeIdsBeforeRefresh(MetadataDatabase db, ILibraryManager library, IBaseItemManager items)
    : ICustomMetadataProvider<Episode>, IPreRefreshProvider
{
    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<ItemUpdateType> FetchAsync(Episode item, MetadataRefreshOptions options, CancellationToken cancellationToken) =>
        Task.FromResult(options.ReplaceAllMetadata && EpisodeIds.Enabled(library, items, item) && EpisodeIds.BeforeReplacing(db, item.GetLookupInfo())
            ? ItemUpdateType.MetadataImport
            : ItemUpdateType.None);
}

/// <summary>Runs <see cref="EpisodeIds.AfterRefresh"/> once the providers have.</summary>
public class EpisodeIdsAfterRefresh(MetadataDatabase db, ILibraryManager library, IBaseItemManager items)
    : ICustomMetadataProvider<Episode>
{
    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<ItemUpdateType> FetchAsync(Episode item, MetadataRefreshOptions options, CancellationToken cancellationToken) =>
        Task.FromResult(EpisodeIds.Enabled(library, items, item) && EpisodeIds.AfterRefresh(db, item.GetLookupInfo())
            ? ItemUpdateType.MetadataImport
            : ItemUpdateType.None);
}

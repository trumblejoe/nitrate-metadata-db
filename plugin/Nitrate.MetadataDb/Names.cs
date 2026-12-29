namespace Nitrate.MetadataDb;

/// <summary>Names Jellyfin stores or shows.</summary>
public static class Names
{
    /// <summary>
    /// The plugin's and the provider's name. Libraries keep their metadata downloaders by it: changing it
    /// means carrying their choices over (<see cref="ProviderRenamed"/>).
    /// </summary>
    public const string Provider = "Raven Metadata DB";

    /// <summary>
    /// The name until December 2026, still in every package's <c>meta.json</c>: at a start Jellyfin 12.4
    /// takes two copies for versions of one plugin (loading the newest, deleting the older) only when
    /// those names are the same. Jellyfin writes <see cref="Provider"/> over it when the plugin first
    /// loads, and the updater gives a new version the running copy's name.
    /// </summary>
    public const string First = "Nitrate Metadata DB";

    /// <summary>The key of the item's id in this database (<c>tv-…</c>, <c>ep-…</c>, <c>mv-…</c>, <c>pp-…</c>). Stored on items: never change it.</summary>
    public const string ProviderIdKey = "NitrateDb";

    /// <summary>
    /// The key of a series' chosen ordering (<c>netflix</c>, <c>fan-condensed-v2</c>), set per series in
    /// Jellyfin's metadata editor; it wins over the series' episode order setting. Stored on items: never change it.
    /// </summary>
    public const string OrderingKey = "NitrateDbOrder";
}

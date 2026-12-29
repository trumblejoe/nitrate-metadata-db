namespace Nitrate.MetadataDb;

/// <summary>Names Jellyfin stores or shows.</summary>
public static class Names
{
    /// <summary>What everything a person reads calls the database, except where Jellyfin lists it by <see cref="Provider"/>.</summary>
    public const string Shown = "Raven Metadata DB";

    /// <summary>
    /// The provider's name, as libraries list it among metadata downloaders, and the plugin's. Stored in
    /// library settings, and Jellyfin 12.4 finds the version an update replaces by it: never change it.
    /// </summary>
    public const string Provider = "Nitrate Metadata DB";

    /// <summary>The key of the item's id in this database (<c>tv-…</c>, <c>ep-…</c>, <c>mv-…</c>, <c>pp-…</c>). Stored on items: never change it.</summary>
    public const string ProviderIdKey = "NitrateDb";

    /// <summary>
    /// The key of a series' chosen ordering (<c>netflix</c>, <c>fan-condensed-v2</c>), set per series in
    /// Jellyfin's metadata editor; it wins over the series' episode order setting. Stored on items: never change it.
    /// </summary>
    public const string OrderingKey = "NitrateDbOrder";
}

namespace Nitrate.MetadataDb;

/// <summary>Names Jellyfin stores or shows.</summary>
public static class Names
{
    /// <summary>The provider's name, as libraries list it among metadata downloaders. Stored in library settings: never change it.</summary>
    public const string Provider = "Nitrate Metadata DB";

    /// <summary>The key of the item's id in this database (<c>tv-…</c>, <c>ep-…</c>, <c>mv-…</c>, <c>pp-…</c>). Stored on items: never change it.</summary>
    public const string ProviderIdKey = "NitrateDb";
}

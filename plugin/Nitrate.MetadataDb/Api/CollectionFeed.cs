using System.Text.Json;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Api;

/// <summary>
/// Every collection for the Nitrate Companion, which makes Jellyfin's from them: a string of JSON,
/// since two plugins share no types. <see cref="Contract"/> grows when a reader of the older shape
/// would go wrong; adding a field doesn't change it.
/// </summary>
/// <param name="Contract">The shape's number.</param>
/// <param name="Collections">The collections, by id.</param>
public sealed record CollectionFeed(int Contract, IReadOnlyList<FeedCollection> Collections)
{
    /// <summary>The shape written now.</summary>
    public const int CurrentContract = 1;

    /// <summary>The feed in <paramref name="language"/> (English where it has none; a name in any language before none), or null when there's no database.</summary>
    /// <param name="db">The database.</param>
    /// <param name="language">A language such as <c>de</c>, or null for English.</param>
    /// <returns>The JSON, or null.</returns>
    public static string? Json(MetadataDatabase db, string? language)
    {
        // No collections at all is a database that couldn't be read, never one without any.
        var all = db.Exists ? db.Collections() : [];
        if (all.Count == 0)
        {
            return null;
        }

        var titles = db.CollectedTitles();
        return JsonSerializer.Serialize(new CollectionFeed(CurrentContract, all.Select(c => new FeedCollection(
            c.Id, c.Kind, NameIn(c.Text("name"), language) ?? c.Id, OverviewIn(c.Text("overview"), language), c.ExternalIds,
            c.Items.Select(i => i.Id is { } id && titles.TryGetValue(id, out var t)
                ? new FeedItem(id, i.Type, NameIn(t.Title, language), t.Released, t.ExternalIds)
                : new FeedItem(i.Id, i.Type, i.Title, i.Released, i.ExternalIds)).ToList(),
            c.Orders.ToDictionary(o => o.Key, o => new FeedOrder(NameIn(o.Value.Name, language), o.Value.Items), StringComparer.Ordinal))).ToList()));
    }

    /// <summary>A name in <paramref name="language"/>, else English, else whatever there is.</summary>
    internal static string? NameIn(Localized texts, string? language) =>
        texts.Text(language ?? "en", null) ?? texts.All.OrderBy(t => t.Key, StringComparer.Ordinal).Select(t => t.Value).FirstOrDefault();

    /// <summary>A description in <paramref name="language"/>, else English, else none: one nobody there reads is worse than none.</summary>
    internal static string? OverviewIn(Localized texts, string? language) => texts.All.GetValueOrDefault(language ?? "en") ?? texts.All.GetValueOrDefault("en");
}

/// <summary>A collection: <paramref name="Kind"/> is franchise, series or list; its items are in release order.</summary>
public sealed record FeedCollection(
    string Id,
    string Kind,
    string Name,
    string? Overview,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<FeedItem> Items,
    IReadOnlyDictionary<string, FeedOrder> Orders);

/// <summary>A movie, series or collection in one: with no id, a title the database doesn't have. A date may be only a year.</summary>
public sealed record FeedItem(string? Id, string Type, string? Title, string? Released, IReadOnlyDictionary<string, string> ExternalIds);

/// <summary>An order other than release: ids, or Wikidata items of titles the database doesn't have.</summary>
public sealed record FeedOrder(string? Name, IReadOnlyList<string> Items);

using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using MediaBrowser.Model.Providers;

namespace Nitrate.MetadataDb.Providers;

/// <summary>The <c>NitrateDb</c> id on series, shown and editable in Jellyfin's metadata editor.</summary>
public class SeriesExternalId : IExternalId
{
    /// <inheritdoc />
    public string ProviderName => Names.Provider;

    /// <inheritdoc />
    public string Key => Names.ProviderIdKey;

    /// <inheritdoc />
    public ExternalIdMediaType? Type => ExternalIdMediaType.Series;

    /// <inheritdoc />
    public bool Supports(IHasProviderIds item) => item is Series;
}

/// <summary>
/// A series' chosen ordering (<see cref="Names.OrderingKey"/>), typed in Jellyfin's metadata editor:
/// a streaming service's version, a fan cut. Empty: the series' episode order setting decides.
/// </summary>
public class SeriesOrderingExternalId : IExternalId
{
    /// <inheritdoc />
    public string ProviderName => Names.Provider + " episode order";

    /// <inheritdoc />
    public string Key => Names.OrderingKey;

    /// <inheritdoc />
    public ExternalIdMediaType? Type => ExternalIdMediaType.Series;

    /// <inheritdoc />
    public bool Supports(IHasProviderIds item) => item is Series;
}

/// <summary>The <c>NitrateDb</c> id on episodes.</summary>
public class EpisodeExternalId : IExternalId
{
    /// <inheritdoc />
    public string ProviderName => Names.Provider;

    /// <inheritdoc />
    public string Key => Names.ProviderIdKey;

    /// <inheritdoc />
    public ExternalIdMediaType? Type => ExternalIdMediaType.Episode;

    /// <inheritdoc />
    public bool Supports(IHasProviderIds item) => item is Episode;
}

/// <summary>The <c>NitrateDb</c> id on movies.</summary>
public class MovieExternalId : IExternalId
{
    /// <inheritdoc />
    public string ProviderName => Names.Provider;

    /// <inheritdoc />
    public string Key => Names.ProviderIdKey;

    /// <inheritdoc />
    public ExternalIdMediaType? Type => ExternalIdMediaType.Movie;

    /// <inheritdoc />
    public bool Supports(IHasProviderIds item) => item is Movie;
}

/// <summary>The <c>NitrateDb</c> id on people.</summary>
public class PersonExternalId : IExternalId
{
    /// <inheritdoc />
    public string ProviderName => Names.Provider;

    /// <inheritdoc />
    public string Key => Names.ProviderIdKey;

    /// <inheritdoc />
    public ExternalIdMediaType? Type => ExternalIdMediaType.Person;

    /// <inheritdoc />
    public bool Supports(IHasProviderIds item) => item is Person;
}

/// <summary>Links an item to its file in the repository, where it can be read and corrected.</summary>
public class EntryUrlProvider : IExternalUrlProvider
{
    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public IEnumerable<string> GetExternalUrls(BaseItem item)
    {
        if (item.ProviderIds.TryGetValue(Names.ProviderIdKey, out var id) && UrlFor(id, Plugin.Instance?.Configuration.Repository) is { } url)
        {
            yield return url;
        }
    }

    /// <summary>The repository address of an entry's file, or null (episodes live in their series' file).</summary>
    internal static string? UrlFor(string id, string? repository)
    {
        var folder = id.Length == 11 ? id[..3] switch
        {
            "tv-" => "series",
            "mv-" => "movies",
            "pp-" => "people",
            _ => null,
        } : null;
        return folder is null || string.IsNullOrWhiteSpace(repository)
            ? null
            : $"https://github.com/{repository.Trim().Trim('/')}/blob/main/data/{folder}/{id[3..5]}/{id}.json";
    }
}

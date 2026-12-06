using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>Season names and overviews, in the series' chosen episode order.</summary>
public class SeasonProvider : IRemoteMetadataProvider<Season, SeasonInfo>
{
    private readonly MetadataDatabase _db;

    /// <summary>Initializes a new instance of the <see cref="SeasonProvider"/> class.</summary>
    public SeasonProvider(MetadataDatabase db)
    {
        _db = db;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<IEnumerable<RemoteSearchResult>> GetSearchResults(SeasonInfo searchInfo, CancellationToken cancellationToken) =>
        Task.FromResult(Enumerable.Empty<RemoteSearchResult>());

    /// <inheritdoc />
    public Task<MetadataResult<Season>> GetMetadata(SeasonInfo info, CancellationToken cancellationToken)
    {
        var result = new MetadataResult<Season>();
        if (info.IndexNumber is not { } number || Lookup.ById(_db, "tv", info.SeriesProviderIds) is not { } seriesId || _db.Series(seriesId) is not { } series)
        {
            return Task.FromResult(result);
        }

        var ordering = Lookup.OrderingFor(_db, seriesId, info.SeriesDisplayOrder, info.SeriesProviderIds);
        if (_db.Season(seriesId, ordering, number) is not { } season)
        {
            return Task.FromResult(result);
        }

        var lang = info.MetadataLanguage;
        var name = season.Name.Pick(lang, series.OriginalLanguage);
        result.Item = new Season
        {
            // Without a name of its own, Jellyfin names the season itself ("Season 2", "Specials").
            Name = name?.Text,
            Overview = season.Overview.Text(lang, series.OriginalLanguage),
            IndexNumber = number,
        };
        result.HasMetadata = true;
        result.Provider = Name;
        result.ResultLanguage = name?.Language;
        return Task.FromResult(result);
    }

    /// <inheritdoc />
    public Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken) => Lookup.NoImage();
}

using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>Series metadata.</summary>
public class SeriesProvider : IRemoteMetadataProvider<Series, SeriesInfo>
{
    private readonly MetadataDatabase _db;
    private readonly IdNotes? _notes;

    /// <summary>Initializes a new instance of the <see cref="SeriesProvider"/> class.</summary>
    public SeriesProvider(MetadataDatabase db, IdNotes? notes = null)
    {
        _db = db;
        _notes = notes;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<IEnumerable<RemoteSearchResult>> GetSearchResults(SeriesInfo searchInfo, CancellationToken cancellationToken)
    {
        var lang = searchInfo.MetadataLanguage;
        var ids = Lookup.Candidates(_db, "tv", searchInfo);
        var results = ids.Select(_db.Series).OfType<SeriesRecord>().Select(s =>
        {
            var result = Lookup.Result(s.Id, s.Text("title"), s.OriginalLanguage, s.Year, s.Text("overview").Text(lang, s.OriginalLanguage), s.ExternalIds, lang);
            result.PremiereDate = Lookup.Date(s.FirstAired);
            return result;
        });
        return Task.FromResult<IEnumerable<RemoteSearchResult>>(results.ToList());
    }

    /// <inheritdoc />
    public Task<MetadataResult<Series>> GetMetadata(SeriesInfo info, CancellationToken cancellationToken)
    {
        var result = new MetadataResult<Series>();
        if (Lookup.Resolve(_db, "tv", info, out var byId, _notes) is not { } id || _db.Series(id) is not { } s)
        {
            return Task.FromResult(result);
        }

        var lang = info.MetadataLanguage;
        var title = s.Text("title").Pick(lang, s.OriginalLanguage);
        var item = new Series
        {
            Name = title?.Text,
            OriginalTitle = s.Text("title").All.GetValueOrDefault(s.OriginalLanguage),
            OriginalLanguage = s.OriginalLanguage,
            Overview = s.Text("overview").Text(lang, s.OriginalLanguage),
            PremiereDate = Lookup.Date(s.FirstAired),
            EndDate = Lookup.Date(s.LastAired),
            ProductionYear = s.Year,
            RunTimeTicks = Lookup.Ticks(s.RuntimeMinutes),
            Genres = s.Genres.Select(g => g.Text(lang, null)).OfType<string>().ToArray(),
            Tags = Lookup.Tags(s.Tags, lang),
            // Networks first, then production companies, as other providers give them.
            Studios = Lookup.Safe(s.Networks.Concat(s.Studios ?? []).Distinct().ToList()),
            HomePageUrl = s.Homepage,
            RemoteTrailers = Lookup.Trailers(s.Trailers),
            ProductionLocations = Lookup.Countries(s.Countries),
            OfficialRating = Lookup.Rating(s.ContentRatings, info.MetadataCountryCode),
            Status = s.Status switch
            {
                "continuing" => SeriesStatus.Continuing,
                "ended" => SeriesStatus.Ended,
                "upcoming" => SeriesStatus.Unreleased,
                _ => null,
            },
        };
        Lookup.SetIds(item, s.Id, s.ExternalIds, info, _db, _notes);
        if (info.ProviderIds.TryGetValue(Names.OrderingKey, out var chosenOrdering) && !string.IsNullOrWhiteSpace(chosenOrdering))
        {
            // Keep the admin's choice of ordering through a full refresh.
            item.ProviderIds[Names.OrderingKey] = chosenOrdering;
        }

        result.Item = item;
        result.HasMetadata = true;
        result.Provider = Name;
        result.QueriedById = byId;
        result.ResultLanguage = title?.Language;
        Lookup.AddPeople(result, s.Credits, lang);
        return Task.FromResult(result);
    }

    /// <inheritdoc />
    public Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken) => Lookup.NoImage();
}

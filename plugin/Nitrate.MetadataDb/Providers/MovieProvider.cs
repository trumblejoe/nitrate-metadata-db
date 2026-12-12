using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>Movie metadata.</summary>
public class MovieProvider : IRemoteMetadataProvider<Movie, MovieInfo>
{
    private static readonly string[] ReleaseOrder = ["theatrical", "premiere", "digital", "physical", "tv"];

    private readonly MetadataDatabase _db;
    private readonly IdNotes? _notes;

    /// <summary>Initializes a new instance of the <see cref="MovieProvider"/> class.</summary>
    public MovieProvider(MetadataDatabase db, IdNotes? notes = null)
    {
        _db = db;
        _notes = notes;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<IEnumerable<RemoteSearchResult>> GetSearchResults(MovieInfo searchInfo, CancellationToken cancellationToken)
    {
        var lang = searchInfo.MetadataLanguage;
        var ids = Lookup.Candidates(_db, "mv", searchInfo);
        var results = ids.Select(_db.Movie).OfType<MovieRecord>().Select(m =>
        {
            var result = Lookup.Result(m.Id, m.Text("title"), m.OriginalLanguage, m.Year, m.Text("overview").Text(lang, m.OriginalLanguage), m.ExternalIds, lang);
            result.PremiereDate = Lookup.Date(Release(m, searchInfo.MetadataCountryCode));
            return result;
        });
        return Task.FromResult<IEnumerable<RemoteSearchResult>>(results.ToList());
    }

    /// <inheritdoc />
    public Task<MetadataResult<Movie>> GetMetadata(MovieInfo info, CancellationToken cancellationToken)
    {
        var result = new MetadataResult<Movie>();
        if (Lookup.Resolve(_db, "mv", info, out var byId, _notes) is not { } id || _db.Movie(id) is not { } m)
        {
            return Task.FromResult(result);
        }

        var lang = info.MetadataLanguage;
        var title = m.Text("title").Pick(lang, m.OriginalLanguage);
        var item = new Movie
        {
            Name = title?.Text,
            OriginalTitle = m.Text("title").All.GetValueOrDefault(m.OriginalLanguage),
            OriginalLanguage = m.OriginalLanguage,
            Overview = m.Text("overview").Text(lang, m.OriginalLanguage),
            Tagline = m.Text("tagline").Text(lang, m.OriginalLanguage),
            PremiereDate = Lookup.Date(Release(m, info.MetadataCountryCode)),
            ProductionYear = m.Year,
            RunTimeTicks = Lookup.Ticks(m.RuntimeMinutes),
            Genres = m.Genres.Select(g => g.Text(lang, null)).OfType<string>().ToArray(),
            Tags = Lookup.Tags(m.Tags, lang),
            Studios = Lookup.Safe(m.Studios),
            HomePageUrl = m.Homepage,
            RemoteTrailers = Lookup.Trailers(m.Trailers),
            CollectionName = m.Collection?.Name.Text(lang, m.OriginalLanguage),
            ProductionLocations = Lookup.Countries(m.Countries),
            OfficialRating = Lookup.Rating(m.ContentRatings, info.MetadataCountryCode),
        };
        Lookup.SetIds(item, m.Id, m.ExternalIds, info, _db, _notes);
        if (m.Collection?.Tmdb is { } collection)
        {
            // Jellyfin's automatic box sets group movies by their TMDB collection.
            item.SetProviderId(MetadataProvider.TmdbCollection, collection);
        }

        result.Item = item;
        result.HasMetadata = true;
        result.Provider = Name;
        result.QueriedById = byId;
        result.ResultLanguage = title?.Language;
        Lookup.AddPeople(result, m.Credits, lang);
        return Task.FromResult(result);
    }

    /// <inheritdoc />
    public Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken) => Lookup.NoImage();

    /// <summary>The release date for the library's country (theatrical first), else the earliest release anywhere.</summary>
    internal static string? Release(MovieRecord movie, string? country)
    {
        var local = movie.Releases
            .Where(r => country is not null && string.Equals(r.Country, country, StringComparison.OrdinalIgnoreCase))
            .OrderBy(r => Array.IndexOf(ReleaseOrder, r.Type) is var i and >= 0 ? i : ReleaseOrder.Length)
            .ThenBy(r => r.Date, StringComparer.Ordinal)
            .FirstOrDefault();
        return local?.Date ?? movie.Releases.Select(r => r.Date).Order(StringComparer.Ordinal).FirstOrDefault();
    }
}

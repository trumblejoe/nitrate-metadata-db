using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>
/// Episode metadata: by season and number in the series' chosen episode order, else by the
/// episode's own id, else by air date (daily shows). Specials get their place among the regular
/// episodes; a file holding several episodes gets all their names.
/// </summary>
public class EpisodeProvider : IRemoteMetadataProvider<Episode, EpisodeInfo>
{
    private readonly MetadataDatabase _db;
    private readonly IdNotes? _notes;

    /// <summary>Initializes a new instance of the <see cref="EpisodeProvider"/> class.</summary>
    public EpisodeProvider(MetadataDatabase db, IdNotes? notes = null)
    {
        _db = db;
        _notes = notes;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<IEnumerable<RemoteSearchResult>> GetSearchResults(EpisodeInfo searchInfo, CancellationToken cancellationToken)
    {
        var found = Find(_db, searchInfo);
        if (found.Count == 0)
        {
            return Task.FromResult(Enumerable.Empty<RemoteSearchResult>());
        }

        var episode = found[0];
        var lang = searchInfo.MetadataLanguage;
        var result = new RemoteSearchResult
        {
            Name = episode.Text("title").Text(lang, null),
            Overview = episode.Text("overview").Prose(lang),
            PremiereDate = Lookup.Date(episode.Aired),
            ProductionYear = Lookup.Date(episode.Aired)?.Year,
            ParentIndexNumber = episode.Season,
            IndexNumber = episode.Number,
            ProviderIds = Lookup.Ids(episode.Id, episode.ExternalIds),
            SearchProviderName = Names.Provider,
        };
        return Task.FromResult<IEnumerable<RemoteSearchResult>>([result]);
    }

    /// <inheritdoc />
    public Task<MetadataResult<Episode>> GetMetadata(EpisodeInfo info, CancellationToken cancellationToken)
    {
        var result = new MetadataResult<Episode>();
        var episodes = Find(_db, info);
        if (episodes.Count == 0)
        {
            return Task.FromResult(result);
        }

        var lang = info.MetadataLanguage;
        var original = _db.Series(episodes[0].SeriesId)?.OriginalLanguage;
        var first = episodes[0];
        var title = first.Text("title").Pick(lang, original);
        var item = new Episode
        {
            Name = episodes.Count == 1
                ? title?.Text
                : string.Join(" / ", episodes.Select(e => e.Text("title").Text(lang, original)).OfType<string>()),
            // The title in the series' original language (episodes take their original language from the series).
            OriginalTitle = original is null ? null
                : string.Join(" / ", episodes.Select(e => e.Text("title").All.GetValueOrDefault(original)).OfType<string>()) is { Length: > 0 } originalTitle ? originalTitle : null,
            Overview = string.Join("\n\n", episodes.Select(e => e.Text("overview").Prose(lang)).OfType<string>()) is { Length: > 0 } o ? o : null,
            // The numbers it was found by: a refresh that replaces everything clears those no provider gives back.
            ParentIndexNumber = info.ParentIndexNumber,
            IndexNumber = info.IndexNumber,
            IndexNumberEnd = info.IndexNumberEnd,
            PremiereDate = Lookup.Date(first.Aired),
            ProductionYear = Lookup.Date(first.Aired)?.Year,
            RunTimeTicks = episodes.Sum(e => e.RuntimeMinutes ?? 0) is > 0 and var minutes ? Lookup.Ticks(minutes) : null,
            Tags = Lookup.Tags(episodes.SelectMany(e => e.Tags), lang),
        };
        if (first.Season == 0 && first.Placement is { } placement)
        {
            item.AirsBeforeSeasonNumber = placement.AirsBeforeSeason;
            item.AirsBeforeEpisodeNumber = placement.AirsBeforeEpisode;
            item.AirsAfterSeasonNumber = placement.AirsAfterSeason;
        }

        Lookup.SetIds(item, first.Id, first.ExternalIds, info, _db, _notes);
        result.Item = item;
        result.HasMetadata = true;
        result.Provider = Name;
        result.ResultLanguage = title?.Language;
        Lookup.AddPeople(result, episodes.SelectMany(e => e.Credits).DistinctBy(c => (c.PersonId, c.Role, c.Character)), lang);
        return Task.FromResult(result);
    }

    /// <inheritdoc />
    public Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken) => Lookup.NoImage();

    /// <summary>The episodes an item is: one, or several for a file like S01E01-E02; none if unknown.</summary>
    internal static List<EpisodeRecord> Find(MetadataDatabase db, EpisodeInfo info)
    {
        if (Lookup.ById(db, "tv", info.SeriesProviderIds) is not { } seriesId)
        {
            return [];
        }

        var ordering = Lookup.OrderingFor(db, seriesId, info.SeriesDisplayOrder, info.SeriesProviderIds);
        if (info.ParentIndexNumber is { } season && info.IndexNumber is { } number)
        {
            var last = info.IndexNumberEnd is { } end && end > number ? Math.Min(end, number + 20) : number;
            var episodes = Enumerable.Range(number, last - number + 1)
                .Select(n => db.EpisodeByNumber(seriesId, ordering, season, n))
                .OfType<EpisodeRecord>()
                .ToList();
            if (episodes.Count > 0)
            {
                return episodes;
            }
        }

        if (info.ProviderIds.TryGetValue(Names.ProviderIdKey, out var own) && own.StartsWith("ep-", StringComparison.Ordinal)
            && db.Episode(own, ordering) is { } byOwnId && byOwnId.SeriesId == seriesId)
        {
            return [byOwnId];
        }

        if (info.PremiereDate is { } aired && db.EpisodeByAirDate(seriesId, DateOnly.FromDateTime(aired), ordering) is { } byDate)
        {
            return [byDate];
        }

        return [];
    }
}

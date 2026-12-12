using System.Globalization;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;

namespace Nitrate.MetadataDb.Api;

/// <summary>Where one value came from: a source (<c>wikidata</c>, <c>wikipedia:en</c>) or <c>contributor</c>, and whether an AI wrote it.</summary>
public sealed record FieldSource(string Source, bool AiGenerated);

/// <summary>
/// What Nitrate Metadata DB would fill for a library item on a refresh, worked out by running the
/// plugin's own provider for it, so an app can mark which of the item's values are the database's
/// and offer the database's where they differ. <see cref="EntryId"/> is null when the item matches
/// no entry (then every value is null). Field names are those of Jellyfin's item JSON in camelCase;
/// <see cref="Sources"/> uses the same names.
/// </summary>
public sealed record ItemValues(
    string? EntryId,
    string? Language,
    string? Name,
    string? OriginalTitle,
    string? OriginalLanguage,
    string? Overview,
    string? Tagline,
    int? ProductionYear,
    string? PremiereDate,
    string? EndDate,
    string? OfficialRating,
    int? RuntimeMinutes,
    IReadOnlyList<string> Genres,
    IReadOnlyList<string> Studios,
    IReadOnlyList<string> Tags,
    int? IndexNumber,
    int? ParentIndexNumber,
    int? AirsBeforeSeason,
    int? AirsBeforeEpisode,
    int? AirsAfterSeason,
    IReadOnlyDictionary<string, FieldSource> Sources)
{
    /// <summary>The answer for an item no entry matches.</summary>
    public static readonly ItemValues None = new(null, null, null, null, null, null, null, null, null, null, null, null, [], [], [], null, null, null, null, null, new Dictionary<string, FieldSource>());

    /// <summary>What the provider for <paramref name="info"/>'s kind of item would fill, or <see cref="None"/>.</summary>
    public static async Task<ItemValues> For(MetadataDatabase db, ItemLookupInfo info, CancellationToken cancellationToken = default)
    {
        // No IdNotes: looking is not a refresh, so nothing is noted as a problem here.
        return info switch
        {
            SeriesInfo series => From(db, await new SeriesProvider(db).GetMetadata(series, cancellationToken).ConfigureAwait(false), null),
            SeasonInfo season => From(db, await new SeasonProvider(db).GetMetadata(season, cancellationToken).ConfigureAwait(false), Lookup.ById(db, "tv", season.SeriesProviderIds)),
            EpisodeInfo episode => From(db, await new EpisodeProvider(db).GetMetadata(episode, cancellationToken).ConfigureAwait(false), null),
            MovieInfo movie => From(db, await new MovieProvider(db).GetMetadata(movie, cancellationToken).ConfigureAwait(false), null),
            PersonLookupInfo person => From(db, await new PersonProvider(db).GetMetadata(person, cancellationToken).ConfigureAwait(false), null),
            _ => None,
        };
    }

    private static ItemValues From<T>(MetadataDatabase db, MetadataResult<T> result, string? seasonOf)
        where T : BaseItem
    {
        if (!result.HasMetadata || result.Item is not { } item)
        {
            return None;
        }

        var entryId = seasonOf ?? item.ProviderIds.GetValueOrDefault(Names.ProviderIdKey);
        var values = new ItemValues(
            entryId,
            result.ResultLanguage,
            Blank(item.Name),
            Blank(item.OriginalTitle),
            Blank(item.OriginalLanguage),
            Blank(item.Overview),
            Blank(item.Tagline),
            item.ProductionYear,
            Day(item.PremiereDate),
            Day(item.EndDate),
            Blank(item.OfficialRating),
            item.RunTimeTicks is { } ticks ? (int)TimeSpan.FromTicks(ticks).TotalMinutes : null,
            item.Genres ?? [],
            item.Studios ?? [],
            item.Tags ?? [],
            item is Episode or Season ? item.IndexNumber : null,
            item is Episode ? item.ParentIndexNumber : null,
            (item as Episode)?.AirsBeforeSeasonNumber,
            (item as Episode)?.AirsBeforeEpisodeNumber,
            (item as Episode)?.AirsAfterSeasonNumber,
            new Dictionary<string, FieldSource>());
        return seasonOf is null && entryId is not null ? values with { Sources = SourcesOf(db, entryId, values) } : values;
    }

    /// <summary>Where each of the values came from, from the entry's provenance (a value with none was added by a contributor).</summary>
    private static Dictionary<string, FieldSource> SourcesOf(MetadataDatabase db, string entryId, ItemValues v)
    {
        Entry? entry = entryId[..2] switch
        {
            "tv" => db.Series(entryId),
            "mv" => db.Movie(entryId),
            "pp" => db.Person(entryId),
            "ep" => db.Episode(entryId, "aired"),
            _ => null,
        };
        if (entry is null)
        {
            return [];
        }

        var kind = entryId[..2];
        var provenance = db.Provenance(entryId);
        var sources = new Dictionary<string, FieldSource>(StringComparer.Ordinal);
        void Add(string field, bool has, params string[] keys)
        {
            if (!has)
            {
                return;
            }

            // A key names one value (title.en) or the start of a group of them (content_ratings.us).
            var found = keys.Select(k => provenance.GetValueOrDefault(k)
                    ?? provenance.Where(p => p.Key.StartsWith(k + ".", StringComparison.Ordinal)).Select(p => p.Value).FirstOrDefault())
                .FirstOrDefault(p => p is not null);
            sources[field] = new FieldSource(found?.Source ?? Review.Contributor, found?.AiGenerated ?? false);
        }

        string Text(string name, string? value) =>
            name + "." + (entry.Text(name).All.FirstOrDefault(t => t.Value == value).Key ?? "en");

        var titleField = kind == "pp" ? "name" : "title";
        Add("name", v.Name is not null, Text(titleField, v.Name));
        Add("originalTitle", v.OriginalTitle is not null, Text("title", v.OriginalTitle));
        Add("originalLanguage", v.OriginalLanguage is not null, "original_language");
        // A series' or movie's overview may be its premise, its encyclopedic overview, or both (premise first).
        var premiseKey = kind is "tv" or "mv" && v.Overview is { } shown
            ? entry.Text("premise").All.FirstOrDefault(t => shown == t.Value || shown.StartsWith(t.Value + "\n\n", StringComparison.Ordinal)).Key
            : null;
        Add("overview", v.Overview is not null, premiseKey is not null ? "premise." + premiseKey : Text(kind == "pp" ? "biography" : "overview", v.Overview));
        Add("tagline", v.Tagline is not null, Text("tagline", v.Tagline));
        var start = kind switch { "tv" => "first_aired", "mv" => "release_dates", "ep" => "aired", _ => "birth_date" };
        Add("premiereDate", v.PremiereDate is not null, start);
        Add("endDate", v.EndDate is not null, kind == "pp" ? "death_date" : "last_aired");
        Add("productionYear", v.ProductionYear is not null, "year", start);
        Add("officialRating", v.OfficialRating is not null, "content_ratings");
        Add("runtimeMinutes", v.RuntimeMinutes is not null, "runtime_minutes");
        Add("genres", v.Genres.Count > 0, "genres");
        Add("studios", v.Studios.Count > 0, "networks", "studios");
        Add("tags", v.Tags.Count > 0, "tags");
        return sources;
    }

    private static string? Blank(string? text) => string.IsNullOrWhiteSpace(text) ? null : text;

    private static string? Day(DateTime? date) => date?.ToString("yyyy-MM-dd", CultureInfo.InvariantCulture);
}

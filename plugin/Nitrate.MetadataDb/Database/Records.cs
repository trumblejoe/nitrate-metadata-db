namespace Nitrate.MetadataDb.Database;

/// <summary>
/// Text in several languages: language tag to text. Every text is cleaned with
/// <see cref="TextSafety.Clean(string?)"/> as it comes in, so whatever the plugin hands on is free
/// of markup and unsafe characters.
/// </summary>
public sealed class Localized
{
    private readonly IReadOnlyDictionary<string, string> _byLanguage;

    /// <summary>Initializes a new instance of the <see cref="Localized"/> class.</summary>
    public Localized(IReadOnlyDictionary<string, string> byLanguage)
    {
        _byLanguage = byLanguage
            .Select(p => (p.Key, Value: TextSafety.Clean(p.Value)))
            .Where(p => p.Value is not null)
            .ToDictionary(p => p.Key, p => p.Value!, StringComparer.Ordinal);
    }

    /// <summary>Gets nothing in any language.</summary>
    public static Localized Empty { get; } = new(new Dictionary<string, string>());

    /// <summary>Gets the text in every language it has.</summary>
    public IReadOnlyDictionary<string, string> All => _byLanguage;

    /// <summary>
    /// The text in the best language for the reader, and that language (as the entry keeps it): the
    /// exact language asked for (<c>pt-BR</c>), else its base language (<c>pt</c>), else another
    /// variant of it, else the original language, else English, else any. Codes may be two- or
    /// three-letter in any case (<c>eng</c>, <c>ger</c>, <c>por_BR</c>; <see cref="Languages"/>).
    /// </summary>
    public (string Text, string Language)? Pick(string? preferred, string? original)
    {
        if (_byLanguage.Count == 0)
        {
            return null;
        }

        if (In(preferred) is { } inPreferred)
        {
            return inPreferred;
        }

        var keys = _byLanguage.Keys.Order(StringComparer.Ordinal).ToList();
        foreach (var fallback in new[] { original, "en" })
        {
            if (keys.FirstOrDefault(k => Languages.Same(k, fallback)) is { } key)
            {
                return (_byLanguage[key], key);
            }
        }

        return (_byLanguage[keys[0]], keys[0]);
    }

    /// <summary>Just the text of <see cref="Pick"/>.</summary>
    public string? Text(string? preferred, string? original) => Pick(preferred, original)?.Text;

    /// <summary>
    /// The text in <paramref name="language"/> only, and the language it's in: the exact language (<c>pt-BR</c>), else
    /// its base language (<c>pt</c>), else another variant of it; null if there's none.
    /// </summary>
    public (string Text, string Language)? In(string? language)
    {
        if (_byLanguage.Count == 0 || Languages.Normalize(language) is not { } wanted)
        {
            return null;
        }

        var keys = _byLanguage.Keys.Order(StringComparer.Ordinal).ToList();
        var baseLanguage = Languages.BaseOf(wanted);
        var match = keys.FirstOrDefault(k => Languages.Same(k, wanted))
            ?? keys.FirstOrDefault(k => Languages.Same(k, baseLanguage))
            ?? keys.FirstOrDefault(k => Languages.BaseOf(k) == baseLanguage);
        return match is null ? null : (_byLanguage[match], match);
    }

    /// <summary>
    /// Written text (an overview, a premise, a biography, a tagline) for a reader of <paramref name="preferred"/>: in
    /// their language, else in English, else none. Unlike a title (<see cref="Pick"/>), prose in the
    /// original language or any other is no use to them, so it's never handed on in its place. The same
    /// rule as Jellyfin's own TMDB provider.
    /// </summary>
    public string? Prose(string? preferred) => (In(preferred) ?? In("en"))?.Text;
}

/// <summary>A credit, with the person's names and ids.</summary>
public sealed record CreditRecord(string PersonId, string Role, string? Character, Localized PersonName, IReadOnlyDictionary<string, string> PersonExternalIds);

/// <summary>What series, movies and people share.</summary>
public abstract record Entry(
    string Id,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds)
{
    /// <summary>A localized field, empty if the entry has none.</summary>
    public Localized Text(string field) => Texts.TryGetValue(field, out var text) ? text : Localized.Empty;
}

/// <summary>A series, without its episodes.</summary>
public sealed record SeriesRecord(
    string Id,
    string OriginalLanguage,
    string? Status,
    string? FirstAired,
    string? LastAired,
    int? Year,
    int? RuntimeMinutes,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<Localized> Genres,
    IReadOnlyList<string> Networks,
    IReadOnlyList<string> Countries,
    IReadOnlyDictionary<string, string> ContentRatings,
    IReadOnlyList<CreditRecord> Credits,
    IReadOnlyList<TagRecord> Tags,
    IReadOnlyList<string>? Studios = null,
    string? Homepage = null,
    IReadOnlyList<string>? Trailers = null,
    string? Type = null)
    : Entry(Id, Texts, ExternalIds);

/// <summary>A movie.</summary>
public sealed record MovieRecord(
    string Id,
    string OriginalLanguage,
    int? Year,
    int? RuntimeMinutes,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<Localized> Genres,
    IReadOnlyList<string> Studios,
    IReadOnlyList<string> Countries,
    IReadOnlyDictionary<string, string> ContentRatings,
    IReadOnlyList<ReleaseRecord> Releases,
    IReadOnlyList<CreditRecord> Credits,
    IReadOnlyList<TagRecord> Tags,
    string? Homepage = null,
    IReadOnlyList<string>? Trailers = null,
    CollectionRecord? Collection = null)
    : Entry(Id, Texts, ExternalIds);

/// <summary>The collection a movie is filed under for Jellyfin: its id (<c>co-</c>), names and TMDB collection id.</summary>
public sealed record CollectionRecord(string Id, Localized Name, string? Tmdb);

/// <summary>
/// A collection: a franchise, a film series or a list (<paramref name="Kind"/>), what's in it in
/// release order, and its other orders by key (<c>story</c>), each as ids or Wikidata items.
/// </summary>
public sealed record CollectionDetails(
    string Id,
    string Kind,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<CollectionItemRecord> Items,
    IReadOnlyDictionary<string, CollectionOrderRecord> Orders)
    : Entry(Id, Texts, ExternalIds);

/// <summary>
/// One thing in a collection: a movie, series or other collection (<paramref name="Type"/>) by
/// <paramref name="Id"/>, or, with no id, a title the database doesn't have, by its title, date and outside ids.
/// </summary>
public sealed record CollectionItemRecord(string? Id, string Type, string? Title, string? Released, IReadOnlyDictionary<string, string> ExternalIds);

/// <summary>A movie or series that is in a collection: its titles, first release (a date or a year) and outside ids.</summary>
public sealed record CollectedTitle(Localized Title, string? Released, IReadOnlyDictionary<string, string> ExternalIds);

/// <summary>An order of a collection's titles other than release order.</summary>
public sealed record CollectionOrderRecord(Localized Name, IReadOnlyList<string> Items);

/// <summary>
/// A picture on Wikimedia Commons, linked and never copied: a series' or movie's poster or logo, a
/// person's photo. <paramref name="License"/> and <paramref name="Author"/> are what its Commons page
/// states, for crediting it.
/// </summary>
/// <param name="Kind">poster, logo or photo.</param>
/// <param name="File">The Commons file name, without <c>File:</c>.</param>
/// <param name="License">CC0, Public domain, or a CC BY or CC BY-SA version.</param>
/// <param name="Author">Whom to credit, or null when nobody is named (public domain).</param>
/// <param name="Width">The original's width in pixels, when known.</param>
/// <param name="Height">The original's height in pixels, when known.</param>
public sealed record ImageRecord(string Kind, string File, string License, string? Author, int? Width, int? Height)
{
    /// <summary>The address of the picture on Commons, at most <paramref name="maxWidth"/> pixels wide, or null if the file name isn't safe.</summary>
    /// <param name="maxWidth">The widest it should be; Commons scales larger pictures and drawings (SVG) down to this.</param>
    /// <returns>A Commons address, or null.</returns>
    public string? Url(int maxWidth) => TextSafety.CommonsUrl(File, Width is { } w && w <= maxWidth && !File.EndsWith(".svg", StringComparison.OrdinalIgnoreCase) ? null : maxWidth);
}

/// <summary>A release of a movie.</summary>
public sealed record ReleaseRecord(string Country, string Date, string Type);

/// <summary>A person.</summary>
public sealed record PersonRecord(
    string Id,
    string? BirthDate,
    string? DeathDate,
    string? BirthPlace,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds)
    : Entry(Id, Texts, ExternalIds);

/// <summary>An episode, numbered in one ordering.</summary>
/// <param name="Kind">For a special: special, film, webisode, recap, extended, behind_the_scenes or deleted_scenes (null when not said).</param>
/// <param name="Parts">For a special that combines others (a webisode series watched in one go): its installments' ids, in order.</param>
/// <param name="CutOf">For a special that is another cut of an episode (an extended version): that episode's id.</param>
public sealed record EpisodeRecord(
    string Id,
    string SeriesId,
    string? Aired,
    int? RuntimeMinutes,
    IReadOnlyDictionary<string, Localized> Texts,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<CreditRecord> Credits,
    int? Season,
    int? Number,
    SpecialPlacementRecord? Placement,
    IReadOnlyList<TagRecord> Tags,
    string? Kind = null,
    IReadOnlyList<string>? Parts = null,
    string? CutOf = null)
    : Entry(Id, Texts, ExternalIds)
{
    /// <summary>Kinds of special that are bonus material (recaps, featurettes, deleted scenes) rather than something to watch as part of the story.</summary>
    public static readonly IReadOnlySet<string> BonusKinds = new HashSet<string>(StringComparer.Ordinal) { "recap", "behind_the_scenes", "deleted_scenes" };

    /// <summary>Gets a value indicating whether this is bonus material rather than part of the story.</summary>
    public bool IsBonus => Kind is not null && BonusKinds.Contains(Kind);
}

/// <summary>A tag on an entry: what it's about, its mood, setting, era, style, or a content note.</summary>
/// <param name="Id">The tag's id, e.g. <c>heist</c>.</param>
/// <param name="Category">theme, mood, setting, time_period, style or content_note.</param>
/// <param name="Name">The tag's name in each language.</param>
/// <param name="Source">The open source it is based on (wikidata, tvmaze, wikipedia:en), or null when a contributor added it.</param>
/// <param name="AiGenerated">Whether an AI suggested it from <paramref name="Source"/>.</param>
public sealed record TagRecord(string Id, string Category, Localized Name, string? Source, bool AiGenerated);

/// <summary>Where a special falls among the regular episodes.</summary>
public sealed record SpecialPlacementRecord(int? AirsBeforeSeason, int? AirsBeforeEpisode, int? AirsAfterSeason);

/// <summary>One of a series' orderings: its key, type, whether it is its type's default, and what it is.</summary>
public sealed record OrderingRecord(
    string Key,
    string Type,
    bool IsDefault,
    Localized Name,
    Localized Description,
    IReadOnlyList<MakerRecord> MadeBy,
    string? Version,
    string? Replaces,
    string? Released);

/// <summary>How many episodes a season has in an ordering.</summary>
public sealed record SeasonCount(int Number, int Episodes);

/// <summary>
/// A home-video release of a series or movie (Blu-ray, DVD): what is on the discs, and its place
/// among the entry's editions (rank 1 is the best there is).
/// </summary>
public sealed record EditionRecord(
    string Key,
    string Format,
    string? Country,
    IReadOnlyList<string> Regions,
    string? Released,
    string? Resolution,
    IReadOnlyList<string> Hdr,
    string? AudioFormat,
    string? AudioChannels,
    int? Discs,
    int? RuntimeMinutes,
    string? Ordering,
    int Rank,
    Localized CutName,
    Localized CutDescription);

/// <summary>Who made an ordering: a name, or a person (with their names).</summary>
public sealed record MakerRecord(string? Name, string? PersonId, Localized PersonName);

/// <summary>A season in one ordering.</summary>
public sealed record SeasonRecord(string SeriesId, string Ordering, int Number, Localized Name, Localized Overview, int EpisodeCount);

/// <summary>A search result: an entry, its titles in every language, and its year.</summary>
public sealed record SearchHit(string Id, Localized Titles, int? Year, bool ExactTitle);

/// <summary>Where a value came from: a source the entry lists, and whether an AI wrote it from that source.</summary>
public sealed record ProvenanceRecord(string Source, bool AiGenerated);

/// <summary>An entry's record in a source: <c>wikidata</c> and an item (<c>Q123</c>), or <c>wikipedia:en</c> and an article title.</summary>
public sealed record EntrySourceRecord(string Source, string SourceId, string Retrieved);

/// <summary>A series or movie marked complete and accurate: since when, and why.</summary>
public sealed record LockRecord(string Locked, string Reason);

/// <summary>Another title an entry is known by.</summary>
public sealed record AliasRecord(string Language, string Title);

/// <summary>How complete an entry is (<see cref="MetadataDatabase.Coverage"/>). For people, titles are names and overviews biographies.</summary>
public sealed record CoverageRecord(
    string Id,
    string? OriginalLanguage,
    IReadOnlyList<string> TitleLanguages,
    IReadOnlyList<string> OverviewLanguages,
    int Genres,
    int Credits,
    string? AiredOrdering,
    int Episodes,
    int EpisodesWithTitle,
    int EpisodesWithOverview,
    int EpisodesWithAired,
    int EpisodesNumbered);

/// <summary>What one episode has: a title, an overview, an air date, and its number in the aired ordering.</summary>
public sealed record EpisodeCoverageRecord(string Id, int? Season, int? Number, bool HasTitle, bool HasOverview, bool HasAired);

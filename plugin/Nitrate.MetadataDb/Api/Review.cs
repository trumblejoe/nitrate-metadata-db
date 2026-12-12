using System.Globalization;
using System.Text.RegularExpressions;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Api;

/// <summary>Whether the signed-in user may see the review screens.</summary>
public sealed record MeInfo(bool IsAdmin, bool IsEditor);

/// <summary>
/// Something found by <c>Search</c>: an entry (its NitrateDb id, what it is (series, movie or person),
/// its title or name (English when it has one), every title it has by language, its year, and
/// whether the search matched a title exactly), or a library item the database doesn't have
/// (<see cref="InDatabase"/> false, no id). <see cref="Library"/> lists the items in this server's
/// libraries that are it, and whether each is matched (carries its NitrateDb id); null when the
/// search didn't look.
/// </summary>
public sealed record EntryMatch(
    string? Id,
    string Kind,
    string Title,
    IReadOnlyDictionary<string, string> Titles,
    int? Year,
    bool ExactTitle,
    bool InDatabase = true,
    IReadOnlyList<LibraryLink>? Library = null);

/// <summary>Everything a metadata editor needs to review one series, movie or person.</summary>
/// <param name="Id">The entry's <c>NitrateDb</c> id.</param>
/// <param name="Kind"><c>series</c>, <c>movie</c> or <c>person</c>.</param>
/// <param name="Title">Its English title (name), else the one in its original language, else any.</param>
/// <param name="Locked">Set when the entry is marked complete and accurate.</param>
/// <param name="Fields">Every value it has, with where it came from.</param>
/// <param name="Records">Its records in sources, with links where there are pages to link to.</param>
/// <param name="Gaps">What's missing, most important first.</param>
/// <param name="Coverage">The counts the gaps and the score come from.</param>
/// <param name="EpisodeGaps">For a series, the episodes missing something (at most <see cref="Review.MaxEpisodeGaps"/>).</param>
/// <param name="EpisodeGapsTruncated">Whether more episodes miss something than are listed.</param>
public sealed record EntryReview(
    string Id,
    string Kind,
    string? Title,
    LockInfo? Locked,
    IReadOnlyList<ReviewField> Fields,
    IReadOnlyList<ReviewRecord> Records,
    IReadOnlyList<ReviewGap> Gaps,
    CoverageInfo Coverage,
    IReadOnlyList<EpisodeGap>? EpisodeGaps,
    bool EpisodeGapsTruncated);

/// <summary>A lock on an entry: since when, and why.</summary>
public sealed record LockInfo(string Locked, string Reason);

/// <summary>One value of an entry.</summary>
/// <param name="Field">Its provenance key: <c>title.en</c>, <c>first_aired</c>, <c>external_ids.imdb</c>, <c>tags.island</c>.</param>
/// <param name="Value">A short display string: lists joined, long text cut to about 300 characters.</param>
/// <param name="FullText">The whole text when <paramref name="Value"/> was cut, else null.</param>
/// <param name="Source"><c>contributor</c> when a person added it, else the source it was imported from.</param>
/// <param name="AiGenerated">Whether an AI wrote it from that source.</param>
public sealed record ReviewField(string Field, string Value, string? FullText, string Source, bool AiGenerated);

/// <summary>An entry's record in a source, with a link to its page (Wikidata and Wikipedia only).</summary>
public sealed record ReviewRecord(string Source, string Id, string Retrieved, string? Url);

/// <summary>Something an entry is missing.</summary>
public sealed record ReviewGap(string Field, string Message);

/// <summary>How complete an entry is: the counts, and a score from 0 to 100.</summary>
public sealed record CoverageInfo(
    int TitleLanguages,
    int OverviewLanguages,
    int Episodes,
    int EpisodesWithTitle,
    int EpisodesWithOverview,
    int EpisodesWithAired,
    int EpisodesNumbered,
    int Score);

/// <summary>An episode missing something: its id, season and number in the aired ordering, and which of <c>title</c>, <c>overview</c>, <c>aired</c> and <c>number</c> it lacks.</summary>
public sealed record EpisodeGap(string Id, int? Season, int? Number, IReadOnlyList<string> Missing);

/// <summary>A series or movie in this server's libraries, and how complete its entry is.</summary>
public sealed record CoverageItem(string NitrateDbId, Guid ItemId, string Name, string Kind, int Score, IReadOnlyList<ReviewGap> Gaps);

/// <summary>Builds reviews and coverage from the database.</summary>
public static partial class Review
{
    /// <summary>The most episodes a review lists in its episode gaps.</summary>
    public const int MaxEpisodeGaps = 500;

    /// <summary>How long a value may be before it's cut.</summary>
    public const int MaxValueLength = 300;

    /// <summary>What <see cref="ReviewField.Source"/> says for values a person added.</summary>
    public const string Contributor = "contributor";

    /// <summary>
    /// Whether <paramref name="id"/> is a well-formed id: <c>tv</c>, <c>mv</c>, <c>pp</c> or <c>ep</c>, a
    /// hyphen and eight characters of lower-case Crockford base32 (no i, l, o or u), as the
    /// repository's tools make them.
    /// </summary>
    public static bool IsId(string? id) => id is not null && Id().IsMatch(id);

    /// <summary>The review of a series, movie or person, or null if there's no such entry.</summary>
    public static EntryReview? Build(MetadataDatabase db, string id)
    {
        if (db.Coverage(id) is not { } coverage)
        {
            return null;
        }

        var provenance = db.Provenance(id);
        var fields = new List<ReviewField>();
        void Add(string field, string? value)
        {
            if (string.IsNullOrWhiteSpace(value))
            {
                return;
            }

            var p = provenance.GetValueOrDefault(field);
            fields.Add(Field(field, value, p?.Source ?? Contributor, p?.AiGenerated ?? false));
        }

        void AddTexts(Entry entry, params string[] names)
        {
            foreach (var name in names)
            {
                foreach (var (lang, text) in entry.Text(name).All.OrderBy(t => t.Key, StringComparer.Ordinal))
                {
                    Add(name + "." + lang, text);
                }
            }
        }

        void AddMap(string name, IReadOnlyDictionary<string, string> values)
        {
            foreach (var (key, value) in values.OrderBy(v => v.Key, StringComparer.Ordinal))
            {
                Add(name + "." + key, value);
            }
        }

        void AddTags(IEnumerable<TagRecord> tags)
        {
            foreach (var tag in tags)
            {
                var name = tag.Name.Text("en", null) ?? tag.Id;
                fields.Add(Field("tags." + tag.Id, name + " (" + tag.Category.Replace('_', ' ') + ")", tag.Source ?? Contributor, tag.AiGenerated));
            }
        }

        string Aliases() => string.Join(", ", db.Aliases(id).Select(a => a.Language + ": " + a.Title));

        string? title;
        string kind;
        switch (id[..2])
        {
            case "tv":
                var s = db.Series(id)!;
                kind = "series";
                title = DisplayTitle(s.Text("title"), s.OriginalLanguage);
                AddTexts(s, "title");
                Add("original_language", s.OriginalLanguage);
                Add("aliases", Aliases());
                AddTexts(s, "overview");
                Add("status", s.Status);
                Add("first_aired", s.FirstAired);
                Add("last_aired", s.LastAired);
                Add("countries", string.Join(", ", s.Countries));
                Add("networks", string.Join(", ", s.Networks));
                Add("genres", Genres(s.Genres));
                Add("runtime_minutes", s.RuntimeMinutes?.ToString(CultureInfo.InvariantCulture));
                AddMap("content_ratings", s.ContentRatings);
                AddMap("external_ids", s.ExternalIds);
                Add("credits", Credits(s.Credits));
                foreach (var o in db.Orderings(id))
                {
                    var name = o.Name.Text("en", null);
                    var count = db.EpisodeCount(id, o.Key);
                    Add("orderings." + o.Key, o.Type + (o.IsDefault ? " (default)" : string.Empty) + (name is null ? string.Empty : ", " + name)
                        + ", " + count.ToString(CultureInfo.InvariantCulture) + (count == 1 ? " episode" : " episodes"));
                }

                AddTags(s.Tags);
                break;
            case "mv":
                var m = db.Movie(id)!;
                kind = "movie";
                title = DisplayTitle(m.Text("title"), m.OriginalLanguage);
                AddTexts(m, "title");
                Add("original_language", m.OriginalLanguage);
                Add("aliases", Aliases());
                AddTexts(m, "overview", "tagline");
                Add("release_dates", string.Join(", ", m.Releases.Select(r => r.Country + " " + r.Date + " (" + r.Type + ")")));
                Add("runtime_minutes", m.RuntimeMinutes?.ToString(CultureInfo.InvariantCulture));
                Add("countries", string.Join(", ", m.Countries));
                Add("studios", string.Join(", ", m.Studios));
                Add("genres", Genres(m.Genres));
                AddMap("content_ratings", m.ContentRatings);
                AddMap("external_ids", m.ExternalIds);
                Add("credits", Credits(m.Credits));
                AddTags(m.Tags);
                break;
            default:
                var p = db.Person(id)!;
                kind = "person";
                title = DisplayTitle(p.Text("name"), null);
                AddTexts(p, "name");
                Add("birth_date", p.BirthDate);
                Add("death_date", p.DeathDate);
                Add("birth_place", p.BirthPlace);
                AddTexts(p, "biography");
                AddMap("external_ids", p.ExternalIds);
                break;
        }

        var locked = db.Lock(id) is { } l ? new LockInfo(l.Locked, TextSafety.Clean(l.Reason) ?? string.Empty) : null;
        var records = db.EntrySources(id).Select(r => new ReviewRecord(r.Source, r.SourceId, r.Retrieved, Url(r.Source, r.SourceId))).ToList();

        List<EpisodeGap>? episodeGaps = null;
        var truncated = false;
        if (kind == "series")
        {
            var missing = db.EpisodeCoverage(id, coverage.AiredOrdering)
                .Select(e => new EpisodeGap(e.Id, e.Season, e.Number, Missing(e)))
                .Where(e => e.Missing.Count > 0)
                .ToList();
            truncated = missing.Count > MaxEpisodeGaps;
            episodeGaps = missing.Take(MaxEpisodeGaps).ToList();
        }

        return new EntryReview(id, kind, title, locked, fields, records, Gaps(coverage), Info(coverage), episodeGaps, truncated);
    }

    /// <summary>What an entry is missing, most important first.</summary>
    public static IReadOnlyList<ReviewGap> Gaps(CoverageRecord c)
    {
        var gaps = new List<ReviewGap>();
        var person = c.Id.StartsWith("pp-", StringComparison.Ordinal);
        var title = person ? "name" : "title";
        var overview = person ? "biography" : "overview";

        if (!c.TitleLanguages.Contains("en"))
        {
            gaps.Add(new($"{title}.en", $"No English {title}."));
        }

        if (!c.OverviewLanguages.Contains("en"))
        {
            gaps.Add(new($"{overview}.en", $"No English {overview}."));
        }

        if (c.OriginalLanguage is { } original && original != "en" && !c.OverviewLanguages.Contains(original))
        {
            gaps.Add(new($"{overview}.{original}", $"No {overview} in the original language ({original})."));
        }

        if (c.Id.StartsWith("tv-", StringComparison.Ordinal))
        {
            if (c.Episodes == 0)
            {
                gaps.Add(new("episodes", "No episodes."));
            }
            else
            {
                void Count(int have, string field, string what)
                {
                    var lacking = c.Episodes - have;
                    if (lacking > 0)
                    {
                        gaps.Add(new(field, string.Create(CultureInfo.InvariantCulture, $"{lacking} of {c.Episodes} episodes {what}.")));
                    }
                }

                Count(c.EpisodesWithTitle, "episodes.title", "have no title");
                Count(c.EpisodesWithOverview, "episodes.overview", "have no overview");
                Count(c.EpisodesWithAired, "episodes.aired", "have no air date");
                Count(c.EpisodesNumbered, "orderings." + (c.AiredOrdering ?? "aired"), c.AiredOrdering is null ? "are in no aired ordering (the series has none)" : "aren't placed in the aired ordering");
            }
        }

        if (!person)
        {
            if (c.Credits == 0)
            {
                gaps.Add(new("credits", "No credits."));
            }

            if (c.Genres == 0)
            {
                gaps.Add(new("genres", "No genres."));
            }
        }

        return gaps;
    }

    /// <summary>
    /// A score from 0 to 100. Series: English title 15, English overview 15, overview in the original
    /// language 10, genres 10, credits 10, and 10 each for the share of episodes with a title, an
    /// overview, an air date and a place in the aired ordering. Movies: English title 20, English
    /// overview 25, original-language overview 15, genres 20, credits 20. People: English name 40,
    /// English biography 60.
    /// </summary>
    public static int Score(CoverageRecord c)
    {
        double Has(bool yes, double points) => yes ? points : 0;
        double Share(int have, double points) => c.Episodes == 0 ? 0 : points * have / c.Episodes;
        var en = c.TitleLanguages.Contains("en");
        var enOverview = c.OverviewLanguages.Contains("en");
        var originalOverview = c.OriginalLanguage is { } o && c.OverviewLanguages.Contains(o);
        var score = c.Id[..2] switch
        {
            "tv" => Has(en, 15) + Has(enOverview, 15) + Has(originalOverview, 10) + Has(c.Genres > 0, 10) + Has(c.Credits > 0, 10)
                + Share(c.EpisodesWithTitle, 10) + Share(c.EpisodesWithOverview, 10) + Share(c.EpisodesWithAired, 10) + Share(c.EpisodesNumbered, 10),
            "mv" => Has(en, 20) + Has(enOverview, 25) + Has(originalOverview, 15) + Has(c.Genres > 0, 20) + Has(c.Credits > 0, 20),
            _ => Has(en, 40) + Has(enOverview, 60),
        };
        return (int)Math.Round(score, MidpointRounding.AwayFromZero);
    }

    /// <summary>The counts and score, as the API gives them.</summary>
    public static CoverageInfo Info(CoverageRecord c) => new(
        c.TitleLanguages.Count, c.OverviewLanguages.Count, c.Episodes, c.EpisodesWithTitle, c.EpisodesWithOverview, c.EpisodesWithAired, c.EpisodesNumbered, Score(c));

    /// <summary>
    /// A link to a source record's page: Wikidata items and Wikipedia articles only; null for other
    /// sources, and for ids that don't look like what they should be.
    /// </summary>
    public static string? Url(string source, string sourceId)
    {
        if (source == "wikidata")
        {
            return WikidataItem().IsMatch(sourceId) ? "https://www.wikidata.org/wiki/" + sourceId : null;
        }

        if (source.StartsWith("wikipedia:", StringComparison.Ordinal))
        {
            var edition = source["wikipedia:".Length..];
            return WikipediaEdition().IsMatch(edition) && !string.IsNullOrWhiteSpace(sourceId)
                ? "https://" + edition + ".wikipedia.org/wiki/" + Uri.EscapeDataString(sourceId.Replace(' ', '_'))
                : null;
        }

        return null;
    }

    private static ReviewField Field(string field, string value, string source, bool ai)
    {
        var cut = value.Length > MaxValueLength;
        return new ReviewField(field, cut ? value[..MaxValueLength].TrimEnd() + "…" : value, cut ? value : null, source, ai);
    }

    private static string? DisplayTitle(Localized titles, string? original) =>
        titles.All.GetValueOrDefault("en")
        ?? (original is null ? null : titles.All.GetValueOrDefault(original))
        ?? titles.Text(null, original);

    private static string Genres(IEnumerable<Localized> genres) =>
        string.Join(", ", genres.Select(g => g.Text("en", null)).OfType<string>());

    private static string Credits(IEnumerable<CreditRecord> credits) => string.Join(", ", credits.Select(c =>
        (c.PersonName.Text("en", null) ?? c.PersonId) + " (" + c.Role.Replace('_', ' ')
        + (TextSafety.Clean(c.Character) is { } character ? ", " + character : string.Empty) + ")"));

    private static List<string> Missing(EpisodeCoverageRecord e)
    {
        var missing = new List<string>();
        if (!e.HasTitle)
        {
            missing.Add("title");
        }

        if (!e.HasOverview)
        {
            missing.Add("overview");
        }

        if (!e.HasAired)
        {
            missing.Add("aired");
        }

        if (e.Number is null)
        {
            missing.Add("number");
        }

        return missing;
    }

    [GeneratedRegex("^(tv|mv|pp|ep)-[0-9abcdefghjkmnpqrstvwxyz]{8}$")]
    private static partial Regex Id();

    [GeneratedRegex("^Q[1-9][0-9]*$")]
    private static partial Regex WikidataItem();

    [GeneratedRegex("^[a-z]{2,3}(-[a-z]+)*$")]
    private static partial Regex WikipediaEdition();
}

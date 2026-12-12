using System.Globalization;
using System.Net.Mime;
using Jellyfin.Database.Implementations.Entities;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Api;

/// <summary>One value of an entry as the entry view shows it, and the language it is in (for text).</summary>
/// <param name="Field">What it is: <c>title</c>, <c>original_title</c>, <c>overview</c>, <c>tagline</c>, <c>year</c>, <c>status</c>, <c>genres</c>…</param>
public sealed record ViewField(string Field, string Value, string? Language);

/// <summary>One of a series' orderings, for choosing which one the episodes are listed in.</summary>
public sealed record OrderingChoice(string Key, string Type, string Name, bool IsDefault, int Episodes);

/// <summary>A season of an ordering and how many episodes it has.</summary>
public sealed record SeasonChoice(int Number, int Episodes);

/// <summary>
/// A series, movie or person for the plugin's page: its values in <see cref="Language"/> (each text
/// field says which language it actually is in, falling back to the original language, then
/// English), the languages its text is in, its outside ids, the library items that are it, and for
/// a series its orderings.
/// </summary>
public sealed record EntryView(
    string Id,
    string Kind,
    string Title,
    string Language,
    IReadOnlyList<string> Languages,
    string? OriginalLanguage,
    IReadOnlyList<ViewField> Fields,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<LibraryLink> Library,
    IReadOnlyList<OrderingChoice> Orderings);

/// <summary>An episode as the episode pages show it.</summary>
public sealed record EpisodeView(
    string Id,
    int? Season,
    int? Number,
    string? Title,
    string? TitleLanguage,
    string? Overview,
    string? OverviewLanguage,
    string? Aired,
    int? RuntimeMinutes,
    string? Kind);

/// <summary>One page of a season's episodes in an ordering.</summary>
public sealed record EpisodePage(
    string Ordering,
    IReadOnlyList<SeasonChoice> Seasons,
    int Season,
    int Page,
    int Pages,
    int PageSize,
    int Total,
    string Language,
    IReadOnlyList<string> Languages,
    IReadOnlyList<EpisodeView> Episodes);

/// <summary>
/// Looking through entries on the plugin's page: one entry's values in a chosen language, and its
/// episodes a page at a time. Open data, so any signed-in user may look; the library items shown
/// are only those the user may see. Answers are JSON with camelCase names.
/// </summary>
[ApiController]
[Authorize]
[Route("NitrateMetadataDb")]
[Produces(MediaTypeNames.Application.Json)]
public class BrowseController : ControllerBase
{
    /// <summary>The most episodes on one page.</summary>
    public const int MaxPageSize = 100;

    private const string UserIdClaim = "Jellyfin-UserId";

    private readonly IUserManager _users;
    private readonly MetadataDatabase _db;
    private readonly LibraryItems _items;

    /// <summary>Initializes a new instance of the <see cref="BrowseController"/> class.</summary>
    public BrowseController(IUserManager users, MetadataDatabase db, LibraryItems items)
    {
        _users = users;
        _db = db;
        _items = items;
    }

    /// <summary>
    /// A series, movie or person by its <c>NitrateDb</c> id, in <paramref name="lang"/> (two- or
    /// three-letter, <c>pt-BR</c>); when not given, in the metadata language of the library it's in,
    /// else the server's, else English.
    /// </summary>
    [HttpGet("Entries/{id}/View")]
    [ProducesResponseType(typeof(EntryView), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public ActionResult View([FromRoute] string id, [FromQuery] string? lang = null)
    {
        if (CurrentUser() is not { } user)
        {
            return Forbid();
        }

        if (!Review.IsId(id) || id.StartsWith("ep-", StringComparison.Ordinal))
        {
            return NotFoundResult();
        }

        var library = _items.LinksTo(user, _db, id);
        return Build(_db, id, lang, library, DefaultLanguage(user, library)) is { } view ? Ok(view) : NotFoundResult();
    }

    /// <summary>
    /// What Nitrate Metadata DB would fill for a library item on a refresh, and where each value came
    /// from, so an app can mark the item's values that are the database's. Its <c>entryId</c> is null
    /// when the item matches no entry. 404 when the user can't see the item.
    /// </summary>
    [HttpGet("Items/{itemId}/Values")]
    [ProducesResponseType(typeof(ItemValues), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public async Task<ActionResult> Values([FromRoute] Guid itemId, CancellationToken cancellationToken = default)
    {
        if (CurrentUser() is not { } user)
        {
            return Forbid();
        }

        if (_items.ItemById(user, itemId) is not { } item)
        {
            return NotFoundResult();
        }

        var values = _items.LookupOf(item) is { } info ? await ItemValues.For(_db, info, cancellationToken).ConfigureAwait(false) : ItemValues.None;
        return Ok(values);
    }

    /// <summary>
    /// One page of a series' episodes: <paramref name="season"/> (the first regular season when not
    /// given) of <paramref name="ordering"/> (the aired one when not given), <paramref name="pageSize"/>
    /// at a time (25 by default, at most <see cref="MaxPageSize"/>), in <paramref name="lang"/> as for
    /// <see cref="View"/>.
    /// </summary>
    [HttpGet("Series/{id}/Episodes")]
    [ProducesResponseType(typeof(EpisodePage), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public ActionResult Episodes([FromRoute] string id, [FromQuery] string? ordering = null, [FromQuery] int? season = null, [FromQuery] int page = 1, [FromQuery] int pageSize = 25, [FromQuery] string? lang = null)
    {
        if (CurrentUser() is not { } user)
        {
            return Forbid();
        }

        if (!id.StartsWith("tv-", StringComparison.Ordinal) || !Review.IsId(id))
        {
            return NotFoundResult();
        }

        var language = Languages.Normalize(lang) ?? DefaultLanguage(user, _items.LinksTo(user, _db, id));
        return EpisodesOf(_db, id, ordering, season, page, pageSize, language) is { } result ? Ok(result) : NotFoundResult();
    }

    /// <summary>The view of an entry, or null if there's no such entry.</summary>
    internal static EntryView? Build(MetadataDatabase db, string id, string? lang, IReadOnlyList<LibraryLink> library, string fallbackLanguage)
    {
        var language = Languages.Normalize(lang) ?? fallbackLanguage;
        var fields = new List<ViewField>();
        void Text(string field, Localized text, string? original)
        {
            if (text.Pick(language, original) is { } picked)
            {
                fields.Add(new ViewField(field, picked.Text, picked.Language));
            }
        }

        void Plain(string field, object? value)
        {
            var text = value switch
            {
                null => null,
                IEnumerable<string> list => string.Join(", ", list),
                IFormattable f => f.ToString(null, CultureInfo.InvariantCulture),
                _ => value.ToString(),
            };
            if (!string.IsNullOrWhiteSpace(text))
            {
                fields.Add(new ViewField(field, text, null));
            }
        }

        string Words(IEnumerable<Localized> list, string? original) => string.Join(", ", list.Select(l => l.Text(language, original)).OfType<string>());

        Entry entry;
        string kind;
        string? original = null;
        var orderings = new List<OrderingChoice>();
        switch (id[..2])
        {
            case "tv" when db.Series(id) is { } s:
                entry = s;
                kind = "series";
                original = s.OriginalLanguage;
                Text("title", s.Text("title"), original);
                Plain("original_title", s.Text("title").All.GetValueOrDefault(original));
                Text("premise", s.Text("premise"), original);
                Text("overview", s.Text("overview"), original);
                Plain("year", s.Year);
                Plain("first_aired", s.FirstAired);
                Plain("last_aired", s.LastAired);
                Plain("status", s.Status);
                Plain("type", s.Type);
                Plain("runtime_minutes", s.RuntimeMinutes);
                Plain("genres", Words(s.Genres, original));
                Plain("networks", s.Networks);
                Plain("studios", s.Studios);
                Plain("countries", s.Countries);
                Plain("content_ratings", s.ContentRatings.OrderBy(r => r.Key, StringComparer.Ordinal).Select(r => r.Key + " " + r.Value));
                Plain("homepage", s.Homepage);
                orderings.AddRange(db.Orderings(id).Select(o => new OrderingChoice(o.Key, o.Type, o.Name.Text(language, original) ?? o.Key, o.IsDefault, db.EpisodeCount(id, o.Key))));
                break;
            case "mv" when db.Movie(id) is { } m:
                entry = m;
                kind = "movie";
                original = m.OriginalLanguage;
                Text("title", m.Text("title"), original);
                Plain("original_title", m.Text("title").All.GetValueOrDefault(original));
                Text("tagline", m.Text("tagline"), original);
                Text("premise", m.Text("premise"), original);
                Text("overview", m.Text("overview"), original);
                Plain("year", m.Year);
                Plain("releases", m.Releases.Select(r => r.Date + " " + r.Country + " (" + r.Type + ")"));
                Plain("runtime_minutes", m.RuntimeMinutes);
                Plain("genres", Words(m.Genres, original));
                Plain("studios", m.Studios);
                Plain("countries", m.Countries);
                Plain("content_ratings", m.ContentRatings.OrderBy(r => r.Key, StringComparer.Ordinal).Select(r => r.Key + " " + r.Value));
                Plain("collection", m.Collection?.Name.Text(language, original));
                Plain("homepage", m.Homepage);
                break;
            case "pp" when db.Person(id) is { } p:
                entry = p;
                kind = "person";
                Text("name", p.Text("name"), null);
                Text("biography", p.Text("biography"), null);
                Plain("birth_date", p.BirthDate);
                Plain("death_date", p.DeathDate);
                Plain("birth_place", p.BirthPlace);
                break;
            default:
                return null;
        }

        // Each picture with its license and author, as the license asks.
        Plain("images", string.Join("; ", db.Images(id).Select(i => i.Kind + ": " + i.File + " (" + i.License + (i.Author is { } a ? ", " + a : string.Empty) + ")")));

        var title = entry.Text(kind == "person" ? "name" : "title").Text(language, original) ?? id;
        return new EntryView(id, kind, title, language, LanguagesOf([entry]), original, fields, entry.ExternalIds, library, orderings);
    }

    /// <summary>A page of a series' episodes, or null if there's no such series.</summary>
    internal static EpisodePage? EpisodesOf(MetadataDatabase db, string seriesId, string? ordering, int? season, int page, int pageSize, string language)
    {
        if (db.Series(seriesId) is not { } series)
        {
            return null;
        }

        var key = ordering is not null && db.Orderings(seriesId).Any(o => o.Key == ordering) ? ordering : db.AiredOrdering(seriesId) ?? "aired";
        var seasons = db.Seasons(seriesId, key).Select(s => new SeasonChoice(s.Season, s.Episodes)).ToList();
        var chosen = season is { } wanted && seasons.Any(s => s.Number == wanted) ? wanted
            : seasons.FirstOrDefault(s => s.Number > 0)?.Number ?? seasons.FirstOrDefault()?.Number ?? 1;
        var total = seasons.FirstOrDefault(s => s.Number == chosen)?.Episodes ?? 0;
        pageSize = Math.Clamp(pageSize, 1, MaxPageSize);
        var pages = Math.Max(1, (total + pageSize - 1) / pageSize);
        page = Math.Clamp(page, 1, pages);
        var original = series.OriginalLanguage;
        var episodes = db.EpisodesInSeason(seriesId, key, chosen, (page - 1) * pageSize, pageSize);
        var views = episodes.Select(e =>
        {
            var title = e.Text("title").Pick(language, original);
            var overview = e.Text("overview").Pick(language, original);
            return new EpisodeView(e.Id, e.Season, e.Number, title?.Text, title?.Language, overview?.Text, overview?.Language, e.Aired, e.RuntimeMinutes, e.Kind);
        }).ToList();
        return new EpisodePage(key, seasons, chosen, page, pages, pageSize, total, language, LanguagesOf([series, .. episodes]), views);
    }

    /// <summary>Every language the entries' text is in, in the database's form, sorted.</summary>
    internal static List<string> LanguagesOf(IEnumerable<Entry> entries) =>
        entries.SelectMany(e => e.Texts.Values).SelectMany(t => t.All.Keys)
            .Select(Languages.Normalize).OfType<string>()
            .Distinct(StringComparer.OrdinalIgnoreCase)
            .Order(StringComparer.Ordinal)
            .ToList();

    /// <summary>The language to show an entry in when none is chosen: its library's, else the server's, else English.</summary>
    private string DefaultLanguage(User user, IReadOnlyList<LibraryLink> library)
    {
        foreach (var link in library)
        {
            if (_items.ItemById(user, link.ItemId) is { } item && Languages.Normalize(_items.LanguageOf(item)) is { } fromLibrary)
            {
                return fromLibrary;
            }
        }

        return Languages.Normalize(_items.ServerLanguage) ?? "en";
    }

    private new static ObjectResult Ok(object value) => new ObjectResult(value) { StatusCode = StatusCodes.Status200OK }.WithJson();

    private static ObjectResult NotFoundResult() => new ObjectResult(new { message = "No entry has this id." }) { StatusCode = StatusCodes.Status404NotFound }.WithJson();

    private User? CurrentUser()
    {
        var claim = User.Claims.FirstOrDefault(c => c.Type == UserIdClaim)?.Value;
        return Guid.TryParse(claim, out var id) ? _users.GetUserById(id) : null;
    }
}

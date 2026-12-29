using System.Net.Mime;
using System.Text.Json;
using Jellyfin.Data;
using Jellyfin.Data.Enums;
using Jellyfin.Database.Implementations.Entities;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;

namespace Nitrate.MetadataDb.Api;

/// <summary>
/// Reviewing entries, for metadata editors (users listed on the plugin's page) and server admins:
/// from the dashboard page and from client apps such as Nitrate. Answers are JSON with camelCase
/// names. Every review and coverage request is logged with the user's name.
/// </summary>
[ApiController]
[Authorize]
[Route("NitrateMetadataDb")]
[Produces(MediaTypeNames.Application.Json)]
public class ReviewController : ControllerBase
{
    /// <summary>The most entries <see cref="Coverage"/> lists.</summary>
    public const int MaxCoverageLimit = 1000;

    private const string UserIdClaim = "Jellyfin-UserId";

    private readonly IUserManager _users;
    private readonly ILibraryManager _library;
    private readonly MetadataDatabase _db;
    private readonly ILogger<ReviewController> _logger;
    private readonly Func<PluginConfiguration> _config;
    private readonly LibraryItems _items;

    /// <summary>Initializes a new instance of the <see cref="ReviewController"/> class.</summary>
    public ReviewController(IUserManager users, ILibraryManager library, MetadataDatabase db, ILogger<ReviewController> logger, LibraryItems items)
        : this(users, library, db, logger, () => Plugin.Instance?.Configuration ?? new PluginConfiguration(), items)
    {
    }

    internal ReviewController(IUserManager users, ILibraryManager library, MetadataDatabase db, ILogger<ReviewController> logger, Func<PluginConfiguration> config, LibraryItems items)
    {
        _users = users;
        _items = items;
        _library = library;
        _db = db;
        _logger = logger;
        _config = config;
    }

    /// <summary>The most results <see cref="Search"/> gives for each kind of entry.</summary>
    public const int SearchLimit = 20;

    /// <summary>
    /// Finds series, movies and people by title or name in any language (every word must match),
    /// or by an outside id (a Wikidata item <c>Q…</c>, an IMDb id <c>tt…</c> or <c>nm…</c>), to get
    /// their <c>NitrateDb</c> id. <paramref name="kind"/> is <c>tv</c>, <c>mv</c> or <c>pp</c> (all when
    /// not given); <paramref name="year"/> puts entries from that year first; <paramref name="limit"/>
    /// (at most <see cref="SearchLimit"/>) is how many of each kind, fewer for suggestions as one types.
    /// With <paramref name="library"/> (the default) each result says which items in this server's
    /// libraries are it and whether they're matched, and library items of that name the database
    /// doesn't have are listed too (after the entries). Open data, so any signed-in user may search;
    /// the libraries are only those the user may see.
    /// </summary>
    [HttpGet("Search")]
    [ProducesResponseType(typeof(IReadOnlyList<EntryMatch>), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult Search([FromQuery] string? q, [FromQuery] string? kind = null, [FromQuery] int? year = null, [FromQuery] int limit = SearchLimit, [FromQuery] bool library = true)
    {
        if (CurrentUser() is not { } user)
        {
            return Forbid();
        }

        limit = Math.Clamp(limit, 1, SearchLimit);
        var found = Find(_db, q ?? string.Empty, kind, year, limit);
        return Ok(library ? WithLibrary(_db, _items, user, found, q ?? string.Empty, kind, limit) : found);
    }

    /// <summary>
    /// The entries found, each with the library items that are it; then the library items of that
    /// name that are no entry found: added to the entry their ids point to (listed, if it wasn't),
    /// or listed as not in the database.
    /// </summary>
    internal static List<EntryMatch> WithLibrary(MetadataDatabase db, LibraryItems items, User user, List<EntryMatch> found, string query, string? kind, int limit)
    {
        var result = found.Select(m => m with { Library = items.LinksTo(user, db, m.Id!) }).ToList();
        var seen = result.SelectMany(m => m.Library!).Select(l => l.ItemId).ToHashSet();
        var notInDatabase = new List<EntryMatch>();
        query = query.Trim();
        if (query.Length == 0 || query.Length > 200)
        {
            return result;
        }

        foreach (var item in items.Search(user, KindsOf(kind), query, limit))
        {
            if (!seen.Add(item.Id) || LibraryItems.KindOf(item) is not { } itemKind)
            {
                continue;
            }

            var entry = Lookup.Match(db, itemKind, item.ProviderIds).Id;
            var link = LibraryItems.Link(item, entry, entry is null ? null : LibraryItems.EntryIds(db, entry));
            var index = entry is null ? -1 : result.FindIndex(m => m.Id == entry);
            if (index >= 0)
            {
                result[index] = result[index] with { Library = [.. result[index].Library!, link] };
            }
            else if (entry is not null && db.Describe(entry) is { } hit)
            {
                result.Add(Match(hit) with { Library = [link] });
            }
            else
            {
                notInDatabase.Add(new EntryMatch(null, KindWord(itemKind), item.Name ?? string.Empty, new Dictionary<string, string>(), item.ProductionYear, false, false, [link]));
            }
        }

        return [.. result, .. notInDatabase];
    }

    private static string[] KindsOf(string? kind) => kind switch
    {
        "tv" or "mv" or "pp" => [kind],
        null or "" or "all" => ["tv", "mv", "pp"],
        _ => [],
    };

    private static string KindWord(string kind) => kind switch { "tv" => "series", "mv" => "movie", _ => "person" };

    private static EntryMatch Match(SearchHit h) => new(h.Id, KindWord(h.Id[..2]), h.Titles.Text("en", null) ?? h.Id, h.Titles.All, h.Year, h.ExactTitle);

    internal static List<EntryMatch> Find(MetadataDatabase db, string query, string? kind, int? year, int limit = SearchLimit)
    {
        var kinds = KindsOf(kind);
        query = query.Trim();
        if (query.Length == 0 || query.Length > 200)
        {
            return [];
        }

        // An outside id finds the entry that stores it.
        var source = System.Text.RegularExpressions.Regex.IsMatch(query, "^[Qq][0-9]+$") ? "wikidata"
            : System.Text.RegularExpressions.Regex.IsMatch(query, "^(tt|nm)[0-9]+$") ? "imdb"
            : null;
        IEnumerable<SearchHit> hits = source is not null
            ? kinds.Select(k => db.FindByExternalId(k, source, source == "wikidata" ? query.ToUpperInvariant() : query)).OfType<string>().Select(db.Describe).OfType<SearchHit>()
            : kinds.SelectMany(k => db.Search(k, query, year, limit)).OrderByDescending(h => h.ExactTitle);
        return hits.Select(Match).ToList();
    }

    /// <summary>Whether the signed-in user is a server admin and a metadata editor, so apps know whether to offer the review screens.</summary>
    [HttpGet("Me")]
    [ProducesResponseType(typeof(MeInfo), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult Me()
    {
        if (CurrentUser() is not { } user)
        {
            return Forbid();
        }

        return Ok(new MeInfo(IsAdmin(user), IsEditor(user, _config())));
    }

    /// <summary>
    /// One series, movie or person by its <c>NitrateDb</c> id: every value with where it came from,
    /// its records in sources, and what it's missing.
    /// </summary>
    [HttpGet("Entries/{id}/Review")]
    [ProducesResponseType(typeof(EntryReview), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status400BadRequest)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    [ProducesResponseType(StatusCodes.Status404NotFound)]
    public ActionResult EntryReview([FromRoute] string id)
    {
        if (Editor() is not { } user)
        {
            return Forbid();
        }

        var valid = Review.IsId(id);

        // Only a well-formed id goes into the log, so nothing a client sends can forge log lines.
        _logger.LogInformation("Raven Metadata DB: {User} reviewed {Id}", user.Username, valid ? id : "(an invalid id)");
        if (!valid || id.StartsWith("ep-", StringComparison.Ordinal))
        {
            return Error(StatusCodes.Status400BadRequest, valid
                ? "Episodes are reviewed with their series."
                : "Not a Raven Metadata DB ID: ids look like tv-3k9x2m7q (tv, mv or pp, a hyphen and 8 characters).");
        }

        return Review.Build(_db, id) is { } review ? Ok(review) : Error(StatusCodes.Status404NotFound, "No entry has this id.");
    }

    /// <summary>
    /// The series and movies in this server's libraries that have a <c>NitrateDb</c> id, with how
    /// complete their entries are, least complete first.
    /// </summary>
    [HttpGet("Coverage")]
    [ProducesResponseType(typeof(IReadOnlyList<CoverageItem>), StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult Coverage([FromQuery] int limit = 100)
    {
        if (Editor() is not { } user)
        {
            return Forbid();
        }

        limit = Math.Clamp(limit, 1, MaxCoverageLimit);
        _logger.LogInformation("Raven Metadata DB: {User} viewed coverage (up to {Limit} entries)", user.Username, limit);

        // Jellyfin's query can filter by a provider id's value but not by its key alone, so the
        // series and movies are listed and those with a NitrateDb id picked out here.
        // Only what this user may see: an editor isn't shown titles from libraries they can't open.
        var items = _library.GetItemList(new InternalItemsQuery(user)
        {
            IncludeItemTypes = [BaseItemKind.Series, BaseItemKind.Movie],
            Recursive = true,
        });

        return Ok(CoverageOf(items, limit));
    }

    /// <summary>Scores the items that carry a valid series or movie id, worst first.</summary>
    internal IReadOnlyList<CoverageItem> CoverageOf(IEnumerable<BaseItem> items, int limit)
    {
        var list = new List<CoverageItem>();
        foreach (var item in items)
        {
            var id = item.ProviderIds.FirstOrDefault(p => string.Equals(p.Key, Names.ProviderIdKey, StringComparison.OrdinalIgnoreCase)).Value?.Trim();
            if (!Review.IsId(id) || !(id!.StartsWith("tv-", StringComparison.Ordinal) || id.StartsWith("mv-", StringComparison.Ordinal)))
            {
                continue;
            }

            if (_db.Coverage(id) is not { } coverage)
            {
                continue;
            }

            list.Add(new CoverageItem(id, item.Id, item.Name ?? string.Empty, id.StartsWith("tv-", StringComparison.Ordinal) ? "series" : "movie",
                Review.Score(coverage), Review.Gaps(coverage).Take(3).ToList()));
        }

        return list
            .OrderBy(c => c.Score)
            .ThenBy(c => c.Name, StringComparer.OrdinalIgnoreCase)
            .ThenBy(c => c.NitrateDbId, StringComparer.Ordinal)
            .Take(limit)
            .ToList();
    }

    /// <summary>Whether a user is a metadata editor: a server admin, or listed on the plugin's page.</summary>
    internal static bool IsEditor(User user, PluginConfiguration config) =>
        IsAdmin(user) || config.MetadataEditors.Any(e => Guid.TryParse(e, out var id) && id == user.Id);

    private static bool IsAdmin(User user) => user.HasPermission(PermissionKind.IsAdministrator);

    private new static ObjectResult Ok(object value) => new ObjectResult(value) { StatusCode = StatusCodes.Status200OK }.WithJson();

    private User? CurrentUser()
    {
        var claim = User.Claims.FirstOrDefault(c => c.Type == UserIdClaim)?.Value;
        return Guid.TryParse(claim, out var id) ? _users.GetUserById(id) : null;
    }

    private User? Editor() => CurrentUser() is { } user && IsEditor(user, _config()) ? user : null;

    private static ObjectResult Error(int status, string message) => new ObjectResult(new { message }) { StatusCode = status }.WithJson();
}

/// <summary>Writes the review API's answers as camelCase JSON, whatever the server's own JSON settings.</summary>
internal static class JsonResults
{
    private static readonly Microsoft.AspNetCore.Mvc.Formatters.SystemTextJsonOutputFormatter Formatter = new(new JsonSerializerOptions(JsonSerializerDefaults.Web) { TypeInfoResolver = new System.Text.Json.Serialization.Metadata.DefaultJsonTypeInfoResolver() });

    internal static T WithJson<T>(this T result)
        where T : ObjectResult
    {
        result.Formatters.Add(Formatter);
        result.ContentTypes.Add(MediaTypeNames.Application.Json);
        return result;
    }
}

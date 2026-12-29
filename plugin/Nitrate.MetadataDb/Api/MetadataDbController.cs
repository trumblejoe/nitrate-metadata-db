using System.Net.Mime;
using Jellyfin.Data;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;
using Nitrate.MetadataDb.Providers;
using Nitrate.MetadataDb.Updates;

namespace Nitrate.MetadataDb.Api;

/// <summary>Where the plugin stands, for the dashboard page and the Nitrate apps.</summary>
public sealed record PluginStatus(DatabaseStatus Database, GitHubStatus GitHub, PluginUpdateStatus Plugin);

/// <summary>One of a series' orderings, for choosing one in Nitrate.</summary>
public sealed record OrderingInfo(
    string Key,
    string Type,
    bool IsDefault,
    IReadOnlyDictionary<string, string> Name,
    IReadOnlyDictionary<string, string> Description,
    IReadOnlyList<string> MadeBy,
    string? Version,
    string? Replaces,
    string? Released,
    int Episodes,
    IReadOnlyList<SeasonCount> Seasons);

/// <summary>
/// One home-video edition of a series or movie, for Nitrate's details pages: rank 1 is the best
/// there is. Codes (format, resolution, hdr, audio) are the database's own (docs/database.md).
/// </summary>
public sealed record EditionInfo(
    string Key,
    int Rank,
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
    IReadOnlyDictionary<string, string> CutName,
    IReadOnlyDictionary<string, string> CutDescription);

/// <summary>
/// One of a series' specials, for Nitrate's season 0 page: <see cref="IsBonus"/> marks bonus
/// material (recaps, featurettes, deleted scenes) to show apart from the story's specials, and
/// <see cref="Parts"/> lists the installments a combined special joins together, and
/// <see cref="CutOf"/> names the episode an extended version is a cut of (to offer it from there).
/// </summary>
public sealed record SpecialInfo(
    string Id,
    int? Number,
    IReadOnlyDictionary<string, string> Title,
    string? Aired,
    int? RuntimeMinutes,
    string? Kind,
    bool IsBonus,
    IReadOnlyList<string> Parts,
    string? CutOf,
    int? AirsBeforeSeason,
    int? AirsBeforeEpisode,
    int? AirsAfterSeason);

/// <summary>
/// A collection, for Nitrate's Companion to build Jellyfin's from: <see cref="Kind"/> is franchise,
/// series or list; <see cref="Items"/> is in release order; <see cref="Orders"/> holds the others.
/// </summary>
public sealed record CollectionInfo(
    string Id,
    string Kind,
    IReadOnlyDictionary<string, string> Name,
    IReadOnlyDictionary<string, string> Overview,
    IReadOnlyDictionary<string, string> ExternalIds,
    IReadOnlyList<CollectionItemInfo> Items,
    IReadOnlyDictionary<string, CollectionOrderInfo> Orders);

/// <summary>
/// One thing in a collection: a movie, series or collection by its <c>NitrateDb</c> id, or, with
/// none, a title the database doesn't have, by name, date and outside ids.
/// </summary>
public sealed record CollectionItemInfo(string? Id, string Type, string? Title, string? Released, IReadOnlyDictionary<string, string> ExternalIds);

/// <summary>An order of a collection's titles: ids, or the Wikidata items of titles the database doesn't have.</summary>
public sealed record CollectionOrderInfo(IReadOnlyDictionary<string, string> Name, IReadOnlyList<string> Items);

/// <summary>
/// The database and the GitHub sign-in, for server admins only (editions excepted): from the
/// plugin's dashboard page, and from Nitrate's admin tools. The GitHub token itself never leaves the server.
/// </summary>
[ApiController]
[Authorize]
[Route("NitrateMetadataDb")]
[Produces(MediaTypeNames.Application.Json)]
public class MetadataDbController : ControllerBase
{
    private const string UserIdClaim = "Jellyfin-UserId";

    private readonly IUserManager _users;
    private readonly DatabaseUpdater _updater;
    private readonly GitHubAuth _gitHub;
    private readonly MetadataDatabase _db;
    private readonly PluginUpdater _plugin;
    private readonly IdNotes _notes;

    /// <summary>Initializes a new instance of the <see cref="MetadataDbController"/> class.</summary>
    public MetadataDbController(IUserManager users, DatabaseUpdater updater, GitHubAuth gitHub, MetadataDatabase db, PluginUpdater plugin, IdNotes notes)
    {
        _notes = notes;
        _plugin = plugin;
        _users = users;
        _updater = updater;
        _gitHub = gitHub;
        _db = db;
    }

    /// <summary>The database in use, the last update and the GitHub sign-in.</summary>
    [HttpGet("Status")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult<PluginStatus> Status() =>
        IsAdmin() ? new PluginStatus(_updater.Status(), _gitHub.Status(), _plugin.Status()) : Forbid();

    /// <summary>
    /// A series' orderings (by its <c>NitrateDb</c> id): what each is, who made it, and whether it is
    /// its type's default. Nitrate offers them for setting the series' <c>NitrateDbOrder</c>.
    /// </summary>
    [HttpGet("Series/{id}/Orderings")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult<IReadOnlyList<OrderingInfo>> Orderings([FromRoute] string id)
    {
        if (!IsAdmin())
        {
            return Forbid();
        }

        return _db.Orderings(id).Select(o => new OrderingInfo(
            o.Key, o.Type, o.IsDefault, o.Name.All, o.Description.All,
            o.MadeBy.Select(m => TextSafety.Clean(m.Name) ?? m.PersonName.Text(null, null) ?? m.PersonId ?? string.Empty).ToList(),
            o.Version, o.Replaces, o.Released, _db.EpisodeCount(id, o.Key), _db.SeasonCounts(id, o.Key))).ToList();
    }

    /// <summary>
    /// A series' or movie's home-video editions (by its <c>NitrateDb</c> id), best first. Open data,
    /// so any signed-in user may read it.
    /// </summary>
    [HttpGet("Entries/{id}/Editions")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    public ActionResult<IReadOnlyList<EditionInfo>> Editions([FromRoute] string id) =>
        _db.Editions(id).Select(e => new EditionInfo(
            e.Key, e.Rank, e.Format, e.Country, e.Regions, e.Released, e.Resolution, e.Hdr, e.AudioFormat, e.AudioChannels,
            e.Discs, e.RuntimeMinutes, e.Ordering, e.CutName.All, e.CutDescription.All)).ToList();

    /// <summary>
    /// A series' specials (by its <c>NitrateDb</c> id) in an ordering (its aired one when not given),
    /// by number, with their kind, their parts and where each falls among the episodes. Open data,
    /// so any signed-in user may read it.
    /// </summary>
    [HttpGet("Series/{id}/Specials")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    public ActionResult<IReadOnlyList<SpecialInfo>> Specials([FromRoute] string id, [FromQuery] string? ordering = null)
    {
        var key = ordering ?? _db.AiredOrdering(id);
        if (key is null)
        {
            return new List<SpecialInfo>();
        }

        return _db.Specials(id, key).Select(e => new SpecialInfo(
            e.Id, e.Number, e.Text("title").All, e.Aired, e.RuntimeMinutes, e.Kind, e.IsBonus, e.Parts ?? [], e.CutOf,
            e.Placement?.AirsBeforeSeason, e.Placement?.AirsBeforeEpisode, e.Placement?.AirsAfterSeason)).ToList();
    }

    /// <summary>Every collection, or with <paramref name="of"/> only those a title (by its <c>NitrateDb</c> id) is directly in. Open data, so any signed-in user may read it.</summary>
    [HttpGet("Collections")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    public ActionResult<IReadOnlyList<CollectionInfo>> Collections([FromQuery] string? of = null) =>
        (of is null ? _db.Collections() : _db.CollectionsOf(of)).Select(c => new CollectionInfo(
            c.Id, c.Kind, c.Text("name").All, c.Text("overview").All, c.ExternalIds,
            c.Items.Select(i => new CollectionItemInfo(i.Id, i.Type, i.Title, i.Released, i.ExternalIds)).ToList(),
            c.Orders.ToDictionary(o => o.Key, o => new CollectionOrderInfo(o.Value.Name.All, o.Value.Items), StringComparer.Ordinal))).ToList();

    /// <summary>Checks for a newer plugin and a newer database now, and installs them (the plugin runs after a restart).</summary>
    [HttpPost("Database/Update")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public async Task<ActionResult<UpdateResult>> Update(CancellationToken cancellationToken)
    {
        if (!IsAdmin())
        {
            return Forbid();
        }

        // The plugin first, so a database that needs a newer plugin finds one waiting.
        await _plugin.UpdateAsync(asked: true, cancellationToken).ConfigureAwait(false);
        return await _updater.UpdateAsync(null, cancellationToken).ConfigureAwait(false);
    }

    /// <summary>
    /// Items whose provider ids disagree, newest first: ids pointing to different entries (not
    /// matched; choose in Identify), and ids the item already had that the database has differently
    /// (left as they were).
    /// </summary>
    [HttpGet("IdNotes")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult<IReadOnlyList<IdNote>> IdNotes() => IsAdmin() ? Ok(_notes.All) : Forbid();

    /// <summary>Clears the provider id notes (the next refresh notes again whatever is still wrong).</summary>
    [HttpDelete("IdNotes")]
    [ProducesResponseType(StatusCodes.Status204NoContent)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult ClearIdNotes()
    {
        if (!IsAdmin())
        {
            return Forbid();
        }

        _notes.ClearAll();
        return NoContent();
    }

    /// <summary>Starts signing in to GitHub: returns the code to enter at the address given.</summary>
    [HttpPost("GitHub/SignIn")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public async Task<ActionResult<GitHubStatus>> SignIn(CancellationToken cancellationToken) =>
        IsAdmin() ? await _gitHub.StartSignInAsync(cancellationToken).ConfigureAwait(false) : Forbid();

    /// <summary>Signs out of GitHub.</summary>
    [HttpPost("GitHub/SignOut")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public new ActionResult<GitHubStatus> SignOut() =>
        IsAdmin() ? _gitHub.SignOut() : Forbid();

    private bool IsAdmin()
    {
        var claim = User.Claims.FirstOrDefault(c => c.Type == UserIdClaim)?.Value;
        return Guid.TryParse(claim, out var id) && _users.GetUserById(id) is { } user && user.HasPermission(PermissionKind.IsAdministrator);
    }
}

using System.Net.Mime;
using Jellyfin.Data;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Authorization;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;

namespace Nitrate.MetadataDb.Api;

/// <summary>Where the plugin stands, for the dashboard page and the Nitrate apps.</summary>
public sealed record PluginStatus(DatabaseStatus Database, GitHubStatus GitHub);

/// <summary>
/// The database and the GitHub sign-in, for server admins only: from the plugin's dashboard page,
/// and from Nitrate's admin tools. The GitHub token itself never leaves the server.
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

    /// <summary>Initializes a new instance of the <see cref="MetadataDbController"/> class.</summary>
    public MetadataDbController(IUserManager users, DatabaseUpdater updater, GitHubAuth gitHub)
    {
        _users = users;
        _updater = updater;
        _gitHub = gitHub;
    }

    /// <summary>The database in use, the last update and the GitHub sign-in.</summary>
    [HttpGet("Status")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public ActionResult<PluginStatus> Status() =>
        IsAdmin() ? new PluginStatus(_updater.Status(), _gitHub.Status()) : Forbid();

    /// <summary>Checks for a newer database now, and installs it.</summary>
    [HttpPost("Database/Update")]
    [ProducesResponseType(StatusCodes.Status200OK)]
    [ProducesResponseType(StatusCodes.Status403Forbidden)]
    public async Task<ActionResult<UpdateResult>> Update(CancellationToken cancellationToken) =>
        IsAdmin() ? await _updater.UpdateAsync(null, cancellationToken).ConfigureAwait(false) : Forbid();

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

using System.IO.Compression;
using System.Net;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.GitHub;

namespace Nitrate.MetadataDb.Database;

/// <summary>How an update ended.</summary>
[JsonConverter(typeof(JsonStringEnumConverter<UpdateOutcome>))]
public enum UpdateOutcome
{
    /// <summary>A newer database was downloaded and is in use.</summary>
    Updated,

    /// <summary>The database in use is the latest.</summary>
    UpToDate,

    /// <summary>The latest database needs a newer plugin; the one in use stays.</summary>
    NeedsNewerPlugin,

    /// <summary>Something went wrong; the one in use stays.</summary>
    Failed,
}

/// <summary>An update's outcome, and what to tell the admin.</summary>
public sealed record UpdateResult(UpdateOutcome Outcome, string Message);

/// <summary>The database in use and the last update, for the dashboard and the apps.</summary>
public sealed record DatabaseStatus(Manifest? Installed, DateTimeOffset? LastCheckedAt, UpdateResult? LastCheck, bool Updating);

/// <summary>
/// Keeps the local database up to date from the repository's latest GitHub release, through GitHub's
/// API so it works for a private repository too (with the plugin's GitHub sign-in). Every download is
/// checked against the release's manifest before it replaces the database in use.
/// </summary>
public sealed class DatabaseUpdater : IDisposable
{
    private const string ManifestAsset = "raven-metadata.json";

    /// <summary>The manifest's name in releases from before the database was called Raven Metadata DB.</summary>
    private const string FirstManifestAsset = "nitrate-metadata.json";

    /// <summary>At most this many update files in a row; a server further behind downloads the whole database.</summary>
    private const int MaxPatches = 40;

    private readonly IHttpClientFactory _http;
    private readonly PluginFiles _files;
    private readonly GitHubAuth _auth;
    private readonly Func<PluginConfiguration> _config;
    private readonly ILogger _log;
    private readonly TimeProvider _time;
    private readonly SemaphoreSlim _running = new(1, 1);

    private DateTimeOffset? _lastCheckedAt;
    private UpdateResult? _lastCheck;

    /// <summary>Initializes a new instance of the <see cref="DatabaseUpdater"/> class.</summary>
    public DatabaseUpdater(IHttpClientFactory http, PluginFiles files, GitHubAuth auth, Func<PluginConfiguration> config, ILogger<DatabaseUpdater> log, TimeProvider time)
    {
        _http = http;
        _files = files;
        _auth = auth;
        _config = config;
        _log = log;
        _time = time;
    }

    /// <summary>The database in use and the last update.</summary>
    public DatabaseStatus Status() => new(InstalledManifest(), _lastCheckedAt, _lastCheck, _running.CurrentCount == 0);

    /// <summary>The manifest of the database in use, or null if none is installed.</summary>
    public Manifest? InstalledManifest() =>
        File.Exists(_files.ManifestPath) && File.Exists(_files.DatabasePath) ? Manifest.Parse(File.ReadAllText(_files.ManifestPath)) : null;

    /// <summary>Checks the latest release and installs its database if it is newer. One update runs at a time.</summary>
    public async Task<UpdateResult> UpdateAsync(IProgress<double>? progress, CancellationToken cancellationToken)
    {
        await _running.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            UpdateResult result;
            try
            {
                result = await RunAsync(progress, cancellationToken).ConfigureAwait(false);
            }
            catch (HttpRequestException e)
            {
                _log.LogWarning(e, "GitHub could not be reached to update the database");
                result = new UpdateResult(UpdateOutcome.Failed, "GitHub could not be reached. The current database stays in use.");
            }

            if (result.Outcome is UpdateOutcome.Failed or UpdateOutcome.NeedsNewerPlugin)
            {
                _log.LogWarning("Database update: {Message}", result.Message);
            }
            else
            {
                _log.LogInformation("Database update: {Message}", result.Message);
            }

            _lastCheckedAt = _time.GetUtcNow();
            _lastCheck = result;
            progress?.Report(100);
            return result;
        }
        finally
        {
            _running.Release();
        }
    }

    /// <inheritdoc />
    public void Dispose() => _running.Dispose();

    private async Task<UpdateResult> RunAsync(IProgress<double>? progress, CancellationToken cancellationToken)
    {
        var repository = _config().Repository.Trim().Trim('/');
        var token = await _auth.AccessTokenAsync(cancellationToken).ConfigureAwait(false);

        Release? release;
        using (var response = await Send(_auth.ApiBase + "/repos/" + repository + "/releases/latest", token, "application/vnd.github+json", cancellationToken).ConfigureAwait(false))
        {
            if (response.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
            {
                return new UpdateResult(UpdateOutcome.Failed, token is null
                    ? $"No release was found in {repository}. If the repository is private, sign in with a GitHub account that can see it."
                    : $"No release was found in {repository}, or the signed-in GitHub account can't see it.");
            }

            response.EnsureSuccessStatusCode();
            release = await response.Content.ReadFromJsonAsync<Release>(cancellationToken).ConfigureAwait(false);
        }

        var manifestAsset = release is null ? null : ManifestOf(release);
        if (manifestAsset is null)
        {
            return new UpdateResult(UpdateOutcome.Failed, $"The latest release of {repository} has no {ManifestAsset}.");
        }

        string manifestJson;
        using (var response = await Send(manifestAsset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false))
        {
            response.EnsureSuccessStatusCode();
            manifestJson = await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false);
        }

        var manifest = Manifest.Parse(manifestJson);
        if (manifest is null)
        {
            return new UpdateResult(UpdateOutcome.Failed, "The latest release's manifest could not be read.");
        }

        if (manifest.SchemaVersion > MetadataDatabase.SupportedSchemaVersion)
        {
            return new UpdateResult(UpdateOutcome.NeedsNewerPlugin,
                "The latest database needs a newer version of this plugin. Update the plugin; the current database stays in use until then.");
        }

        var installed = InstalledManifest();
        if (installed is not null && installed.DatabaseSha256 == manifest.DatabaseSha256 && installed.SchemaVersion == manifest.SchemaVersion)
        {
            return new UpdateResult(UpdateOutcome.UpToDate, "The database is up to date. " + Describe(manifest));
        }

        // A patched database has the release's rows but not its bytes: compare the contents. A
        // manifest from before contents hashes is worked out from the file once.
        var installedContent = installed is null ? null : installed.ContentSha256 ?? ContentOf(_files.DatabasePath);
        if (installed is not null && installed.SchemaVersion == manifest.SchemaVersion && installedContent is not null && manifest.ContentSha256 is not null)
        {
            if (installedContent == manifest.ContentSha256)
            {
                await File.WriteAllTextAsync(_files.ManifestPath, manifestJson, cancellationToken).ConfigureAwait(false);
                return new UpdateResult(UpdateOutcome.UpToDate, "The database is up to date. " + Describe(manifest));
            }

            if (await PatchAsync(repository, token, release!, manifest, installedContent, progress, cancellationToken).ConfigureAwait(false) is { } applied)
            {
                await File.WriteAllTextAsync(_files.ManifestPath, manifestJson, cancellationToken).ConfigureAwait(false);
                return new UpdateResult(UpdateOutcome.Updated, $"Updated the database with {applied} update file(s), without downloading it whole. " + Describe(manifest));
            }
        }

        var archiveAsset = release!.Assets.FirstOrDefault(a => a.Name == manifest.File);
        if (archiveAsset is null)
        {
            return new UpdateResult(UpdateOutcome.Failed, $"The latest release has no {manifest.File}.");
        }

        progress?.Report(10);
        Directory.CreateDirectory(_files.Folder);
        var archive = Path.Combine(_files.Folder, "download.sqlite.gz");
        var database = Path.Combine(_files.Folder, "download.sqlite");
        try
        {
            using (var response = await Send(archiveAsset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false))
            {
                response.EnsureSuccessStatusCode();
                var file = File.Create(archive);
                await using (file.ConfigureAwait(false))
                {
                    await response.Content.CopyToAsync(file, cancellationToken).ConfigureAwait(false);
                }
            }

            progress?.Report(60);
            if (new FileInfo(archive).Length != manifest.Size || await Sha256(archive, cancellationToken).ConfigureAwait(false) != manifest.Sha256)
            {
                return new UpdateResult(UpdateOutcome.Failed, "The downloaded database didn't match its manifest. The current database stays in use.");
            }

            var source = File.OpenRead(archive);
            await using (source.ConfigureAwait(false))
            {
                var gzip = new GZipStream(source, CompressionMode.Decompress);
                await using (gzip.ConfigureAwait(false))
                {
                    var target = File.Create(database);
                    await using (target.ConfigureAwait(false))
                    {
                        await gzip.CopyToAsync(target, cancellationToken).ConfigureAwait(false);
                    }
                }
            }

            progress?.Report(80);
            if (new FileInfo(database).Length != manifest.DatabaseSize
                || await Sha256(database, cancellationToken).ConfigureAwait(false) != manifest.DatabaseSha256
                || MetadataDatabase.SchemaVersionOf(database) != manifest.SchemaVersion)
            {
                return new UpdateResult(UpdateOutcome.Failed, "The unpacked database didn't match its manifest. The current database stays in use.");
            }

            // Readers open the file afresh for every lookup, so the swap needs no pause.
            File.Move(database, _files.DatabasePath, overwrite: true);
            await File.WriteAllTextAsync(_files.ManifestPath, manifestJson, cancellationToken).ConfigureAwait(false);
            return new UpdateResult(UpdateOutcome.Updated, "Updated the database. " + Describe(manifest));
        }
        finally
        {
            File.Delete(archive);
            File.Delete(database);
        }
    }

    /// <summary>
    /// Brings the database in use up to <paramref name="manifest"/> with update files, following
    /// each release's back to the one whose contents the server has. Returns how many were applied,
    /// or null if that isn't possible or doesn't work out (then the whole database is downloaded).
    /// The database in use is only replaced once the patched copy's contents match the release's.
    /// </summary>
    private async Task<int?> PatchAsync(string repository, string? token, Release latest, Manifest manifest, string installedContent, IProgress<double>? progress, CancellationToken cancellationToken)
    {
        var chain = new List<(ManifestPatch Patch, Asset Asset)>();
        var current = manifest;
        var currentRelease = latest;
        List<Release>? releases = null;
        long total = 0;
        while (true)
        {
            if (current.Patch is not { } patch || currentRelease.Assets.FirstOrDefault(a => a.Name == patch.File) is not { } asset || chain.Count >= MaxPatches)
            {
                return null;
            }

            chain.Add((patch, asset));
            total += patch.Size;
            if (total > manifest.Size / 2)
            {
                return null;
            }

            if (patch.From == installedContent)
            {
                break;
            }

            if (releases is null)
            {
                using var response = await Send(_auth.ApiBase + "/repos/" + repository + "/releases?per_page=100", token, "application/vnd.github+json", cancellationToken).ConfigureAwait(false);
                if (!response.IsSuccessStatusCode)
                {
                    return null;
                }

                releases = await response.Content.ReadFromJsonAsync<List<Release>>(cancellationToken).ConfigureAwait(false) ?? [];
            }

            var at = releases.FindIndex(r => r.Id == currentRelease.Id);
            if (at < 0 || at + 1 >= releases.Count || ManifestOf(releases[at + 1]) is not { } manifestAsset)
            {
                return null;
            }

            using (var response = await Send(manifestAsset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false))
            {
                if (!response.IsSuccessStatusCode
                    || Manifest.Parse(await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false)) is not { } previous
                    || previous.ContentSha256 != patch.From)
                {
                    return null;
                }

                current = previous;
            }

            currentRelease = releases[at + 1];
        }

        progress?.Report(20);
        Directory.CreateDirectory(_files.Folder);
        var work = Path.Combine(_files.Folder, "patching.sqlite");
        try
        {
            File.Copy(_files.DatabasePath, work, overwrite: true);
            using (var connection = DatabasePatch.OpenForWriting(work))
            {
                chain.Reverse();
                foreach (var (patch, asset) in chain)
                {
                    using var response = await Send(asset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false);
                    response.EnsureSuccessStatusCode();
                    var bytes = await response.Content.ReadAsByteArrayAsync(cancellationToken).ConfigureAwait(false);
                    if (bytes.LongLength != patch.Size || Convert.ToHexStringLower(SHA256.HashData(bytes)) != patch.Sha256)
                    {
                        _log.LogWarning("An update file didn't match its manifest; downloading the whole database instead");
                        return null;
                    }

                    using var stream = new MemoryStream(bytes);
                    DatabasePatch.Apply(connection, stream, manifest.SchemaVersion);
                }

                progress?.Report(70);
                if (DatabasePatch.ContentSha256(connection) != manifest.ContentSha256)
                {
                    _log.LogWarning("The patched database didn't match the release; downloading the whole database instead");
                    return null;
                }

                // Deleted rows leave free pages behind: rewrite the file compactly, as a fresh build is.
                using var vacuum = connection.CreateCommand();
                vacuum.CommandText = "VACUUM";
                vacuum.ExecuteNonQuery();
            }

            if (MetadataDatabase.SchemaVersionOf(work) != manifest.SchemaVersion)
            {
                return null;
            }

            File.Move(work, _files.DatabasePath, overwrite: true);
            return chain.Count;
        }
        catch (Exception e) when (e is PatchException or SqliteException or HttpRequestException or IOException)
        {
            _log.LogWarning(e, "The update files could not be applied; downloading the whole database instead");
            return null;
        }
        finally
        {
            File.Delete(work);
        }
    }

    private string? ContentOf(string path)
    {
        try
        {
            return File.Exists(path) ? DatabasePatch.ContentSha256(path) : null;
        }
        catch (Exception e) when (e is SqliteException or PatchException or IOException)
        {
            _log.LogWarning(e, "The database in use could not be read to compare it with the release");
            return null;
        }
    }

    private static Asset? ManifestOf(Release release) =>
        release.Assets.FirstOrDefault(a => a.Name == ManifestAsset) ?? release.Assets.FirstOrDefault(a => a.Name == FirstManifestAsset);

    private static string Describe(Manifest manifest) =>
        $"It has {manifest.Counts.Series} series ({manifest.Counts.Episodes} episodes), {manifest.Counts.Movies} movies, {manifest.Counts.People} people and {manifest.Counts.Collections} collections.";

    private Task<HttpResponseMessage> Send(string url, string? token, string accept, CancellationToken cancellationToken) =>
        GitHubApi.SendAsync(_http, url, token, accept, cancellationToken);

    private static async Task<string> Sha256(string path, CancellationToken cancellationToken)
    {
        var stream = File.OpenRead(path);
        await using (stream.ConfigureAwait(false))
        {
            return Convert.ToHexStringLower(await SHA256.HashDataAsync(stream, cancellationToken).ConfigureAwait(false));
        }
    }

    private sealed record Release(
        [property: JsonPropertyName("id")] long Id,
        [property: JsonPropertyName("assets")] IReadOnlyList<Asset> Assets);

    private sealed record Asset(
        [property: JsonPropertyName("name")] string Name,
        [property: JsonPropertyName("url")] string Url);
}

using System.IO.Compression;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;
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
    private const string ManifestAsset = "nitrate-metadata.json";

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

        var manifestAsset = release?.Assets.FirstOrDefault(a => a.Name == ManifestAsset);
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

    private static string Describe(Manifest manifest) =>
        $"It has {manifest.Counts.Series} series ({manifest.Counts.Episodes} episodes), {manifest.Counts.Movies} movies and {manifest.Counts.People} people.";

    private async Task<HttpResponseMessage> Send(string url, string? token, string accept, CancellationToken cancellationToken)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue(accept));
        request.Headers.UserAgent.Add(GitHubApi.UserAgent);
        request.Headers.Add("X-GitHub-Api-Version", GitHubApi.ApiVersion);
        if (token is not null)
        {
            // HttpClient drops this header when GitHub redirects the download to its file storage.
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        }

        return await _http.CreateClient(GitHubApi.HttpClientName).SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
    }

    private static async Task<string> Sha256(string path, CancellationToken cancellationToken)
    {
        var stream = File.OpenRead(path);
        await using (stream.ConfigureAwait(false))
        {
            return Convert.ToHexStringLower(await SHA256.HashDataAsync(stream, cancellationToken).ConfigureAwait(false));
        }
    }

    private sealed record Release([property: JsonPropertyName("assets")] IReadOnlyList<Asset> Assets);

    private sealed record Asset(
        [property: JsonPropertyName("name")] string Name,
        [property: JsonPropertyName("url")] string Url);
}

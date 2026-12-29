using System.IO.Compression;
using System.Net;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.GitHub;

namespace Nitrate.MetadataDb.Updates;

/// <summary>How a check for a newer plugin ended.</summary>
[JsonConverter(typeof(JsonStringEnumConverter<PluginUpdateOutcome>))]
public enum PluginUpdateOutcome
{
    /// <summary>A newer version was installed; it runs after the server restarts.</summary>
    Installed,

    /// <summary>A newer version is already installed and waiting for a restart.</summary>
    Waiting,

    /// <summary>The running version is the latest.</summary>
    UpToDate,

    /// <summary>The latest version needs a newer Jellyfin.</summary>
    NeedsNewerServer,

    /// <summary>Automatic updates are switched off for this plugin (on its page under My Plugins).</summary>
    Off,

    /// <summary>Something went wrong; nothing was installed.</summary>
    Failed,
}

/// <summary>A check's outcome, and what to tell the admin.</summary>
public sealed record PluginUpdateResult(PluginUpdateOutcome Outcome, string Message);

/// <summary>The running version, one waiting for a restart, and the last check.</summary>
public sealed record PluginUpdateStatus(string Running, string? Waiting, DateTimeOffset? LastCheckedAt, PluginUpdateResult? LastCheck);

/// <summary>
/// A plugin build as the repository publishes it, in the <c>plugin</c> release's <c>plugin.json</c>
/// (written by the Build workflow).
/// </summary>
public sealed record PluginRelease(
    [property: JsonPropertyName("version")] string Version,
    [property: JsonPropertyName("file")] string File,
    [property: JsonPropertyName("size")] long Size,
    [property: JsonPropertyName("sha256")] string Sha256,
    [property: JsonPropertyName("target_abi")] string TargetAbi);

/// <summary>What the updater needs from the server it runs in.</summary>
/// <param name="PluginsFolder">The server's plugins folder.</param>
/// <param name="Running">The version of this plugin that is running.</param>
/// <param name="Server">The server's version.</param>
/// <param name="AutoUpdate">Whether automatic updates are on for this plugin (its page under My Plugins).</param>
/// <param name="NotifyRestart">Tells the server a restart is needed (the dashboard then offers one).</param>
/// <param name="InstalledName">The name the server has the running copy under (its <c>meta.json</c>).</param>
public sealed record PluginHost(string PluginsFolder, Version Running, Version Server, Func<bool> AutoUpdate, Action NotifyRestart, Func<string?> InstalledName);

/// <summary>
/// Keeps the plugin itself up to date while the repository is private, where Jellyfin's catalogs
/// can't reach it: reads the repository's <c>plugin</c> release through GitHub's API with the
/// plugin's sign-in, checks the download against <c>plugin.json</c>, and unpacks it into a new
/// versioned folder beside the running one, as Jellyfin's own installer does. Jellyfin loads the
/// newest version at the next restart and removes the older folder.
/// </summary>
public sealed class PluginUpdater : IDisposable
{
    /// <summary>The release the Build workflow keeps the latest plugin build in.</summary>
    public const string ReleaseTag = "plugin";

    private const string ReleaseManifest = "plugin.json";

    private readonly IHttpClientFactory _http;
    private readonly GitHubAuth _auth;
    private readonly Func<PluginConfiguration> _config;
    private readonly PluginHost _host;
    private readonly ILogger _log;
    private readonly TimeProvider _time;
    private readonly SemaphoreSlim _running = new(1, 1);

    private DateTimeOffset? _lastCheckedAt;
    private PluginUpdateResult? _lastCheck;

    /// <summary>Initializes a new instance of the <see cref="PluginUpdater"/> class.</summary>
    public PluginUpdater(IHttpClientFactory http, GitHubAuth auth, Func<PluginConfiguration> config, PluginHost host, ILogger<PluginUpdater> log, TimeProvider time)
    {
        _http = http;
        _auth = auth;
        _config = config;
        _host = host;
        _log = log;
        _time = time;
    }

    /// <summary>Gets the folder name Jellyfin's installer would give a version of this plugin.</summary>
    public static string FolderName(Version version) => Names.Provider + "_" + version;

    /// <summary>The running version, one waiting for a restart, and the last check.</summary>
    public PluginUpdateStatus Status() => new(_host.Running.ToString(), WaitingVersion()?.ToString(), _lastCheckedAt, _lastCheck);

    /// <summary>
    /// Checks for a newer plugin and installs it. Automatic checks respect the plugin's automatic
    /// updates switch; an admin's own check (<paramref name="asked"/>) installs regardless.
    /// </summary>
    public async Task<PluginUpdateResult> UpdateAsync(bool asked, CancellationToken cancellationToken)
    {
        await _running.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            PluginUpdateResult result;
            try
            {
                result = !asked && !_host.AutoUpdate()
                    ? new PluginUpdateResult(PluginUpdateOutcome.Off, "Automatic plugin updates are switched off for this plugin.")
                    : await RunAsync(cancellationToken).ConfigureAwait(false);
            }
            catch (Exception e) when (e is HttpRequestException or IOException or JsonException or InvalidDataException or UnauthorizedAccessException)
            {
                _log.LogWarning(e, "Could not update the Raven Metadata DB plugin");
                result = new PluginUpdateResult(PluginUpdateOutcome.Failed, "The plugin could not be updated: " + e.Message);
            }

            if (result.Outcome == PluginUpdateOutcome.Failed)
            {
                _log.LogWarning("Plugin update: {Message}", result.Message);
            }
            else
            {
                _log.LogInformation("Plugin update: {Message}", result.Message);
            }

            _lastCheckedAt = _time.GetUtcNow();
            _lastCheck = result;
            return result;
        }
        finally
        {
            _running.Release();
        }
    }

    /// <inheritdoc />
    public void Dispose() => _running.Dispose();

    private async Task<PluginUpdateResult> RunAsync(CancellationToken cancellationToken)
    {
        var repository = _config().Repository.Trim().Trim('/');
        var token = await _auth.AccessTokenAsync(cancellationToken).ConfigureAwait(false);

        Release? release;
        using (var response = await GitHubApi.SendAsync(_http, _auth.ApiBase + "/repos/" + repository + "/releases/tags/" + ReleaseTag, token, "application/vnd.github+json", cancellationToken).ConfigureAwait(false))
        {
            if (response.StatusCode is HttpStatusCode.NotFound or HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden)
            {
                return new PluginUpdateResult(PluginUpdateOutcome.Failed, token is null
                    ? $"No plugin release was found in {repository}. If the repository is private, sign in with a GitHub account that can see it."
                    : $"No plugin release was found in {repository}, or the signed-in GitHub account can't see it.");
            }

            response.EnsureSuccessStatusCode();
            release = await response.Content.ReadFromJsonAsync<Release>(cancellationToken).ConfigureAwait(false);
        }

        var manifestAsset = release?.Assets.FirstOrDefault(a => a.Name == ReleaseManifest);
        if (manifestAsset is null)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.Failed, $"The plugin release has no {ReleaseManifest}.");
        }

        PluginRelease? latest;
        using (var response = await GitHubApi.SendAsync(_http, manifestAsset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false))
        {
            response.EnsureSuccessStatusCode();
            latest = JsonSerializer.Deserialize<PluginRelease>(await response.Content.ReadAsStringAsync(cancellationToken).ConfigureAwait(false));
        }

        if (latest is null || !Version.TryParse(latest.Version, out var version) || !Version.TryParse(latest.TargetAbi, out var targetAbi)
            || string.IsNullOrEmpty(latest.Sha256) || latest.Size <= 0)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.Failed, $"The plugin release's {ReleaseManifest} could not be read.");
        }

        if (version <= _host.Running)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.UpToDate, $"The plugin is up to date (version {_host.Running}).");
        }

        if (WaitingVersion() is { } waiting && waiting >= version)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.Waiting, $"Version {waiting} is installed and starts after the server restarts.");
        }

        if (targetAbi > _host.Server)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.NeedsNewerServer, $"Version {version} needs Jellyfin {targetAbi} or newer; this server runs {_host.Server}.");
        }

        var asset = release!.Assets.FirstOrDefault(a => a.Name == latest.File);
        if (asset is null)
        {
            return new PluginUpdateResult(PluginUpdateOutcome.Failed, $"The plugin release has no {latest.File}.");
        }

        var target = Path.Combine(_host.PluginsFolder, FolderName(version));
        var unpacking = target + ".partial";
        var archive = target + ".zip.partial";
        try
        {
            using (var response = await GitHubApi.SendAsync(_http, asset.Url, token, "application/octet-stream", cancellationToken).ConfigureAwait(false))
            {
                response.EnsureSuccessStatusCode();
                var file = File.Create(archive);
                await using (file.ConfigureAwait(false))
                {
                    await response.Content.CopyToAsync(file, cancellationToken).ConfigureAwait(false);
                }
            }

            if (new FileInfo(archive).Length != latest.Size || await Sha256(archive, cancellationToken).ConfigureAwait(false) != latest.Sha256.ToLowerInvariant())
            {
                return new PluginUpdateResult(PluginUpdateOutcome.Failed, $"The download of version {version} didn't match {ReleaseManifest}. Nothing was installed.");
            }

            if (Directory.Exists(unpacking))
            {
                Directory.Delete(unpacking, recursive: true);
            }

            // Refuses entries that would land outside the folder.
            ZipFile.ExtractToDirectory(archive, unpacking);
            if (ReadMeta(unpacking) is not { } meta || meta.Id != Plugin.PluginId || meta.Version != version
                || !File.Exists(Path.Combine(unpacking, typeof(Plugin).Assembly.GetName().Name + ".dll")))
            {
                return new PluginUpdateResult(PluginUpdateOutcome.Failed, $"The download of version {version} isn't this plugin. Nothing was installed.");
            }

            ShareName(unpacking);
            if (Directory.Exists(target))
            {
                Directory.Delete(target, recursive: true);
            }

            Directory.Move(unpacking, target);
            _host.NotifyRestart();
            return new PluginUpdateResult(PluginUpdateOutcome.Installed, $"Installed version {version}; it starts after the server restarts.");
        }
        finally
        {
            File.Delete(archive);
            if (Directory.Exists(unpacking))
            {
                Directory.Delete(unpacking, recursive: true);
            }
        }
    }

    /// <summary>
    /// Gives the unpacked version the running copy's name, so that Jellyfin takes the two for versions of
    /// one plugin at the next start, and keeps only the newer (<see cref="Names.First"/>).
    /// </summary>
    private void ShareName(string folder)
    {
        var path = Path.Combine(folder, "meta.json");
        if (_host.InstalledName() is { Length: > 0 } name && JsonNode.Parse(File.ReadAllText(path)) is JsonObject meta)
        {
            meta["name"] = name;
            File.WriteAllText(path, meta.ToJsonString());
        }
    }

    /// <summary>The newest installed version newer than the running one (waiting for a restart), if any.</summary>
    private Version? WaitingVersion()
    {
        if (!Directory.Exists(_host.PluginsFolder))
        {
            return null;
        }

        return Directory.EnumerateDirectories(_host.PluginsFolder)
            .Where(d => !d.EndsWith(".partial", StringComparison.Ordinal))
            .Select(ReadMeta)
            .Where(m => m is not null && m.Id == Plugin.PluginId && m.Version > _host.Running)
            .Select(m => m!.Version)
            .DefaultIfEmpty()
            .Max();
    }

    private static Meta? ReadMeta(string folder)
    {
        var path = Path.Combine(folder, "meta.json");
        if (!File.Exists(path))
        {
            return null;
        }

        try
        {
            using var json = JsonDocument.Parse(File.ReadAllText(path));
            var root = json.RootElement;
            return root.TryGetProperty("guid", out var guid) && Guid.TryParse(guid.GetString(), out var id)
                && root.TryGetProperty("version", out var v) && Version.TryParse(v.GetString(), out var version)
                ? new Meta(id, version)
                : null;
        }
        catch (Exception e) when (e is JsonException or IOException or InvalidOperationException)
        {
            return null;
        }
    }

    private static async Task<string> Sha256(string path, CancellationToken cancellationToken)
    {
        var stream = File.OpenRead(path);
        await using (stream.ConfigureAwait(false))
        {
            return Convert.ToHexStringLower(await SHA256.HashDataAsync(stream, cancellationToken).ConfigureAwait(false));
        }
    }

    private sealed record Meta(Guid Id, Version Version);

    private sealed record Release([property: JsonPropertyName("assets")] IReadOnlyList<Asset> Assets);

    private sealed record Asset(
        [property: JsonPropertyName("name")] string Name,
        [property: JsonPropertyName("url")] string Url);
}

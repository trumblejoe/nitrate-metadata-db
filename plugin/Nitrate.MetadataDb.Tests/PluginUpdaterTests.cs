using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using Microsoft.Extensions.Logging.Abstractions;
using Nitrate.MetadataDb.Updates;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public sealed class PluginUpdaterTests : IDisposable
{
    private const string Release = "https://api.test/repos/owner/repo/releases/tags/plugin";
    private const string ManifestUrl = "https://api.test/repos/owner/repo/releases/assets/11";
    private const string ZipUrl = "https://api.test/repos/owner/repo/releases/assets/12";

    private readonly TempFolder _folder = new();
    private readonly AuthSetup _setup;
    private readonly string _plugins;
    private readonly Version _running = new(0, 1, 0, 40);
    private bool _autoUpdate = true;
    private int _restartNotices;
    private string _version = "0.1.0.45";
    private string _targetAbi = "12.4.0.0";
    private byte[] _zip;
    private string? _sha;
    private readonly PluginUpdater _updater;

    public PluginUpdaterTests()
    {
        _setup = new AuthSetup(_folder.Path);
        _plugins = Path.Combine(_folder.Path, "plugins");
        Directory.CreateDirectory(Path.Combine(_plugins, "Nitrate Metadata DB"));
        File.WriteAllText(Path.Combine(_plugins, "Nitrate Metadata DB", "meta.json"), Meta("0.1.0.40"));
        _zip = Package(_version);
        _updater = Updater();
        _setup.Http
            .OnJson(HttpMethod.Get, Release, """{"assets":[{"name":"plugin.json","url":"https://api.test/repos/owner/repo/releases/assets/11"},{"name":"nitrate-metadata-db-plugin.zip","url":"https://api.test/repos/owner/repo/releases/assets/12"}]}""")
            .On(HttpMethod.Get, ManifestUrl, (_, _) => FakeHttp.Json(
                $$"""{"version":"{{_version}}","file":"nitrate-metadata-db-plugin.zip","size":{{_zip.Length}},"sha256":"{{_sha ?? Convert.ToHexStringLower(SHA256.HashData(_zip))}}","target_abi":"{{_targetAbi}}"}"""))
            .On(HttpMethod.Get, ZipUrl, (_, _) => FakeHttp.Bytes(_zip));
    }

    public void Dispose()
    {
        _updater.Dispose();
        _setup.Dispose();
        _folder.Dispose();
    }

    [Fact]
    public async Task InstallsANewerVersionBesideTheRunningOneThenWaitsForARestart()
    {
        var result = await _updater.UpdateAsync(asked: false, default);

        Assert.Equal(PluginUpdateOutcome.Installed, result.Outcome);
        var installed = Path.Combine(_plugins, "Raven Metadata DB_0.1.0.45");
        Assert.True(File.Exists(Path.Combine(installed, "Nitrate.MetadataDb.dll")));
        Assert.True(File.Exists(Path.Combine(_plugins, "Nitrate Metadata DB", "meta.json")), "the running copy stays until Jellyfin restarts");
        Assert.Equal(["Nitrate Metadata DB", "Raven Metadata DB_0.1.0.45"], Directory.GetDirectories(_plugins).Select(Path.GetFileName).Order());
        Assert.Empty(Directory.GetFiles(_plugins));
        // Named as the running copy, so that Jellyfin keeps only the newer at the next start.
        Assert.Contains("\"name\":\"Raven Metadata DB\"", File.ReadAllText(Path.Combine(installed, "meta.json")), StringComparison.Ordinal);
        Assert.Equal(1, _restartNotices);
        Assert.Equal("0.1.0.45", _updater.Status().Waiting);

        var again = await _updater.UpdateAsync(asked: false, default);
        Assert.Equal(PluginUpdateOutcome.Waiting, again.Outcome);
        Assert.DoesNotContain(_setup.Http.Requests.Skip(3), r => r.Request.RequestUri!.ToString() == ZipUrl);
    }

    [Fact]
    public async Task FindsTheRunningVersionUpToDate()
    {
        _version = "0.1.0.40";
        Assert.Equal(PluginUpdateOutcome.UpToDate, (await _updater.UpdateAsync(asked: false, default)).Outcome);
        Assert.Null(_updater.Status().Waiting);
    }

    [Fact]
    public async Task RejectsADownloadThatDoesNotMatchPluginJson()
    {
        _sha = new string('0', 64);
        var result = await _updater.UpdateAsync(asked: false, default);
        Assert.Equal(PluginUpdateOutcome.Failed, result.Outcome);
        Assert.Equal(["Nitrate Metadata DB"], Directory.GetDirectories(_plugins).Select(Path.GetFileName));
        Assert.Empty(Directory.GetFiles(_plugins));
        Assert.Equal(0, _restartNotices);
    }

    [Fact]
    public async Task RejectsAPackageForAnotherPlugin()
    {
        _zip = Package(_version, guid: Guid.NewGuid());
        var result = await _updater.UpdateAsync(asked: false, default);
        Assert.Equal(PluginUpdateOutcome.Failed, result.Outcome);
        Assert.Contains("isn't this plugin", result.Message, StringComparison.Ordinal);
        Assert.Equal(["Nitrate Metadata DB"], Directory.GetDirectories(_plugins).Select(Path.GetFileName));
    }

    [Fact]
    public async Task RejectsAPackageWhoseFilesWouldLandOutsideItsFolder()
    {
        _zip = Package(_version, extra: "../escaped.txt");
        var result = await _updater.UpdateAsync(asked: false, default);
        Assert.Equal(PluginUpdateOutcome.Failed, result.Outcome);
        Assert.False(File.Exists(Path.Combine(_plugins, "escaped.txt")));
        Assert.Equal(["Nitrate Metadata DB"], Directory.GetDirectories(_plugins).Select(Path.GetFileName));
    }

    [Fact]
    public async Task LeavesAVersionForANewerJellyfinAlone()
    {
        _targetAbi = "99.0.0.0";
        Assert.Equal(PluginUpdateOutcome.NeedsNewerServer, (await _updater.UpdateAsync(asked: false, default)).Outcome);
        Assert.Equal(["Nitrate Metadata DB"], Directory.GetDirectories(_plugins).Select(Path.GetFileName));
    }

    [Fact]
    public async Task AutomaticChecksRespectTheSwitchButAnAdminsCheckInstalls()
    {
        _autoUpdate = false;
        Assert.Equal(PluginUpdateOutcome.Off, (await _updater.UpdateAsync(asked: false, default)).Outcome);
        Assert.Empty(_setup.Http.Requests);
        Assert.Equal(PluginUpdateOutcome.Installed, (await _updater.UpdateAsync(asked: true, default)).Outcome);
    }

    [Fact]
    public async Task SaysWhenThereIsNoPluginRelease()
    {
        _setup.Http.OnJson(HttpMethod.Get, Release, """{"message":"Not Found"}""", System.Net.HttpStatusCode.NotFound);
        var result = await _updater.UpdateAsync(asked: false, default);
        Assert.Equal(PluginUpdateOutcome.Failed, result.Outcome);
        Assert.Contains("No plugin release", result.Message, StringComparison.Ordinal);
    }

    private PluginUpdater Updater() => new(
        _setup.Http, _setup.Auth, () => _setup.Config,
        new PluginHost(_plugins, _running, new Version(12, 4, 0, 0), () => _autoUpdate, () => _restartNotices++, () => "Raven Metadata DB"),
        NullLogger<PluginUpdater>.Instance, _setup.Time);

    private static string Meta(string version, Guid? guid = null) =>
        $$"""{"guid":"{{guid ?? Plugin.PluginId}}","name":"Nitrate Metadata DB","version":"{{version}}","targetAbi":"12.4.0.0"}""";

    private static byte[] Package(string version, Guid? guid = null, string? extra = null)
    {
        using var memory = new MemoryStream();
        using (var zip = new ZipArchive(memory, ZipArchiveMode.Create, leaveOpen: true))
        {
            void Add(string name, string text)
            {
                using var writer = new StreamWriter(zip.CreateEntry(name).Open(), Encoding.UTF8);
                writer.Write(text);
            }

            Add("meta.json", Meta(version, guid));
            Add("Nitrate.MetadataDb.dll", "not really a DLL");
            if (extra is not null)
            {
                Add(extra, "outside");
            }
        }

        return memory.ToArray();
    }
}

using System.Net;
using System.Text.Json.Nodes;
using Microsoft.Extensions.Logging.Abstractions;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public sealed class DatabaseUpdaterTests : IDisposable
{
    private const string Latest = "https://api.test/repos/owner/repo/releases/latest";
    private const string ManifestUrl = "https://api.test/repos/owner/repo/releases/assets/1";
    private const string ArchiveUrl = "https://api.test/repos/owner/repo/releases/assets/2";

    private readonly TempFolder _folder = new();
    private readonly AuthSetup _setup;
    private readonly PluginFiles _files;
    private readonly DatabaseUpdater _updater;
    private string _manifest = File.ReadAllText(Example.Fixture("nitrate-metadata.json"));
    private byte[] _archive = File.ReadAllBytes(Example.Fixture("nitrate-metadata.sqlite.gz"));

    public DatabaseUpdaterTests()
    {
        _setup = new AuthSetup(_folder.Path);
        _files = new PluginFiles(Path.Combine(_folder.Path, "plugin"));
        _updater = new DatabaseUpdater(_setup.Http, _files, _setup.Auth, () => _setup.Config, NullLogger<DatabaseUpdater>.Instance, _setup.Time);
        _setup.Http
            .OnJson(HttpMethod.Get, Latest, """{"assets":[{"name":"nitrate-metadata.json","url":"https://api.test/repos/owner/repo/releases/assets/1"},{"name":"nitrate-metadata.sqlite.gz","url":"https://api.test/repos/owner/repo/releases/assets/2"}]}""")
            .On(HttpMethod.Get, ManifestUrl, (_, _) => FakeHttp.Json(_manifest))
            .On(HttpMethod.Get, ArchiveUrl, (_, _) => FakeHttp.Bytes(_archive));
    }

    public void Dispose()
    {
        _updater.Dispose();
        _setup.Dispose();
        _folder.Dispose();
    }

    [Fact]
    public async Task InstallsTheLatestDatabaseThenFindsItUpToDate()
    {
        var first = await _updater.UpdateAsync(null, default);
        Assert.Equal(UpdateOutcome.Updated, first.Outcome);
        Assert.Contains("1 series (4 episodes)", first.Message, StringComparison.Ordinal);
        Assert.Equal(File.ReadAllBytes(Example.Fixture("nitrate-metadata.sqlite")), File.ReadAllBytes(_files.DatabasePath));
        Assert.NotNull(new MetadataDatabase(_files.DatabasePath).Series(Example.Series));
        Assert.Equal(1, _updater.Status().Installed?.Counts.Series);
        Assert.Equal(["nitrate-metadata.json", "nitrate-metadata.sqlite"], Directory.GetFiles(_files.Folder).Select(Path.GetFileName).Order());

        var second = await _updater.UpdateAsync(null, default);
        Assert.Equal(UpdateOutcome.UpToDate, second.Outcome);
        Assert.DoesNotContain(_setup.Http.Requests.Skip(4), r => r.Request.RequestUri!.ToString() == ArchiveUrl);
        Assert.Equal(second, _updater.Status().LastCheck);
    }

    [Fact]
    public async Task RejectsADownloadThatDoesNotMatchItsManifest()
    {
        _archive = _archive.ToArray();
        _archive[^10] ^= 0xFF;

        var result = await _updater.UpdateAsync(null, default);

        Assert.Equal(UpdateOutcome.Failed, result.Outcome);
        Assert.False(File.Exists(_files.DatabasePath));
        Assert.Empty(Directory.GetFiles(_files.Folder));
    }

    [Fact]
    public async Task KeepsTheCurrentDatabaseWhenTheLatestNeedsANewerPlugin()
    {
        var manifest = JsonNode.Parse(_manifest)!;
        manifest["schema_version"] = MetadataDatabase.SupportedSchemaVersion + 1;
        _manifest = manifest.ToJsonString();

        var result = await _updater.UpdateAsync(null, default);

        Assert.Equal(UpdateOutcome.NeedsNewerPlugin, result.Outcome);
        Assert.False(File.Exists(_files.DatabasePath));
    }

    [Fact]
    public async Task ExplainsThatAPrivateRepositoryNeedsSigningIn()
    {
        _setup.Http.OnJson(HttpMethod.Get, Latest, """{"message":"Not Found"}""", HttpStatusCode.NotFound);

        var result = await _updater.UpdateAsync(null, default);

        Assert.Equal(UpdateOutcome.Failed, result.Outcome);
        Assert.Contains("sign in", result.Message, StringComparison.Ordinal);
    }

    [Fact]
    public async Task SendsTheGitHubSignInWhenThereIsOne()
    {
        _setup.Store.Save(new StoredToken("someone", "token-123", null, null, null));

        await _updater.UpdateAsync(null, default);

        Assert.All(_setup.Http.Requests, r => Assert.Equal("Bearer token-123", r.Request.Headers.Authorization?.ToString()));
        Assert.All(_setup.Http.Requests, r => Assert.StartsWith("Nitrate-Metadata-DB-Plugin/", r.Request.Headers.UserAgent.ToString(), StringComparison.Ordinal));
    }
}

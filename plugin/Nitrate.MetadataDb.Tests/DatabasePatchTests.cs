using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.Logging.Abstractions;
using Nitrate.MetadataDb.Database;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>Update files: applied to an older copy of the database, the contents come out as the release's.</summary>
public sealed class DatabasePatchTests : IDisposable
{
    private const string Movie = "mv-8f2h4j6k";
    private const string Latest = "https://api.test/repos/owner/repo/releases/latest";
    private const string ArchiveUrl = "https://api.test/repos/owner/repo/releases/assets/2";
    private const string PatchUrl = "https://api.test/repos/owner/repo/releases/assets/3";

    private readonly TempFolder _folder = new();
    private readonly string _release = Example.Fixture("nitrate-metadata.sqlite");
    private readonly string _manifest = File.ReadAllText(Example.Fixture("nitrate-metadata.json"));

    public void Dispose() => _folder.Dispose();

    private string ReleaseContent => JsonNode.Parse(_manifest)!["content_sha256"]!.GetValue<string>();

    /// <summary>A copy of the release as an older release was: a movie's runtime, a premise and the series' search titles differ.</summary>
    private string Older()
    {
        var path = Path.Combine(_folder.Path, "older.sqlite");
        File.Copy(_release, path, overwrite: true);
        using var c = DatabasePatch.OpenForWriting(path);
        using var command = c.CreateCommand();
        command.CommandText = $"""
            UPDATE movies SET runtime_minutes = 1 WHERE id = '{Movie}';
            DELETE FROM texts WHERE entity_id = '{Example.Series}' AND field = 'premise';
            DELETE FROM search WHERE entity_id = '{Example.Series}';
            INSERT INTO search VALUES ('{Example.Series}', 'en', 'An old title');
            """;
        command.ExecuteNonQuery();
        return path;
    }

    private JsonArray Rows(string sql)
    {
        using var c = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = _release, Mode = SqliteOpenMode.ReadOnly, Pooling = false }.ToString());
        c.Open();
        using var command = c.CreateCommand();
        command.CommandText = sql;
        using var r = command.ExecuteReader();
        var rows = new JsonArray();
        while (r.Read())
        {
            var row = new JsonArray();
            for (var i = 0; i < r.FieldCount; i++)
            {
                row.Add(r.GetValue(i) switch { long n => JsonValue.Create(n), string s => JsonValue.Create(s), _ => null });
            }

            rows.Add(row);
        }

        return rows;
    }

    private static JsonArray Names(params string[] names) => new(names.Select(n => (JsonNode)JsonValue.Create(n)!).ToArray());

    /// <summary>The update file from <see cref="Older"/> to the release, as the repository's tools write it.</summary>
    private JsonObject PatchBody(string from) => new()
    {
        ["schema_version"] = MetadataDatabase.SupportedSchemaVersion,
        ["from"] = from,
        ["to"] = ReleaseContent,
        ["tables"] = new JsonArray(
            new JsonObject
            {
                ["name"] = "movies",
                ["columns"] = Names("id", "original_language", "year", "runtime_minutes", "homepage", "collection"),
                ["key"] = Names("id"),
                ["delete"] = new JsonArray(Names(Movie)),
                ["insert"] = Rows($"SELECT * FROM movies WHERE id = '{Movie}'"),
            },
            new JsonObject
            {
                ["name"] = "search",
                ["columns"] = Names("entity_id", "lang", "text"),
                ["replace_by"] = "entity_id",
                ["replace"] = Names(Example.Series),
                ["insert"] = Rows($"SELECT * FROM search WHERE entity_id = '{Example.Series}' ORDER BY 1, 2, 3"),
            },
            new JsonObject
            {
                ["name"] = "texts",
                ["columns"] = Names("entity_id", "field", "lang", "value"),
                ["key"] = Names("entity_id", "field", "lang"),
                ["delete"] = new JsonArray(),
                ["insert"] = Rows($"SELECT * FROM texts WHERE entity_id = '{Example.Series}' AND field = 'premise'"),
            }),
    };

    private static byte[] Gzipped(JsonNode body)
    {
        using var output = new MemoryStream();
        using (var gzip = new GZipStream(output, CompressionLevel.Optimal, leaveOpen: true))
        {
            gzip.Write(Encoding.UTF8.GetBytes(body.ToJsonString()));
        }

        return output.ToArray();
    }

    [Fact]
    public void TheContentsHashIsTheOneTheToolsWorkOut()
    {
        Assert.Equal(ReleaseContent, DatabasePatch.ContentSha256(_release));
        Assert.NotEqual(ReleaseContent, DatabasePatch.ContentSha256(Older()));
    }

    [Fact]
    public void AnUpdateFileBringsAnOlderCopyToTheRelease()
    {
        var older = Older();
        using var c = DatabasePatch.OpenForWriting(older);
        DatabasePatch.Apply(c, new MemoryStream(Gzipped(PatchBody(DatabasePatch.ContentSha256(c)))), MetadataDatabase.SupportedSchemaVersion);

        Assert.Equal(ReleaseContent, DatabasePatch.ContentSha256(c));
    }

    [Theory]
    [InlineData("name", "sqlite_master")]
    [InlineData("name", "movies; DROP TABLE texts")]
    [InlineData("key", "original_language")]
    [InlineData("columns", "id")]
    public void AnUpdateFileThatDoesNotFitChangesNothing(string field, string value)
    {
        var older = Older();
        using var c = DatabasePatch.OpenForWriting(older);
        var before = DatabasePatch.ContentSha256(c);
        var body = PatchBody(before);
        var movies = body["tables"]![0]!;
        // Applied after the search's replacement, so a refusal must undo that too.
        body["tables"] = new JsonArray(body["tables"]![1]!.DeepClone(), movies.DeepClone());
        body["tables"]![1]![field] = field == "name" ? value : Names(value);

        Assert.Throws<PatchException>(() => DatabasePatch.Apply(c, new MemoryStream(Gzipped(body)), MetadataDatabase.SupportedSchemaVersion));
        Assert.Equal(before, DatabasePatch.ContentSha256(c));
    }

    [Fact]
    public void AnUpdateFileForAnotherSchemaIsRefused()
    {
        using var c = DatabasePatch.OpenForWriting(Older());
        var body = PatchBody("x");
        body["schema_version"] = 1;
        Assert.Throws<PatchException>(() => DatabasePatch.Apply(c, new MemoryStream(Gzipped(body)), MetadataDatabase.SupportedSchemaVersion));
    }

    private sealed class Server : IDisposable
    {
        private readonly TempFolder _folder;

        public Server(TempFolder folder)
        {
            _folder = folder;
            Setup = new AuthSetup(folder.Path);
            Files = new PluginFiles(Path.Combine(folder.Path, "plugin"));
            Updater = new DatabaseUpdater(Setup.Http, Files, Setup.Auth, () => Setup.Config, NullLogger<DatabaseUpdater>.Instance, Setup.Time);
        }

        public AuthSetup Setup { get; }

        public PluginFiles Files { get; }

        public DatabaseUpdater Updater { get; }

        public void Dispose()
        {
            Updater.Dispose();
            Setup.Dispose();
        }
    }

    /// <summary>A server with <see cref="Older"/> installed (its manifest from before contents hashes), and a release with an update file from it.</summary>
    private Server WithOlderInstalled(byte[] patch, out string olderContent)
    {
        var server = new Server(_folder);
        var older = Older();
        olderContent = DatabasePatch.ContentSha256(older);
        Directory.CreateDirectory(server.Files.Folder);
        File.Copy(older, server.Files.DatabasePath);
        var installed = JsonNode.Parse(_manifest)!.AsObject();
        installed.Remove("content_sha256");
        installed["database_sha256"] = "older";
        File.WriteAllText(server.Files.ManifestPath, installed.ToJsonString());

        var latest = JsonNode.Parse(_manifest)!;
        latest["patch"] = new JsonObject
        {
            ["file"] = "nitrate-metadata.patch.json.gz",
            ["size"] = patch.Length,
            ["sha256"] = Convert.ToHexStringLower(SHA256.HashData(patch)),
            ["from"] = olderContent,
        };
        var manifest = latest.ToJsonString();
        server.Setup.Http
            .OnJson(HttpMethod.Get, Latest, """{"id":7,"assets":[{"name":"nitrate-metadata.json","url":"https://api.test/repos/owner/repo/releases/assets/1"},{"name":"nitrate-metadata.sqlite.gz","url":"https://api.test/repos/owner/repo/releases/assets/2"},{"name":"nitrate-metadata.patch.json.gz","url":"https://api.test/repos/owner/repo/releases/assets/3"}]}""")
            .On(HttpMethod.Get, "https://api.test/repos/owner/repo/releases/assets/1", (_, _) => FakeHttp.Json(manifest))
            .On(HttpMethod.Get, ArchiveUrl, (_, _) => FakeHttp.Bytes(File.ReadAllBytes(Example.Fixture("nitrate-metadata.sqlite.gz"))))
            .On(HttpMethod.Get, PatchUrl, (_, _) => FakeHttp.Bytes(patch));
        return server;
    }

    [Fact]
    public async Task TheUpdaterPatchesInsteadOfDownloadingTheWholeDatabase()
    {
        var olderContent = DatabasePatch.ContentSha256(Older());
        using var server = WithOlderInstalled(Gzipped(PatchBody(olderContent)), out _);

        var result = await server.Updater.UpdateAsync(null, default);

        Assert.Equal(UpdateOutcome.Updated, result.Outcome);
        Assert.Contains("1 update file", result.Message, StringComparison.Ordinal);
        Assert.DoesNotContain(server.Setup.Http.Requests, r => r.Request.RequestUri!.ToString() == ArchiveUrl);
        Assert.Equal(ReleaseContent, DatabasePatch.ContentSha256(server.Files.DatabasePath));
        Assert.Equal(["nitrate-metadata.json", "nitrate-metadata.sqlite"], Directory.GetFiles(server.Files.Folder).Select(Path.GetFileName).Order());

        var again = await server.Updater.UpdateAsync(null, default);
        Assert.Equal(UpdateOutcome.UpToDate, again.Outcome);
    }

    [Fact]
    public async Task AnUpdateFileThatGoesWrongFallsBackToTheWholeDatabase()
    {
        var olderContent = DatabasePatch.ContentSha256(Older());
        var body = PatchBody(olderContent);
        body["tables"]!.AsArray().RemoveAt(2); // the premise is left out: the result won't match the release
        using var server = WithOlderInstalled(Gzipped(body), out _);

        var result = await server.Updater.UpdateAsync(null, default);

        Assert.Equal(UpdateOutcome.Updated, result.Outcome);
        Assert.Contains(server.Setup.Http.Requests, r => r.Request.RequestUri!.ToString() == ArchiveUrl);
        Assert.Equal(File.ReadAllBytes(_release), File.ReadAllBytes(server.Files.DatabasePath));
        Assert.Equal(["nitrate-metadata.json", "nitrate-metadata.sqlite"], Directory.GetFiles(server.Files.Folder).Select(Path.GetFileName).Order());
    }
}

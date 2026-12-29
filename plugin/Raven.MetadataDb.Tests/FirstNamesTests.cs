using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using Jellyfin.Database.Implementations;
using Jellyfin.Database.Implementations.Entities;
using Jellyfin.Database.Implementations.Locking;
using MediaBrowser.Common.Configuration;
using Microsoft.Data.Sqlite;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Logging.Abstractions;
using Xunit;

namespace Raven.MetadataDb.Tests;

/// <summary>What was kept under the plugin's first name is carried over whole (FirstNames, IdsRenamed).</summary>
public sealed class FirstNamesTests : IDisposable
{
    private readonly TempFolder _root = new();

    public void Dispose() => _root.Dispose();

    private string At(params string[] path) => Path.Combine([_root.Path, .. path]);

    private void Put(string text, params string[] path)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(At(path))!);
        File.WriteAllText(At(path), text);
    }

    private static string TaskFile(string name) => new Guid(MD5.HashData(Encoding.Unicode.GetBytes(name))).ToString("D") + ".js";

    private void Move() => FirstNames.Move(
        Fake.Of<IApplicationPaths>(name => name switch
        {
            "get_DataPath" => At("data"),
            "get_ConfigurationDirectoryPath" => At("config"),
            "get_PluginConfigurationsPath" => At("configurations"),
            _ => null,
        }),
        typeof(Plugin).Assembly);

    [Fact]
    public void TheDatabaseSignInSettingsAndScheduleMoveOnce()
    {
        Put("db", "data", "nitrate-metadata-db", "nitrate-metadata.sqlite");
        Put("manifest", "data", "nitrate-metadata-db", "nitrate-metadata.json");
        Put("token", "data", "nitrate-metadata-db", "github.json");
        Put("<PluginConfiguration />", "configurations", "Nitrate.MetadataDb.xml");
        Put("weekly", "config", "ScheduledTasks", TaskFile("Nitrate.MetadataDb.Database.UpdateDatabaseTask"));
        Assert.Equal("nitrate-metadata-db", Path.GetFileName(PluginFiles.FolderIn(At("data"))));

        Move();
        Move();

        var files = new PluginFiles(PluginFiles.FolderIn(At("data")));
        Assert.Equal("raven-metadata-db", Path.GetFileName(files.Folder));
        Assert.Equal("db", File.ReadAllText(files.DatabasePath));
        Assert.Equal("manifest", File.ReadAllText(files.ManifestPath));
        Assert.Equal("token", File.ReadAllText(files.GitHubTokenPath));
        Assert.True(File.Exists(At("configurations", "Raven.MetadataDb.xml")));
        Assert.Equal("weekly", File.ReadAllText(At("config", "ScheduledTasks", TaskFile("Raven.MetadataDb.Database.UpdateDatabaseTask"))));
        Assert.DoesNotContain(Directory.EnumerateFileSystemEntries(_root.Path, "*", SearchOption.AllDirectories), f => Path.GetFileName(f).Contains("nitrate", StringComparison.OrdinalIgnoreCase));
    }

    [Fact]
    public async Task ItemsIdsGetTheirKeysNow()
    {
        using var connection = new SqliteConnection("Data Source=:memory:;Foreign Keys=False");
        connection.Open();
        var server = new Server(connection);
        var (series, both) = (Guid.NewGuid(), Guid.NewGuid());
        using (var db = server.CreateDbContext())
        {
            db.Database.EnsureCreated();
            void Id(Guid item, string key, string value) => db.BaseItemProviders.Add(new BaseItemProvider { ItemId = item, Item = null!, ProviderId = key, ProviderValue = value });
            db.BaseItems.Add(new BaseItemEntity { Id = series, Type = "Series" });
            db.BaseItems.Add(new BaseItemEntity { Id = both, Type = "Series" });
            Id(series, "NitrateDb", "tv-1");
            Id(series, "NitrateDbOrder", "netflix");
            Id(series, "Tvdb", "5");
            Id(both, "NitrateDb", "tv-old");
            Id(both, "RavenDb", "tv-new");
            db.SaveChanges();
        }

        await new IdsRenamed(server, NullLogger<IdsRenamed>.Instance).StartAsync(default);

        using var now = server.CreateDbContext();
        Assert.Equal(["RavenDb=tv-1", "RavenDb=tv-new", "RavenDbOrder=netflix", "Tvdb=5"], now.BaseItemProviders.AsEnumerable().Select(p => p.ProviderId + "=" + p.ProviderValue).Order(StringComparer.Ordinal));
    }

    private sealed class Server(SqliteConnection connection) : IDbContextFactory<JellyfinDbContext>
    {
        public JellyfinDbContext CreateDbContext() => new(
            new DbContextOptionsBuilder<JellyfinDbContext>().UseSqlite(connection).Options,
            NullLogger<JellyfinDbContext>.Instance,
            Fake.Of<IJellyfinDatabaseProvider>(_ => null),
            new NoLockBehavior(NullLogger<NoLockBehavior>.Instance));
    }

    public class Fake : DispatchProxy
    {
        private Func<string, object?> _answer = _ => null;

        public static T Of<T>(Func<string, object?> answer)
            where T : class
        {
            var proxy = Create<T, Fake>();
            (proxy as Fake)!._answer = answer;
            return proxy;
        }

        protected override object? Invoke(MethodInfo? method, object?[]? args) => _answer(method!.Name);
    }
}

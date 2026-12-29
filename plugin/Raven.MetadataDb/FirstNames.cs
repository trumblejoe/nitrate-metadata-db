using System.Globalization;
using System.Reflection;
using Jellyfin.Database.Implementations;
using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Extensions;
using MediaBrowser.Model.Tasks;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

namespace Raven.MetadataDb;

/// <summary>
/// Carries over the files kept under the plugin's first name (Nitrate, until December 2026): its folder
/// with the database and the GitHub sign-in, its settings, and its scheduled task's schedule and history.
/// Done as the plugin is made, which is before the server reads any of them. Nothing to do from the
/// second start on. The ids on Jellyfin's items are <see cref="IdsRenamed"/>'s.
/// </summary>
public static class FirstNames
{
    /// <summary>The plugin's folder then.</summary>
    public const string Folder = "nitrate-metadata-db";

    /// <summary>Gets what was done or went wrong, for the log once there is one.</summary>
    internal static List<(string Said, Exception? Wrong)> Log { get; } = [];

    /// <summary>Moves everything; each part by itself, so none keeps another from being moved.</summary>
    public static void Move(IApplicationPaths paths, Assembly plugin)
    {
        if (!string.IsNullOrEmpty(paths.DataPath))
        {
            var now = Path.Combine(paths.DataPath, "raven-metadata-db");
            Try("its folder", () => MoveFolder(Path.Combine(paths.DataPath, Folder), now));
            foreach (var end in new[] { "sqlite", "json" })
            {
                Try("its database", () => MoveFile(Path.Combine(now, "nitrate-metadata." + end), Path.Combine(now, "raven-metadata." + end)));
            }
        }

        if (!string.IsNullOrEmpty(paths.PluginConfigurationsPath))
        {
            // Jellyfin names it after the assembly.
            var settings = plugin.GetName().Name + ".xml";
            Try("its settings", () => MoveFile(Path.Combine(paths.PluginConfigurationsPath, First(settings)), Path.Combine(paths.PluginConfigurationsPath, settings)));
        }

        var tasks = plugin.GetTypes().Where(t => !t.IsAbstract && typeof(IScheduledTask).IsAssignableFrom(t)).Select(t => t.FullName!).ToList();
        foreach (var folder in new[] { paths.ConfigurationDirectoryPath, paths.DataPath }.Where(p => !string.IsNullOrEmpty(p)))
        {
            Try("its scheduled task in " + folder, () => tasks.Count(name =>
                MoveFile(Path.Combine(folder, "ScheduledTasks", TaskFile(First(name))), Path.Combine(folder, "ScheduledTasks", TaskFile(name)))) > 0);
        }
    }

    /// <summary>What [name] (an assembly's, or a type's with its namespace) was called at first.</summary>
    internal static string First(string name) =>
        name.StartsWith("Raven.", StringComparison.Ordinal) ? "Nitrate." + name["Raven.".Length..] : name;

    /// <summary>The file Jellyfin keeps a task's schedule or history in (its ScheduledTaskWorker).</summary>
    internal static string TaskFile(string typeName) => typeName.GetMD5().ToString("D", CultureInfo.InvariantCulture) + ".js";

    private static bool MoveFolder(string from, string to)
    {
        if (!Directory.Exists(from) || (Directory.Exists(to) && Directory.EnumerateFileSystemEntries(to).Any()))
        {
            return false;
        }

        if (Directory.Exists(to))
        {
            Directory.Delete(to);
        }

        Directory.Move(from, to);
        return true;
    }

    private static bool MoveFile(string from, string to)
    {
        if (from == to || !File.Exists(from) || File.Exists(to))
        {
            return false;
        }

        File.Move(from, to);
        return true;
    }

    private static void Try(string what, Func<bool> move)
    {
        try
        {
            if (move())
            {
                Log.Add(("moved " + what + " to its new name", null));
            }
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            Log.Add(("couldn't move " + what + " to its new name; trying again at the next start", e));
        }
    }
}

/// <summary>
/// Gives the ids this plugin put on Jellyfin's items (and the orderings chosen for series) their keys
/// now, as the server starts. Done at every start: a library's NFO files can bring one back under the
/// first key.
/// </summary>
public sealed class IdsRenamed : IHostedService
{
    /// <summary>The keys: from, to.</summary>
    internal static readonly (string From, string To)[] Keys = [("NitrateDb", Names.ProviderIdKey), ("NitrateDbOrder", Names.OrderingKey)];

    private readonly IDbContextFactory<JellyfinDbContext> _database;
    private readonly ILogger<IdsRenamed> _log;

    /// <summary>Initializes a new instance of the <see cref="IdsRenamed"/> class.</summary>
    public IdsRenamed(IDbContextFactory<JellyfinDbContext> database, ILogger<IdsRenamed> log)
    {
        _database = database;
        _log = log;
    }

    /// <inheritdoc />
    public async Task StartAsync(CancellationToken cancellationToken)
    {
        foreach (var (said, wrong) in FirstNames.Log)
        {
            _log.Log(wrong is null ? LogLevel.Information : LogLevel.Warning, wrong, "Raven Metadata DB: {Said}", said);
        }

        FirstNames.Log.Clear();
        try
        {
            var database = await _database.CreateDbContextAsync(cancellationToken).ConfigureAwait(false);
            await using (database.ConfigureAwait(false))
            {
                foreach (var (from, to) in Keys)
                {
                    // An item with both keeps the one set since.
                    await database.BaseItemProviders.Where(p => p.ProviderId == from && database.BaseItemProviders.Any(q => q.ItemId == p.ItemId && q.ProviderId == to))
                        .ExecuteDeleteAsync(cancellationToken).ConfigureAwait(false);
                    var moved = await database.BaseItemProviders.Where(p => p.ProviderId == from)
                        .ExecuteUpdateAsync(s => s.SetProperty(p => p.ProviderId, to), cancellationToken).ConfigureAwait(false);
                    if (moved > 0)
                    {
                        _log.LogInformation("Raven Metadata DB: {Count} items' {From} now go by {To}", moved, from, to);
                    }
                }
            }
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            _log.LogWarning(e, "Raven Metadata DB: couldn't give the items' ids their new names; trying again at the next start");
        }
    }

    /// <inheritdoc />
    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;
}

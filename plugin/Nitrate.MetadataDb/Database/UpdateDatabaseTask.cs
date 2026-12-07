using MediaBrowser.Model.Tasks;
using Nitrate.MetadataDb.Updates;

namespace Nitrate.MetadataDb.Database;

/// <summary>
/// Keeps the plugin and its database up to date: when the server starts and every 12 hours (admins
/// can change this on the Scheduled Tasks page). The plugin first, so a database that needs a newer
/// plugin finds one waiting.
/// </summary>
public class UpdateDatabaseTask : IScheduledTask
{
    private readonly DatabaseUpdater _updater;
    private readonly PluginUpdater _plugin;

    /// <summary>Initializes a new instance of the <see cref="UpdateDatabaseTask"/> class.</summary>
    public UpdateDatabaseTask(DatabaseUpdater updater, PluginUpdater plugin)
    {
        _updater = updater;
        _plugin = plugin;
    }

    /// <inheritdoc />
    public string Name => "Update the Nitrate Metadata DB";

    /// <inheritdoc />
    public string Key => "NitrateMetadataDbUpdate";

    /// <inheritdoc />
    public string Description => "Installs a newer version of this plugin when there is one (it runs after a restart), and downloads the latest release of the Nitrate Metadata DB when it has changed.";

    /// <inheritdoc />
    public string Category => Names.Provider;

    /// <inheritdoc />
    public async Task ExecuteAsync(IProgress<double> progress, CancellationToken cancellationToken)
    {
        await _plugin.UpdateAsync(asked: false, cancellationToken).ConfigureAwait(false);
        var result = await _updater.UpdateAsync(progress, cancellationToken).ConfigureAwait(false);
        if (result.Outcome == UpdateOutcome.Failed)
        {
            // Shown as the task's failure on the Scheduled Tasks page.
            throw new InvalidOperationException(result.Message);
        }
    }

    /// <inheritdoc />
    public IEnumerable<TaskTriggerInfo> GetDefaultTriggers() => new[]
    {
        new TaskTriggerInfo { Type = TaskTriggerInfoType.StartupTrigger },
        new TaskTriggerInfo { Type = TaskTriggerInfoType.IntervalTrigger, IntervalTicks = TimeSpan.FromHours(12).Ticks },
    };
}

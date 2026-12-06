using MediaBrowser.Model.Tasks;

namespace Nitrate.MetadataDb.Database;

/// <summary>Keeps the database up to date: when the server starts and every 12 hours (admins can change this on the Scheduled Tasks page).</summary>
public class UpdateDatabaseTask : IScheduledTask
{
    private readonly DatabaseUpdater _updater;

    /// <summary>Initializes a new instance of the <see cref="UpdateDatabaseTask"/> class.</summary>
    public UpdateDatabaseTask(DatabaseUpdater updater)
    {
        _updater = updater;
    }

    /// <inheritdoc />
    public string Name => "Update the Nitrate Metadata DB";

    /// <inheritdoc />
    public string Key => "NitrateMetadataDbUpdate";

    /// <inheritdoc />
    public string Description => "Downloads the latest release of the Nitrate Metadata DB when it has changed.";

    /// <inheritdoc />
    public string Category => Names.Provider;

    /// <inheritdoc />
    public async Task ExecuteAsync(IProgress<double> progress, CancellationToken cancellationToken)
    {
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

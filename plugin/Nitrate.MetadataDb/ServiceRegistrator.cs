using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Controller;
using MediaBrowser.Controller.Plugins;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;
using Nitrate.MetadataDb.Providers;
using Nitrate.MetadataDb.Updates;

namespace Nitrate.MetadataDb;

/// <summary>
/// Registers the plugin's services. The metadata providers, external ids, scheduled task and API
/// controller are found by the server itself.
/// </summary>
public class ServiceRegistrator : IPluginServiceRegistrator
{
    /// <inheritdoc />
    public void RegisterServices(IServiceCollection serviceCollection, IServerApplicationHost applicationHost)
    {
        serviceCollection.AddSingleton(sp => new PluginFiles(Path.Combine(sp.GetRequiredService<IApplicationPaths>().DataPath, "nitrate-metadata-db")));
        serviceCollection.AddSingleton(sp => new MetadataDatabase(sp.GetRequiredService<PluginFiles>().DatabasePath));
        serviceCollection.AddHostedService<ProviderRenamed>();
        serviceCollection.AddHostedService<DatabaseForOthers>();
        serviceCollection.AddSingleton(sp => new IdNotes(sp.GetRequiredService<PluginFiles>().IdNotesPath));
        serviceCollection.AddSingleton(sp => new Api.LibraryItems(
            sp.GetRequiredService<MediaBrowser.Controller.Library.ILibraryManager>(),
            sp.GetRequiredService<MediaBrowser.Controller.Configuration.IServerConfigurationManager>()));
        serviceCollection.AddSingleton(sp => new TokenStore(sp.GetRequiredService<PluginFiles>().GitHubTokenPath));
        serviceCollection.AddSingleton(sp => new GitHubAuth(
            sp.GetRequiredService<IHttpClientFactory>(),
            sp.GetRequiredService<TokenStore>(),
            () => Plugin.Instance?.Configuration ?? new PluginConfiguration(),
            sp.GetRequiredService<ILogger<GitHubAuth>>(),
            TimeProvider.System));
        serviceCollection.AddSingleton(sp => new DatabaseUpdater(
            sp.GetRequiredService<IHttpClientFactory>(),
            sp.GetRequiredService<PluginFiles>(),
            sp.GetRequiredService<GitHubAuth>(),
            () => Plugin.Instance?.Configuration ?? new PluginConfiguration(),
            sp.GetRequiredService<ILogger<DatabaseUpdater>>(),
            TimeProvider.System));
        serviceCollection.AddSingleton(sp => new PluginUpdater(
            sp.GetRequiredService<IHttpClientFactory>(),
            sp.GetRequiredService<GitHubAuth>(),
            () => Plugin.Instance?.Configuration ?? new PluginConfiguration(),
            new PluginHost(
                sp.GetRequiredService<IApplicationPaths>().PluginsPath,
                typeof(Plugin).Assembly.GetName().Version ?? new Version(0, 0),
                applicationHost.ApplicationVersion,
                () => sp.GetRequiredService<IPluginManager>().GetPlugin(Plugin.PluginId)?.Manifest.AutoUpdate ?? true,
                applicationHost.NotifyPendingRestart,
                () => sp.GetRequiredService<IPluginManager>().GetPlugin(Plugin.PluginId)?.Name),
            sp.GetRequiredService<ILogger<PluginUpdater>>(),
            TimeProvider.System));
    }
}

/// <summary>Gives the plugin object its database as the server starts, for the plugins that ask it (<see cref="Plugin.CollectionsJson"/>).</summary>
internal sealed class DatabaseForOthers(MetadataDatabase db) : Microsoft.Extensions.Hosting.IHostedService
{
    /// <inheritdoc />
    public Task StartAsync(CancellationToken cancellationToken)
    {
        Plugin.Database = db;
        return Task.CompletedTask;
    }

    /// <inheritdoc />
    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;
}

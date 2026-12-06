using MediaBrowser.Common.Configuration;
using MediaBrowser.Controller;
using MediaBrowser.Controller.Plugins;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;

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
    }
}

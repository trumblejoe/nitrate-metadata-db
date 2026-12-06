using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Model.Plugins;
using MediaBrowser.Model.Serialization;
using Nitrate.MetadataDb.Configuration;

namespace Nitrate.MetadataDb;

/// <summary>
/// Nitrate Metadata DB: series, episode, movie and person metadata from the Nitrate Metadata DB,
/// read from a local copy of the database that the plugin keeps up to date.
/// </summary>
public class Plugin : BasePlugin<PluginConfiguration>, IHasWebPages
{
    /// <summary>The plugin's id. Jellyfin stores its settings under it: never change it.</summary>
    public static readonly Guid PluginId = Guid.Parse("86cf5789-82f2-482f-b482-5a017e2e420b");

    /// <summary>Initializes a new instance of the <see cref="Plugin"/> class.</summary>
    public Plugin(IApplicationPaths applicationPaths, IXmlSerializer xmlSerializer)
        : base(applicationPaths, xmlSerializer)
    {
        Instance = this;
    }

    /// <summary>Gets the running plugin, once the server has loaded it.</summary>
    public static Plugin? Instance { get; private set; }

    /// <inheritdoc />
    public override string Name => Names.Provider;

    /// <inheritdoc />
    public override Guid Id => PluginId;

    /// <inheritdoc />
    public override string Description => "Series, episode, movie and person metadata from the open Nitrate Metadata DB.";

    /// <inheritdoc />
    public IEnumerable<PluginPageInfo> GetPages() => new[]
    {
        new PluginPageInfo { Name = Name, EmbeddedResourcePath = GetType().Namespace + ".Configuration.configPage.html" },
    };
}

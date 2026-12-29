using MediaBrowser.Common.Configuration;
using MediaBrowser.Common.Plugins;
using MediaBrowser.Model.Plugins;
using MediaBrowser.Model.Serialization;
using Raven.MetadataDb.Configuration;

namespace Raven.MetadataDb;

/// <summary>
/// Raven Metadata DB: series, episode, movie and person metadata from the Raven Metadata DB,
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
        // Before anything reads the settings or opens a file, and before the server reads its tasks' schedules.
        FirstNames.Move(applicationPaths, typeof(Plugin).Assembly);
        Instance = this;
    }

    /// <summary>Gets the running plugin, once the server has loaded it.</summary>
    public static Plugin? Instance { get; private set; }

    /// <summary>Gets or sets the database, once the server has made its services.</summary>
    internal static Database.MetadataDatabase? Database { get; set; }

    /// <summary>
    /// Every collection as JSON (<see cref="Api.CollectionFeed"/>), or null without a database. The
    /// Raven Companion finds this method by name, so its name, parameter and result never change.
    /// </summary>
    /// <param name="language">The language for names, such as <c>de</c>; null for English.</param>
    /// <returns>The JSON, or null.</returns>
#pragma warning disable CA1822 // called on the plugin the server has loaded
    public string? CollectionsJson(string? language) => Database is { } db ? Api.CollectionFeed.Json(db, language) : null;
#pragma warning restore CA1822

    /// <inheritdoc />
    public override string Name => Names.Provider;

    /// <inheritdoc />
    public override Guid Id => PluginId;

    /// <inheritdoc />
    public override string Description => "Series, episode, movie and person metadata from the open Raven Metadata DB.";

    /// <inheritdoc />
    public IEnumerable<PluginPageInfo> GetPages() => new[]
    {
        new PluginPageInfo { Name = Name, EmbeddedResourcePath = GetType().Namespace + ".Configuration.configPage.html" },
    };
}

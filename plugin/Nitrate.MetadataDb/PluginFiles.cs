namespace Nitrate.MetadataDb;

/// <summary>Where the plugin keeps its files, under the server's data folder.</summary>
public sealed class PluginFiles
{
    /// <summary>Initializes a new instance of the <see cref="PluginFiles"/> class.</summary>
    public PluginFiles(string folder)
    {
        Folder = folder;
    }

    /// <summary>Gets the plugin's folder.</summary>
    public string Folder { get; }

    /// <summary>Gets the database in use.</summary>
    public string DatabasePath => Path.Combine(Folder, "nitrate-metadata.sqlite");

    /// <summary>Gets the manifest of the database in use.</summary>
    public string ManifestPath => Path.Combine(Folder, "nitrate-metadata.json");

    /// <summary>Gets the provider id notes: items whose ids disagree, for an admin to look at.</summary>
    public string IdNotesPath => Path.Combine(Folder, "id-notes.json");

    /// <summary>Gets the GitHub sign-in, readable only by the server's own account.</summary>
    public string GitHubTokenPath => Path.Combine(Folder, "github.json");
}

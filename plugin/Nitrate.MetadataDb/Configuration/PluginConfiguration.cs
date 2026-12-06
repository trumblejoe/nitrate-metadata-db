using MediaBrowser.Model.Plugins;

namespace Nitrate.MetadataDb.Configuration;

/// <summary>The plugin's settings. The GitHub sign-in is kept apart, in its own file (<see cref="GitHub.TokenStore"/>), so it never appears in this configuration.</summary>
public class PluginConfiguration : BasePluginConfiguration
{
    /// <summary>Gets or sets the GitHub repository the database is released from, as <c>owner/name</c>.</summary>
    public string Repository { get; set; } = "trumblejoe/nitrate-metadata-db";

    /// <summary>
    /// Gets or sets the client id of the GitHub App used to sign in (device flow). Public, not a secret.
    /// Empty: signing in is not offered.
    /// </summary>
    public string GitHubClientId { get; set; } = string.Empty;
}

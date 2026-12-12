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

    /// <summary>
    /// Gets or sets which description series and movies get as their overview: <c>Premise</c> (the
    /// story's setup, as a details page introduces it; the encyclopedic overview where there is no
    /// premise in the reader's language), <c>Encyclopedic</c> (who made it, who stars, what it's
    /// about), or <c>Both</c> (the premise, then the encyclopedic overview).
    /// </summary>
    public string OverviewText { get; set; } = OverviewTexts.Premise;

    /// <summary>Gets or sets a value indicating whether tags (themes, moods, settings, eras, styles) are added to items.</summary>
    public bool AddTags { get; set; } = true;

    /// <summary>Gets or sets a value indicating whether content notes (flashing lights, graphic violence) are added as tags too.</summary>
    public bool AddContentNotes { get; set; } = true;

    /// <summary>Gets or sets a value indicating whether tags an AI suggested are added, not only those people chose.</summary>
    public bool AddAiTags { get; set; } = true;

    /// <summary>
    /// Gets or sets the Jellyfin user ids (as Jellyfin writes them) of the metadata editors, who may
    /// use the review screens. Jellyfin has no permission for editing metadata, so the plugin keeps
    /// its own list; server admins are always editors.
    /// </summary>
    public string[] MetadataEditors { get; set; } = [];
}

/// <summary>The choices for <see cref="PluginConfiguration.OverviewText"/>, as the configuration stores them.</summary>
public static class OverviewTexts
{
    /// <summary>The premise, else the encyclopedic overview.</summary>
    public const string Premise = "Premise";

    /// <summary>Only the encyclopedic overview.</summary>
    public const string Encyclopedic = "Encyclopedic";

    /// <summary>The premise, then the encyclopedic overview.</summary>
    public const string Both = "Both";
}

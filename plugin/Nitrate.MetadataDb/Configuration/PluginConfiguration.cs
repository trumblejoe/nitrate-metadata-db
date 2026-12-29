using MediaBrowser.Model.Plugins;

namespace Nitrate.MetadataDb.Configuration;

/// <summary>The plugin's settings. The GitHub sign-in is kept apart, in its own file (<see cref="GitHub.TokenStore"/>), so it never appears in this configuration.</summary>
public class PluginConfiguration : BasePluginConfiguration
{
    private const string Home = "trumblejoe/raven-metadata-db";

    private string _repository = Home;

    /// <summary>
    /// Gets or sets the GitHub repository the database is released from, as <c>owner/name</c>. One saved
    /// before the repository was renamed (December 2026) reads as its name now.
    /// </summary>
    public string Repository
    {
        get => _repository;
        set => _repository = value == "trumblejoe/nitrate-metadata-db" ? Home : value;
    }

    /// <summary>
    /// Gets or sets the client id of the GitHub App used to sign in (device flow). Public, not a secret.
    /// Empty: signing in is not offered.
    /// </summary>
    public string GitHubClientId { get; set; } = string.Empty;

    /// <summary>
    /// Gets or sets what series and movies get as their overview: <c>Premise</c> (the entry's premise,
    /// the story's setup, else its encyclopedic overview), <c>PremiseOnly</c> (the premise; none where
    /// the entry has none, so the next provider fills it) or <c>None</c> (always left to the next
    /// provider). Each in the library's language, else English (<see cref="Lookup.Overview"/>).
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
    /// <summary>The entry's premise, else its encyclopedic overview.</summary>
    public const string Premise = "Premise";

    /// <summary>The entry's premise only: the library's next provider gives the rest.</summary>
    public const string PremiseOnly = "PremiseOnly";

    /// <summary>No overview: the library's next provider gives it.</summary>
    public const string None = "None";
}

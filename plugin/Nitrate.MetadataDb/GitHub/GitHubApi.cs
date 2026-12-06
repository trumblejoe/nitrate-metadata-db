using System.Net.Http.Headers;

namespace Nitrate.MetadataDb.GitHub;

/// <summary>What every request to GitHub carries.</summary>
public static class GitHubApi
{
    /// <summary>The name of the HTTP client the plugin asks the server's factory for.</summary>
    public const string HttpClientName = "NitrateMetadataDb";

    /// <summary>The API version the plugin is written against.</summary>
    public const string ApiVersion = "2022-11-28";

    /// <summary>Gets the user agent GitHub requires, without anything about the server or its users.</summary>
    public static ProductInfoHeaderValue UserAgent { get; } =
        new("Nitrate-Metadata-DB-Plugin", typeof(GitHubApi).Assembly.GetName().Version?.ToString(3) ?? "0");
}

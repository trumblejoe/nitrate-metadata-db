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

    /// <summary>A GET to GitHub's API or a release asset, with the sign-in when there is one.</summary>
    public static async Task<HttpResponseMessage> SendAsync(IHttpClientFactory http, string url, string? token, string accept, CancellationToken cancellationToken)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue(accept));
        request.Headers.UserAgent.Add(UserAgent);
        request.Headers.Add("X-GitHub-Api-Version", ApiVersion);
        if (token is not null)
        {
            // HttpClient drops this header when GitHub redirects the download to its file storage.
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        }

        return await http.CreateClient(HttpClientName).SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
    }
}

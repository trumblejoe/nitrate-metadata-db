using System.Net;
using System.Text;
using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Time.Testing;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.GitHub;

namespace Nitrate.MetadataDb.Tests;

/// <summary>The example entries (examples/ in the repository).</summary>
internal static class Example
{
    public const string Series = "tv-3k9x2m7q";
    public const string Movie = "mv-8f2h4j6k";

    /// <summary>A second film, Harbour Lights (2015), known by its IMDb id tt9990003 only.</summary>
    public const string OtherMovie = "mv-yfj8k60k";
    public const string Alice = "pp-a1b2c3d4";
    public const string Bruno = "pp-e5f6g7h8";
    public const string Arrival = "ep-7d1q9w3e";
    public const string Fog = "ep-m4n8b2v6";
    public const string Return = "ep-h3k5r7t9";
    public const string WinterNight = "ep-x2c4z6p8";

    public static string Fixture(string name) => Path.Combine(AppContext.BaseDirectory, "Fixtures", name);

    public static MetadataDatabase Database() => new(Fixture("nitrate-metadata.sqlite"));
}

/// <summary>A temporary folder, deleted afterwards.</summary>
internal sealed class TempFolder : IDisposable
{
    public string Path { get; } = Directory.CreateTempSubdirectory("nmdb-tests").FullName;

    public void Dispose() => Directory.Delete(Path, recursive: true);
}

/// <summary>Answers requests from a table of handlers and records what was asked.</summary>
internal sealed class FakeHttp : HttpMessageHandler, IHttpClientFactory
{
    private readonly List<(Func<HttpRequestMessage, bool> Matches, Func<HttpRequestMessage, string?, HttpResponseMessage> Answer)> _routes = [];

    public List<(HttpRequestMessage Request, string? Body)> Requests { get; } = [];

    public FakeHttp On(HttpMethod method, string url, Func<HttpRequestMessage, string?, HttpResponseMessage> answer)
    {
        _routes.Insert(0, (r => r.Method == method && r.RequestUri!.ToString() == url, answer));
        return this;
    }

    public FakeHttp OnJson(HttpMethod method, string url, string json, HttpStatusCode status = HttpStatusCode.OK) =>
        On(method, url, (_, _) => Json(json, status));

    public static HttpResponseMessage Json(string json, HttpStatusCode status = HttpStatusCode.OK) =>
        new(status) { Content = new StringContent(json, Encoding.UTF8, "application/json") };

    public static HttpResponseMessage Bytes(byte[] bytes) => new(HttpStatusCode.OK) { Content = new ByteArrayContent(bytes) };

    public HttpClient CreateClient(string name) => new(this, disposeHandler: false);

    protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
    {
        var body = request.Content is null ? null : await request.Content.ReadAsStringAsync(cancellationToken);
        Requests.Add((request, body));
        foreach (var (matches, answer) in _routes)
        {
            if (matches(request))
            {
                return answer(request, body);
            }
        }

        return new HttpResponseMessage(HttpStatusCode.NotFound) { Content = new StringContent("{\"message\":\"Not Found\"}") };
    }
}

/// <summary>A GitHubAuth over fakes.</summary>
internal sealed class AuthSetup : IDisposable
{
    public AuthSetup(string folder, string clientId = "Iv1.example")
    {
        Config = new PluginConfiguration { GitHubClientId = clientId, Repository = "owner/repo" };
        Store = new TokenStore(System.IO.Path.Combine(folder, "github.json"));
        Auth = new GitHubAuth(Http, Store, () => Config, NullLogger<GitHubAuth>.Instance, Time, pollInBackground: false,
            webBase: "https://web.test", apiBase: "https://api.test");
    }

    public FakeHttp Http { get; } = new();

    public FakeTimeProvider Time { get; } = new(new DateTimeOffset(2026, 12, 6, 12, 0, 0, TimeSpan.Zero));

    public PluginConfiguration Config { get; }

    public TokenStore Store { get; }

    public GitHubAuth Auth { get; }

    public void Dispose() => Auth.Dispose();
}

/// <summary>A library for tests: answers from a list of items, and every user may see them all.</summary>
internal sealed class FakeLibraryItems : Nitrate.MetadataDb.Api.LibraryItems
{
    private readonly List<MediaBrowser.Controller.Entities.BaseItem> _items;

    public FakeLibraryItems(params MediaBrowser.Controller.Entities.BaseItem[] items)
    {
        _items = [.. items];
    }

    /// <summary>Gets or sets the server's metadata language.</summary>
    public string? Server { get; set; }

    /// <summary>Gets the metadata language of each item's library, by item.</summary>
    public Dictionary<Guid, string> Libraries { get; } = [];

    public override string? ServerLanguage => Server;

    public override IReadOnlyList<MediaBrowser.Controller.Entities.BaseItem> WithAnyId(Jellyfin.Database.Implementations.Entities.User user, string kind, IReadOnlyDictionary<string, string> providerIds, int limit = 10) =>
        _items.Where(i => KindOf(i) == kind && i.ProviderIds.Any(p => providerIds.Any(w => string.Equals(w.Key, p.Key, StringComparison.OrdinalIgnoreCase) && w.Value == p.Value)))
            .Take(limit).ToList();

    public override IReadOnlyList<MediaBrowser.Controller.Entities.BaseItem> Search(Jellyfin.Database.Implementations.Entities.User user, IReadOnlyList<string> kinds, string term, int limit) =>
        _items.Where(i => KindOf(i) is { } k && kinds.Contains(k) && (i.Name ?? string.Empty).Contains(term, StringComparison.OrdinalIgnoreCase)).Take(limit).ToList();

    public override MediaBrowser.Controller.Entities.BaseItem? ItemById(Jellyfin.Database.Implementations.Entities.User user, Guid id) => _items.FirstOrDefault(i => i.Id == id);

    public override string? LanguageOf(MediaBrowser.Controller.Entities.BaseItem item) => Libraries.GetValueOrDefault(item.Id) ?? Server;

    // Built by hand: the real GetLookupInfo asks the server for the library's settings.
    public override MediaBrowser.Controller.Providers.ItemLookupInfo? LookupOf(MediaBrowser.Controller.Entities.BaseItem item) => item switch
    {
        MediaBrowser.Controller.Entities.TV.Series => new MediaBrowser.Controller.Providers.SeriesInfo { Name = item.Name, Year = item.ProductionYear, ProviderIds = new(item.ProviderIds), MetadataLanguage = LanguageOf(item) },
        MediaBrowser.Controller.Entities.Movies.Movie => new MediaBrowser.Controller.Providers.MovieInfo { Name = item.Name, Year = item.ProductionYear, ProviderIds = new(item.ProviderIds), MetadataLanguage = LanguageOf(item) },
        _ => null,
    };
}

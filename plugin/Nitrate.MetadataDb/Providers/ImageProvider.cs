using System.Net.Http.Headers;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>
/// Pictures from Wikimedia Commons: a series' or movie's poster and logo, a person's photo. The
/// database names the files and their licenses; the pictures themselves come from Commons.
/// </summary>
public class ImageProvider : IRemoteImageProvider
{
    /// <summary>The widest a picture is fetched: Commons scales larger ones (and drawings) down to it.</summary>
    internal const int MaxWidth = 2000;

    /// <summary>The user agent Wikimedia asks automated clients for: what it is and where to find out more, nothing about the server or its users.</summary>
    internal static readonly ProductInfoHeaderValue[] UserAgent =
    [
        new("Nitrate-Metadata-DB-Plugin", typeof(ImageProvider).Assembly.GetName().Version?.ToString(3) ?? "0"),
        new("(+https://github.com/trumblejoe/nitrate-metadata-db)"),
    ];

    private readonly MetadataDatabase _db;
    private readonly IHttpClientFactory? _http;

    /// <summary>Initializes a new instance of the <see cref="ImageProvider"/> class.</summary>
    public ImageProvider(MetadataDatabase db, IHttpClientFactory? http = null)
    {
        _db = db;
        _http = http;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public bool Supports(BaseItem item) => item is Series or Movie or Person;

    /// <inheritdoc />
    public IEnumerable<ImageType> GetSupportedImages(BaseItem item) =>
        item is Person ? [ImageType.Primary] : [ImageType.Primary, ImageType.Logo];

    /// <inheritdoc />
    public Task<IEnumerable<RemoteImageInfo>> GetImages(BaseItem item, CancellationToken cancellationToken)
    {
        var id = item.ProviderIds.FirstOrDefault(p => string.Equals(p.Key, Names.ProviderIdKey, StringComparison.OrdinalIgnoreCase)).Value?.Trim();
        var prefix = item switch { Series => "tv-", Movie => "mv-", Person => "pp-", _ => null };
        if (id is null || prefix is null || !id.StartsWith(prefix, StringComparison.Ordinal))
        {
            return Task.FromResult(Enumerable.Empty<RemoteImageInfo>());
        }

        return Task.FromResult<IEnumerable<RemoteImageInfo>>(Images(_db.Images(id)).ToList());
    }

    /// <summary>The pictures as Jellyfin's remote images: posters and photos as Primary, logos as Logo.</summary>
    internal IEnumerable<RemoteImageInfo> Images(IEnumerable<ImageRecord> images)
    {
        foreach (var image in images)
        {
            ImageType? type = image.Kind switch { "poster" or "photo" => ImageType.Primary, "logo" => ImageType.Logo, _ => null };
            if (type is null || image.Url(MaxWidth) is not { } url)
            {
                continue;
            }

            var scale = image.Width is { } w && w > MaxWidth && image.Height is { } h ? (double)MaxWidth / w : 1;
            yield return new RemoteImageInfo
            {
                ProviderName = Name,
                Url = url,
                Type = type.Value,
                Width = image.Width is { } width ? (int)Math.Round(width * scale) : null,
                Height = image.Height is { } height ? (int)Math.Round(height * scale) : null,
            };
        }
    }

    /// <inheritdoc />
    public async Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken)
    {
        // Only Commons addresses this provider made itself.
        if (_http is null || !url.StartsWith("https://commons.wikimedia.org/wiki/Special:FilePath/", StringComparison.Ordinal))
        {
            return await Lookup.NoImage().ConfigureAwait(false);
        }

        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        foreach (var product in UserAgent)
        {
            request.Headers.UserAgent.Add(product);
        }

        return await _http.CreateClient(GitHub.GitHubApi.HttpClientName).SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cancellationToken).ConfigureAwait(false);
    }
}

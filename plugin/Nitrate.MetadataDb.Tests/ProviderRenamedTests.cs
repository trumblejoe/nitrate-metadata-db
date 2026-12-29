using MediaBrowser.Model.Configuration;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>The provider's change of name: libraries keep it switched on, in its place.</summary>
public class ProviderRenamedTests
{
    [Fact]
    public void ALibrarysDownloadersKeepTheirPlaces()
    {
        var options = new LibraryOptions
        {
            TypeOptions =
            [
                new TypeOptions
                {
                    Type = "Series",
                    MetadataFetchers = ["nitrate metadata db", "TheMovieDb"],
                    MetadataFetcherOrder = ["Nitrate Metadata DB", "TheMovieDb"],
                    ImageFetchers = ["TheMovieDb", "Nitrate Metadata DB"],
                    ImageFetcherOrder = ["TheMovieDb", "Nitrate Metadata DB", "Raven Metadata DB"],
                },
                new TypeOptions { Type = "Movie", MetadataFetchers = ["TheMovieDb"] },
            ],
        };
        Assert.True(ProviderRenamed.Rename(options));
        var series = options.TypeOptions[0];
        Assert.Equal(["Raven Metadata DB", "TheMovieDb"], series.MetadataFetchers);
        Assert.Equal(["Raven Metadata DB", "TheMovieDb"], series.MetadataFetcherOrder);
        Assert.Equal(["TheMovieDb", "Raven Metadata DB"], series.ImageFetchers);
        Assert.Equal(["TheMovieDb", "Raven Metadata DB"], series.ImageFetcherOrder);
        Assert.Equal(["TheMovieDb"], options.TypeOptions[1].MetadataFetchers);
        Assert.False(ProviderRenamed.Rename(options));
    }

    [Fact]
    public void ADownloaderSwitchedOffForTheServerStaysOff()
    {
        MetadataOptions[] server = [new() { ItemType = "Movie", DisabledMetadataFetchers = ["Nitrate Metadata DB"] }, new()];
        Assert.True(ProviderRenamed.Rename(server));
        Assert.Equal(["Raven Metadata DB"], server[0].DisabledMetadataFetchers);
        Assert.False(ProviderRenamed.Rename(server));
    }
}

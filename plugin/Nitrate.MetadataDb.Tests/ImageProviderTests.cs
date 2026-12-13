using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Model.Entities;
using Nitrate.MetadataDb.Api;
using Nitrate.MetadataDb.Providers;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public class ImageProviderTests
{
    [Fact]
    public async Task AMoviesPosterAndLogoComeFromCommonsScaledDown()
    {
        var movie = new Movie();
        movie.SetProviderId(Names.ProviderIdKey, Example.Movie);
        var images = (await new ImageProvider(Example.Database()).GetImages(movie, default)).ToList();

        Assert.Equal(2, images.Count);
        var poster = images[0];
        Assert.Equal(ImageType.Primary, poster.Type);
        Assert.Equal("https://commons.wikimedia.org/wiki/Special:FilePath/Lighthouse_Keepers_poster.jpg?width=2000", poster.Url);
        Assert.Equal(2000, poster.Width);
        Assert.Equal(3000, poster.Height);
        Assert.Equal(ImageType.Logo, images[1].Type);
        Assert.Equal("https://commons.wikimedia.org/wiki/Special:FilePath/Lighthouse_Keepers_logo.svg?width=2000", images[1].Url);
    }

    [Fact]
    public async Task APersonsPhotoIsTheirPrimaryImageAndOthersGetNone()
    {
        var person = new Person();
        person.SetProviderId(Names.ProviderIdKey, Example.Alice);
        var photo = Assert.Single(await new ImageProvider(Example.Database()).GetImages(person, default));
        Assert.Equal(ImageType.Primary, photo.Type);
        Assert.Equal("https://commons.wikimedia.org/wiki/Special:FilePath/Alice_Example_2019.jpg", photo.Url);
        Assert.Equal([ImageType.Primary], new ImageProvider(Example.Database()).GetSupportedImages(person));

        var series = new Series();
        series.SetProviderId(Names.ProviderIdKey, Example.Series);
        Assert.Empty(await new ImageProvider(Example.Database()).GetImages(series, default));
        // A movie's id on a series matches nothing.
        series.SetProviderId(Names.ProviderIdKey, Example.Movie);
        Assert.Empty(await new ImageProvider(Example.Database()).GetImages(series, default));
    }

    [Fact]
    public async Task OnlyCommonsAddressesAreFetched()
    {
        var response = await new ImageProvider(Example.Database(), new FakeHttp()).GetImageResponse("https://example.org/x.jpg", default);
        Assert.Equal(System.Net.HttpStatusCode.NotFound, response.StatusCode);
        Assert.Null(TextSafety.CommonsUrl("File:x.jpg", null));
        Assert.Null(TextSafety.CommonsUrl("../x.jpg", null));
        Assert.Equal("https://commons.wikimedia.org/wiki/Special:FilePath/A%26B_%C3%A9t%C3%A9.png?width=500", TextSafety.CommonsUrl("A&B été.png", 500));
    }

    [Fact]
    public void BrowseCreditsEachPicture()
    {
        var view = BrowseController.Build(Example.Database(), Example.Alice, "en", [], "en")!;
        var images = Assert.Single(view.Fields, f => f.Field == "images");
        Assert.Equal("photo: Alice Example 2019.jpg (CC BY 2.0, John Bauld)", images.Value);
    }
}

public class RatingTests
{
    [Fact]
    public void TheLibrarysCountryWinsThenTheUsAndOthersCarryTheirCountry()
    {
        var ratings = new Dictionary<string, string> { ["US"] = "PG-13", ["DE"] = "12", ["RO"] = "AP-12" };
        Assert.Equal("DE-12", Lookup.Rating(ratings, "de"));
        Assert.Equal("RO-AP-12", Lookup.Rating(ratings, "RO"));
        Assert.Equal("PG-13", Lookup.Rating(ratings, "US"));
        Assert.Equal("PG-13", Lookup.Rating(ratings, "FR"));
        Assert.Equal("PG-13", Lookup.Rating(ratings, null));
        Assert.Null(Lookup.Rating(new Dictionary<string, string> { ["DE"] = "12" }, "FR"));
    }
}

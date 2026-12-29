using Jellyfin.Data.Enums;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Entities;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public class ProviderTests
{
    private static readonly Dictionary<string, string> SeriesIds = new() { [Names.ProviderIdKey] = Example.Series };

    private const string Premise = "When the supply boat fails to return, two keepers must decide whether to keep the light burning.";

    [Fact]
    public void TheOverviewIsThePremiseOrLeftToTheNextProvider()
    {
        var series = Example.Database().Series(Example.Series)!;
        string? Overview(string choice, string lang) => Lookup.Overview(series, lang, series.OriginalLanguage, new PluginConfiguration { OverviewText = choice });

        Assert.Equal(Premise, Overview(OverviewTexts.Premise, "eng"));
        Assert.Equal(Premise, Overview(OverviewTexts.Premise, "fr")); // the nearest language: Jellyfin prefers a later provider's French
        Assert.Null(Overview(OverviewTexts.None, "en"));
        Assert.Equal(OverviewTexts.Premise, new PluginConfiguration().OverviewText);
        // Identify still describes the title.
        Assert.Equal(Premise, Lookup.Description(series, "en", "en"));
    }

    [Fact]
    public void ATitleWithoutAPremiseGetsNoOverviewButIdentifyStillDescribesIt()
    {
        var movie = Example.Database().Movie("mv-yfj8k60k")!;
        Assert.Null(Lookup.Overview(movie, "en", "en", new PluginConfiguration()));
        var withPremise = Example.Database().Movie("mv-8f2h4j6k")!;
        Assert.Equal("The keepers face one last winter on the island.", Lookup.Overview(withPremise, "en", "en", new PluginConfiguration()));
    }

    [Fact]
    public async Task SeriesAreMatchedByTitleAndYear()
    {
        var result = await new SeriesProvider(Example.Database()).GetMetadata(new SeriesInfo { Name = "The Lighthouse Keepers", Year = 2019, MetadataLanguage = "en", MetadataCountryCode = "GB" }, default);

        Assert.True(result.HasMetadata);
        Assert.False(result.QueriedById);
        var s = result.Item;
        Assert.Equal("The Lighthouse Keepers", s.Name);
        Assert.Equal(Premise, s.Overview);
        Assert.Equal(SeriesStatus.Ended, s.Status);
        Assert.Equal(new DateTime(2019, 3, 1, 0, 0, 0, DateTimeKind.Utc), s.PremiereDate);
        Assert.Equal(new DateTime(2020, 4, 10, 0, 0, 0, DateTimeKind.Utc), s.EndDate);
        Assert.Equal(["Drama", "Mystery"], s.Genres);
        Assert.Equal(["Example One", "Example Studios"], s.Studios);
        Assert.Equal("https://www.example.org/lighthouse-keepers", s.HomePageUrl);
        Assert.Equal("scripted", Example.Database().Series(Example.Series)!.Type);
        Assert.Equal(["https://www.youtube.com/watch?v=aBcDeFgHiJk"], s.RemoteTrailers.Select(t => t.Url));
        Assert.Equal(["Island", "Isolation"], s.Tags);
        Assert.Equal(["United Kingdom"], s.ProductionLocations);
        Assert.Equal("GB-15", s.OfficialRating); // with its country, so Jellyfin reads it from Britain's table
        Assert.Equal(TimeSpan.FromMinutes(45).Ticks, s.RunTimeTicks);
        Assert.Equal(Example.Series, s.ProviderIds[Names.ProviderIdKey]);
        Assert.Equal("999001", s.ProviderIds["Tvdb"]);
        Assert.Equal("tt9990001", s.ProviderIds["Imdb"]);
        Assert.Collection(
            result.People,
            p => Assert.Equal(("Alice Example", PersonKind.Actor, "Maud", 0), (p.Name, p.Type, p.Role, p.SortOrder!.Value)),
            p => Assert.Equal(("Bruno Sample", PersonKind.Creator, string.Empty), (p.Name, p.Type, p.Role)));
    }

    [Fact]
    public async Task SeriesAreMatchedByAnotherDatabasesId()
    {
        var info = new SeriesInfo { Name = "Something else entirely", ProviderIds = new() { ["Tvdb"] = "999001" }, MetadataLanguage = "fr" };
        var result = await new SeriesProvider(Example.Database()).GetMetadata(info, default);

        Assert.True(result.QueriedById);
        Assert.Equal("Les Gardiens du phare", result.Item.Name);
        Assert.Equal("The Lighthouse Keepers", result.Item.OriginalTitle);
        Assert.Equal("fr", result.ResultLanguage);
    }

    [Fact]
    public async Task UncertainTitleMatchesAreNotUsed()
    {
        var provider = new SeriesProvider(Example.Database());
        Assert.False((await provider.GetMetadata(new SeriesInfo { Name = "Lighthouse" }, default)).HasMetadata);
        Assert.False((await provider.GetMetadata(new SeriesInfo { Name = "The Lighthouse Keepers", Year = 2005 }, default)).HasMetadata);

        // Searching (Identify) still lists partial matches for the admin to choose from.
        var found = Assert.Single(await provider.GetSearchResults(new SeriesInfo { Name = "Lighthouse" }, default));
        Assert.Equal(Example.Series, found.ProviderIds[Names.ProviderIdKey]);
        Assert.Equal(2019, found.ProductionYear);
    }

    [Fact]
    public async Task EpisodesFollowTheSeriesDisplayOrder()
    {
        var provider = new EpisodeProvider(Example.Database());

        var aired = await provider.GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, ParentIndexNumber = 2, IndexNumber = 1, MetadataLanguage = "en" }, default);
        Assert.Equal("Return", aired.Item.Name);
        Assert.Equal(Example.Return, aired.Item.ProviderIds[Names.ProviderIdKey]);

        var dvd = await provider.GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, SeriesDisplayOrder = "dvd", ParentIndexNumber = 1, IndexNumber = 3 }, default);
        Assert.Equal("Winter Night", dvd.Item.Name);
        Assert.Null(dvd.Item.AirsBeforeSeasonNumber);

        // A series without the order asked for falls back to aired.
        var absolute = await provider.GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, SeriesDisplayOrder = "absolute", ParentIndexNumber = 2, IndexNumber = 1 }, default);
        Assert.Equal("Return", absolute.Item.Name);
    }

    [Fact]
    public async Task AnEpisodeKeepsTheNumbersItWasFoundBy()
    {
        // Jellyfin replaces an item's numbers with the providers' when it replaces all metadata.
        var info = new EpisodeInfo { SeriesProviderIds = SeriesIds, SeriesDisplayOrder = "dvd", ParentIndexNumber = 1, IndexNumber = 3, IndexNumberEnd = 4 };
        var item = (await new EpisodeProvider(Example.Database()).GetMetadata(info, default)).Item;

        Assert.Equal((1, 3, 4), (item.ParentIndexNumber, item.IndexNumber, item.IndexNumberEnd));
    }

    [Fact]
    public async Task ASeriesCanBeSetToAnyOfItsOrderingsIncludingFanCuts()
    {
        var provider = new EpisodeProvider(Example.Database());
        Task<string?> Name(string? chosen, string? displayOrder, int season, int number)
        {
            var ids = new Dictionary<string, string>(SeriesIds);
            if (chosen is not null)
            {
                ids[Names.OrderingKey] = chosen;
            }

            return provider.GetMetadata(new EpisodeInfo { SeriesProviderIds = ids, SeriesDisplayOrder = displayOrder, ParentIndexNumber = season, IndexNumber = number }, default)
                .ContinueWith(t => t.Result.HasMetadata ? t.Result.Item.Name : null, TaskScheduler.Default);
        }

        // Jellyfin's "DVD" order uses the series' default DVD ordering (US discs: one season of four).
        Assert.Equal("Winter Night", await Name(null, "dvd", 1, 3));
        // Choosing the UK discs or the fan cut by key wins over the episode order setting.
        Assert.Equal("Winter Night", await Name("dvd-uk", "dvd", 2, 2));
        Assert.Equal("Return", await Name("fan-no-special", null, 1, 3));
        Assert.Null(await Name("fan-no-special", null, 0, 1));
        // A key the series doesn't have is ignored.
        Assert.Equal("Return", await Name("no-such-cut", null, 2, 1));
    }

    [Fact]
    public async Task ARefreshKeepsTheChosenOrdering()
    {
        var info = new SeriesInfo { ProviderIds = new() { [Names.ProviderIdKey] = Example.Series, [Names.OrderingKey] = "fan-no-special" } };
        var result = await new SeriesProvider(Example.Database()).GetMetadata(info, default);
        Assert.Equal("fan-no-special", result.Item.ProviderIds[Names.OrderingKey]);
    }

    [Fact]
    public async Task SpecialsArePlacedAmongTheRegularEpisodes()
    {
        var result = await new EpisodeProvider(Example.Database()).GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, ParentIndexNumber = 0, IndexNumber = 1 }, default);
        Assert.Equal("Winter Night", result.Item.Name);
        Assert.Equal(2, result.Item.AirsBeforeSeasonNumber);
        Assert.Equal(1, result.Item.AirsBeforeEpisodeNumber);
        Assert.Null(result.Item.AirsAfterSeasonNumber);
    }

    [Fact]
    public async Task FilesWithSeveralEpisodesGetAllTheirNamesAndGuests()
    {
        var result = await new EpisodeProvider(Example.Database()).GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, ParentIndexNumber = 1, IndexNumber = 1, IndexNumberEnd = 2 }, default);
        Assert.Equal("Arrival / Fog", result.Item.Name);
        Assert.Equal(new DateTime(2019, 3, 1, 0, 0, 0, DateTimeKind.Utc), result.Item.PremiereDate);
        var guest = Assert.Single(result.People);
        Assert.Equal(("Bruno Sample", PersonKind.GuestStar, "The Pilot"), (guest.Name, guest.Type, guest.Role));
    }

    [Fact]
    public async Task EpisodesAreFoundByAirDateWithoutNumbers()
    {
        var result = await new EpisodeProvider(Example.Database()).GetMetadata(new EpisodeInfo { SeriesProviderIds = SeriesIds, PremiereDate = new DateTime(2019, 3, 8) }, default);
        Assert.Equal("Fog", result.Item.Name);
    }

    [Fact]
    public async Task EpisodesNeedTheirSeriesToBeKnown()
    {
        var result = await new EpisodeProvider(Example.Database()).GetMetadata(new EpisodeInfo { ParentIndexNumber = 1, IndexNumber = 1 }, default);
        Assert.False(result.HasMetadata);
    }

    [Fact]
    public async Task SeasonsGetTheirNamesInTheChosenOrder()
    {
        var provider = new SeasonProvider(Example.Database());
        var specials = await provider.GetMetadata(new SeasonInfo { SeriesProviderIds = SeriesIds, IndexNumber = 0, MetadataLanguage = "en" }, default);
        Assert.True(specials.HasMetadata);
        Assert.Equal("Specials", specials.Item.Name);

        var unnamed = await provider.GetMetadata(new SeasonInfo { SeriesProviderIds = SeriesIds, IndexNumber = 1 }, default);
        Assert.True(unnamed.HasMetadata);
        Assert.Null(unnamed.Item.Name);

        Assert.False((await provider.GetMetadata(new SeasonInfo { SeriesProviderIds = SeriesIds, SeriesDisplayOrder = "dvd", IndexNumber = 2 }, default)).HasMetadata);
    }

    [Fact]
    public async Task MoviesGetTheirReleaseForTheLibrarysCountry()
    {
        var result = await new MovieProvider(Example.Database()).GetMetadata(new MovieInfo { Name = "The Lighthouse Keepers: The Film", Year = 2021, MetadataCountryCode = "GB" }, default);
        var m = result.Item;
        Assert.Equal("One more night.", m.Tagline);
        Assert.Equal(new DateTime(2021, 10, 1, 0, 0, 0, DateTimeKind.Utc), m.PremiereDate);
        Assert.Equal(2021, m.ProductionYear);
        Assert.Equal("999002", m.ProviderIds["Tmdb"]);
        Assert.Equal([PersonKind.Actor, PersonKind.Director], result.People.Select(p => p.Type));
        Assert.Equal(["Island"], m.Tags);
        Assert.Equal("https://www.example.org/lighthouse-keepers-film", m.HomePageUrl);
        Assert.Equal(["https://www.youtube.com/watch?v=kJiHgFeDcBa"], m.RemoteTrailers.Select(t => t.Url));
        Assert.Equal("The Lighthouse Keepers", m.CollectionName);
        Assert.Equal("999003", m.ProviderIds["TmdbCollection"]);
    }

    [Theory]
    [InlineData("https://example.org/show", true)]
    [InlineData("http://example.org", true)]
    [InlineData("javascript:alert(1)", false)]
    [InlineData("https://user:pass@example.org", false)]
    [InlineData("https://example.org/\"><script>", false)]
    [InlineData("ftp://example.org", false)]
    public void OnlyPlainWebAddressesAreLinked(string url, bool safe) => Assert.Equal(safe ? url : null, TextSafety.SafeUrl(url));

    [Fact]
    public void TrailersAreBuiltFromVideoIdsOnly()
    {
        Assert.Equal("https://www.youtube.com/watch?v=aBcDeFgHiJk", TextSafety.YouTubeUrl("aBcDeFgHiJk"));
        Assert.Null(TextSafety.YouTubeUrl("x\" onload=\"y"));
        Assert.Null(TextSafety.YouTubeUrl("https://youtu.be/aBcDeFgHiJk"));
    }

    [Fact]
    public void TagsFollowTheSettings()
    {
        var series = Example.Database().Series(Example.Series)!;
        Assert.Equal(["Island", "Isolation"], Lookup.Tags(series.Tags, "en", new PluginConfiguration()));
        Assert.Equal(["Island"], Lookup.Tags(series.Tags, "en", new PluginConfiguration { AddAiTags = false }));
        Assert.Empty(Lookup.Tags(series.Tags, "en", new PluginConfiguration { AddTags = false }));
        var isolation = series.Tags.Single(t => t.Id == "isolation");
        Assert.Equal(("theme", "wikipedia:en", true), (isolation.Category, isolation.Source, isolation.AiGenerated));

        var note = new TagRecord("flashing_lights", "content_note", new Localized(new Dictionary<string, string> { ["en"] = "Flashing lights" }), null, false);
        Assert.Equal(["Flashing lights"], Lookup.Tags([note], "en", new PluginConfiguration()));
        Assert.Empty(Lookup.Tags([note], "en", new PluginConfiguration { AddContentNotes = false }));
    }

    [Fact]
    public async Task PeopleAreMatchedByIdOrAUniqueName()
    {
        var provider = new PersonProvider(Example.Database());
        var byImdb = await provider.GetMetadata(new PersonLookupInfo { Name = "B. Sample", ProviderIds = new() { ["Imdb"] = "nm9990001" } }, default);
        Assert.Equal("Bruno Sample", byImdb.Item.Name);
        Assert.Equal(new DateTime(1971, 2, 11, 0, 0, 0, DateTimeKind.Utc), byImdb.Item.PremiereDate);

        var byName = await provider.GetMetadata(new PersonLookupInfo { Name = "Alice Example" }, default);
        Assert.Equal(Example.Alice, byName.Item.ProviderIds[Names.ProviderIdKey]);
        Assert.Null(byName.Item.PremiereDate);

        Assert.False((await provider.GetMetadata(new PersonLookupInfo { Name = "Alice" }, default)).HasMetadata);
    }

    [Theory]
    [InlineData(null, "aired")]
    [InlineData("", "aired")]
    [InlineData("originalAirDate", "aired")]
    [InlineData("dvd", "dvd")]
    [InlineData("Digital", "digital")]
    [InlineData("tv", "tv")]
    [InlineData("absolute", "absolute")]
    [InlineData("storyArc", "aired")]
    public void JellyfinsDisplayOrdersMapToOrderings(string? displayOrder, string ordering) =>
        Assert.Equal(ordering, Lookup.Ordering(displayOrder));

    [Fact]
    public void EntriesLinkToTheirFileInTheRepository()
    {
        Assert.Equal("https://github.com/owner/repo/blob/main/data/series/3k/tv-3k9x2m7q.json", EntryUrlProvider.UrlFor(Example.Series, "owner/repo"));
        Assert.Null(EntryUrlProvider.UrlFor(Example.Arrival, "owner/repo"));
        Assert.Null(EntryUrlProvider.UrlFor("nonsense", "owner/repo"));
    }
}

using System.Security.Claims;
using Jellyfin.Data;
using Jellyfin.Database.Implementations.Entities;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Extensions.Logging.Abstractions;
using Nitrate.MetadataDb.Api;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>Language codes, searching with the library's status, the entry view and episode pages.</summary>
public class BrowseTests
{
    private readonly User _user = NewUser();
    private readonly MetadataDatabase _db = Example.Database();

    [Theory]
    [InlineData("en", "en")]
    [InlineData("EN", "en")]
    [InlineData("eng", "en")]
    [InlineData("ENG", "en")]
    [InlineData("fre", "fr")]
    [InlineData("fra", "fr")]
    [InlineData("ger", "de")]
    [InlineData("deu", "de")]
    [InlineData("chi", "zh")]
    [InlineData("pt_br", "pt-BR")]
    [InlineData("por-BR", "pt-BR")]
    [InlineData("zh-hant", "zh-Hant")]
    [InlineData("zh-yue", "zh-yue")]
    [InlineData("yue", "yue")]
    [InlineData(" fr ", "fr")]
    public void LanguageCodesAreReadInEveryForm(string code, string expected) => Assert.Equal(expected, Languages.Normalize(code));

    [Fact]
    public void BlankLanguageCodesAreNone()
    {
        Assert.Null(Languages.Normalize(null));
        Assert.Null(Languages.Normalize("  "));
        Assert.True(Languages.Same("fre", "FR"));
        Assert.False(Languages.Same("pt-BR", "pt"));
        Assert.Equal("pt", Languages.BaseOf("por_BR"));
    }

    [Theory]
    [InlineData("fr")]
    [InlineData("fre")]
    [InlineData("fra")]
    [InlineData("FR")]
    [InlineData("fr-CA")]
    [InlineData("fra-CA")]
    public void TextIsPickedByTwoOrThreeLetterCodes(string asked)
    {
        var titles = new Localized(new Dictionary<string, string> { ["en"] = "The Lighthouse Keepers", ["fr"] = "Les Gardiens du phare" });
        Assert.Equal(("Les Gardiens du phare", "fr"), titles.Pick(asked, "en"));
        Assert.Equal(("The Lighthouse Keepers", "en"), titles.Pick("deu", "eng"));
    }

    [Fact]
    public async Task ProvidersTakeAThreeLetterLibraryLanguage()
    {
        var info = new MediaBrowser.Controller.Providers.SeriesInfo { Name = "The Lighthouse Keepers", Year = 2019, MetadataLanguage = "fre" };
        var result = await new Nitrate.MetadataDb.Providers.SeriesProvider(_db).GetMetadata(info, default);
        Assert.Equal("Les Gardiens du phare", result.Item.Name);
    }

    [Fact]
    public void SearchSaysWhatIsInTheLibraryAndWhatIsMatched()
    {
        var matched = new Series { Id = Guid.NewGuid(), Name = "The Lighthouse Keepers", ProductionYear = 2019 };
        matched.ProviderIds["NitrateDb"] = Example.Series;
        var unmatched = new Movie { Id = Guid.NewGuid(), Name = "Lighthouse Keepers - The Movie" };
        unmatched.ProviderIds["Tmdb"] = "999002";
        var stranger = new Movie { Id = Guid.NewGuid(), Name = "Lighthouse at the End", ProductionYear = 1999 };
        var harbour = new Movie { Id = Guid.NewGuid(), Name = "Lighthouse Harbour (an odd name)" };
        harbour.ProviderIds["Imdb"] = "tt9990003";
        var items = new FakeLibraryItems(matched, unmatched, stranger, harbour);

        var found = Search(items, "lighthouse");

        var series = found.Single(r => r.Id == Example.Series);
        var link = Assert.Single(series.Library!);
        Assert.Equal((matched.Id, true, "NitrateDb"), (link.ItemId, link.Matched, link.LinkedBy));

        var movie = found.Single(r => r.Id == Example.Movie);
        link = Assert.Single(movie.Library!);
        Assert.Equal((unmatched.Id, false, "Tmdb"), (link.ItemId, link.Matched, link.LinkedBy));

        // A library item whose title the database search doesn't find, but whose IMDb id is an entry.
        var other = found.Single(r => r.Id == Example.OtherMovie);
        Assert.Equal(("Harbour Lights", harbour.Id), (other.Title, other.Library!.Single().ItemId));

        // A library item the database doesn't have, after the entries.
        var only = found.Last();
        Assert.Equal((null, false, "Lighthouse at the End", 1999, "movie"), (only.Id, only.InDatabase, only.Title, only.Year, only.Kind));
        Assert.False(only.Library!.Single().Matched);

        // Not in the library at all.
        Assert.Empty(Search(new FakeLibraryItems(), "lighthouse").Single(r => r.Id == Example.Series).Library!);
    }

    [Fact]
    public void SuggestionsAskForFewer()
    {
        var found = Search(new FakeLibraryItems(), "lighthouse", limit: 1, kind: "tv");
        Assert.Equal([Example.Series], found.Select(r => r.Id));
    }

    [Fact]
    public void TheEntryViewIsInTheLibrarysLanguageElseTheServersElseEnglish()
    {
        var item = new Series { Id = Guid.NewGuid(), Name = "Gardiens" };
        item.ProviderIds["NitrateDb"] = Example.Series;
        var items = new FakeLibraryItems(item) { Server = "deu" };
        items.Libraries[item.Id] = "fra";

        var view = View(items, Example.Series, null);
        Assert.Equal(("fr", "Les Gardiens du phare"), (view.Language, view.Title));
        Assert.Equal(("Les Gardiens du phare", "fr"), Field(view, "title"));
        Assert.Equal(["en", "fr"], view.Languages);
        Assert.True(view.Library.Single().Matched);
        Assert.Equal("The Lighthouse Keepers", Field(view, "original_title").Value);
        Assert.Contains(view.Orderings, o => o.Key == "dvd" && o.Episodes == 4);

        // Chosen in the page: three-letter codes too.
        Assert.Equal(("The Lighthouse Keepers", "en"), Field(View(items, Example.Series, "eng"), "title"));

        // Not in the library: the server's language; a language the entry lacks falls back to its original one.
        var notInLibrary = View(new FakeLibraryItems { Server = "ger" }, Example.Series, null);
        Assert.Equal(("de", "en"), (notInLibrary.Language, Field(notInLibrary, "title").Language));
        Assert.Equal("en", View(new FakeLibraryItems(), Example.Movie, null).Language);
    }

    [Fact]
    public void UnknownEntriesAreNotFound()
    {
        Assert.Equal(StatusCodes.Status404NotFound, Status(Controller(new FakeLibraryItems()).View("tv-00000000")));
        Assert.Equal(StatusCodes.Status404NotFound, Status(Controller(new FakeLibraryItems()).View("not an id")));
        Assert.Equal(StatusCodes.Status404NotFound, Status(Controller(new FakeLibraryItems()).Episodes(Example.Movie)));
        Assert.IsType<ForbidResult>(Controller(new FakeLibraryItems(), signedIn: false).View(Example.Series));
    }

    [Fact]
    public void EpisodesComeAPageAtATime()
    {
        var aired = Episodes(null, null, 1, 25, "en");
        Assert.Equal("aired", aired.Ordering);
        Assert.Equal([(0, 1), (1, 2), (2, 1)], aired.Seasons.Select(s => (s.Number, s.Episodes)));
        Assert.Equal(1, aired.Season); // the first regular season, not the specials
        Assert.Equal(["Arrival", "Fog"], aired.Episodes.Select(e => e.Title));

        var dvd = Episodes("dvd", null, 1, 3, "en");
        Assert.Equal((1, 1, 2, 4), (dvd.Season, dvd.Page, dvd.Pages, dvd.Total));
        Assert.Equal([1, 2, 3], dvd.Episodes.Select(e => e.Number ?? 0));
        var second = Episodes("dvd", 1, 2, 3, "en");
        Assert.Equal([4], second.Episodes.Select(e => e.Number ?? 0));
        Assert.Equal(2, Episodes("dvd", 1, 99, 3, "en").Page);

        var specials = Episodes(null, 0, 1, 25, "fra");
        Assert.Equal("Winter Night", specials.Episodes.Single().Title);
        Assert.Equal(("fr", "en"), (specials.Language, specials.Episodes.Single().TitleLanguage));
        Assert.Equal("aired", Episodes("no such ordering", null, 1, 25, "en").Ordering);
    }

    [Fact]
    public async Task OriginalLanguageAndEpisodeOriginalTitlesAreFilled()
    {
        var ids = new Dictionary<string, string> { ["NitrateDb"] = Example.Series };
        var series = await new Nitrate.MetadataDb.Providers.SeriesProvider(_db).GetMetadata(new MediaBrowser.Controller.Providers.SeriesInfo { ProviderIds = ids, MetadataLanguage = "fr" }, default);
        Assert.Equal(("en", "The Lighthouse Keepers", "Les Gardiens du phare"), (series.Item.OriginalLanguage, series.Item.OriginalTitle, series.Item.Name));

        var movie = await new Nitrate.MetadataDb.Providers.MovieProvider(_db).GetMetadata(new MediaBrowser.Controller.Providers.MovieInfo { ProviderIds = new() { ["NitrateDb"] = Example.Movie } }, default);
        Assert.Equal("en", movie.Item.OriginalLanguage);

        var episode = await new Nitrate.MetadataDb.Providers.EpisodeProvider(_db).GetMetadata(
            new MediaBrowser.Controller.Providers.EpisodeInfo { SeriesProviderIds = ids, ParentIndexNumber = 1, IndexNumber = 1, IndexNumberEnd = 2, MetadataLanguage = "fr" }, default);
        Assert.Equal(("Arrival / Fog", "Arrival / Fog"), (episode.Item.Name, episode.Item.OriginalTitle));
    }

    [Fact]
    public async Task ItemValuesAreWhatARefreshWouldFillAndWhereEachCameFrom()
    {
        using var folder = new TempFolder();
        var path = Path.Combine(folder.Path, "nitrate-metadata.sqlite");
        File.Copy(Example.Fixture("nitrate-metadata.sqlite"), path);
        using (var connection = new Microsoft.Data.Sqlite.SqliteConnection(new Microsoft.Data.Sqlite.SqliteConnectionStringBuilder { DataSource = path, Pooling = false }.ToString()))
        {
            connection.Open();
            using var command = connection.CreateCommand();
            command.CommandText = "INSERT INTO provenance VALUES ($s, 'title.fr', 'wikidata', 0), ($s, 'overview.en', 'wikipedia:en', 1), ($s, 'first_aired', 'wikidata', 0), ($s, 'content_ratings.us', 'wikidata', 0)";
            command.Parameters.AddWithValue("$s", Example.Series);
            command.ExecuteNonQuery();
        }

        var db = new MetadataDatabase(path);
        var item = new Series { Id = Guid.NewGuid(), Name = "Gardiens" };
        item.ProviderIds["NitrateDb"] = Example.Series;
        var items = new FakeLibraryItems(item) { Server = "fra" };
        var controller = new BrowseController(FakeUsers.Of(_user), db, items)
        {
            ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = new ClaimsPrincipal(new ClaimsIdentity([new Claim("Jellyfin-UserId", _user.Id.ToString())], "Test")) } },
        };

        var ok = Assert.IsType<ObjectResult>(await controller.Values(item.Id));
        var v = Assert.IsType<ItemValues>(ok.Value);
        Assert.Equal((Example.Series, "fr", "Les Gardiens du phare", "The Lighthouse Keepers", "en"), (v.EntryId, v.Language, v.Name, v.OriginalTitle, v.OriginalLanguage));
        Assert.Equal(new FieldSource("wikidata", false), v.Sources["name"]);
        // No French premise: the English one, which a contributor wrote (the encyclopedic overview's source is Wikipedia's).
        Assert.StartsWith("When the supply boat", v.Overview);
        Assert.Equal(new FieldSource(Review.Contributor, false), v.Sources["overview"]);
        Assert.Equal("wikidata", v.Sources["premiereDate"].Source);
        Assert.Equal(Review.Contributor, v.Sources["originalTitle"].Source);
        Assert.False(v.Sources.ContainsKey("tagline"));

        // An item no entry matches, and one the user can't see.
        var stranger = new Movie { Id = Guid.NewGuid(), Name = "Nothing Like It", ProductionYear = 1950 };
        controller = Controller(new FakeLibraryItems(stranger));
        Assert.Null(Assert.IsType<ItemValues>(Assert.IsType<ObjectResult>(await controller.Values(stranger.Id)).Value).EntryId);
        Assert.Equal(StatusCodes.Status404NotFound, Status(await controller.Values(Guid.NewGuid())));
    }

    private List<EntryMatch> Search(FakeLibraryItems items, string query, int limit = ReviewController.SearchLimit, string? kind = null)
    {
        var found = ReviewController.Find(_db, query, kind, null, limit);
        return ReviewController.WithLibrary(_db, items, _user, found, query, kind, limit);
    }

    private EntryView View(FakeLibraryItems items, string id, string? lang)
    {
        var ok = Assert.IsType<ObjectResult>(Controller(items).View(id, lang));
        Assert.Equal(StatusCodes.Status200OK, ok.StatusCode);
        return Assert.IsType<EntryView>(ok.Value);
    }

    private EpisodePage Episodes(string? ordering, int? season, int page, int pageSize, string lang)
    {
        var ok = Assert.IsType<ObjectResult>(Controller(new FakeLibraryItems()).Episodes(Example.Series, ordering, season, page, pageSize, lang));
        return Assert.IsType<EpisodePage>(ok.Value);
    }

    private static (string Value, string? Language) Field(EntryView view, string field) =>
        view.Fields.Where(f => f.Field == field).Select(f => (f.Value, f.Language)).Single();

    private static int? Status(ActionResult result) => Assert.IsType<ObjectResult>(result).StatusCode;

    private BrowseController Controller(FakeLibraryItems items, bool signedIn = true)
    {
        var controller = new BrowseController(FakeUsers.Of(_user), _db, items);
        var claims = signedIn ? new[] { new Claim("Jellyfin-UserId", _user.Id.ToString()) } : [];
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = new ClaimsPrincipal(new ClaimsIdentity(claims, "Test")) } };
        return controller;
    }

    private static User NewUser()
    {
        var user = new User("viewer", "Default", "Default") { Id = Guid.NewGuid() };
        user.AddDefaultPermissions();
        user.SetPermission(PermissionKind.IsAdministrator, false);
        return user;
    }
}

using System.Reflection;
using System.Security.Claims;
using Jellyfin.Data;
using Jellyfin.Database.Implementations.Entities;
using Jellyfin.Database.Implementations.Enums;
using MediaBrowser.Controller.Entities.Movies;
using MediaBrowser.Controller.Entities.TV;
using MediaBrowser.Controller.Library;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Mvc;
using Microsoft.Data.Sqlite;
using Microsoft.Extensions.Logging.Abstractions;
using Nitrate.MetadataDb.Api;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public sealed class ReviewTests : IDisposable
{
    private readonly TempFolder _folder = new();
    private readonly User _admin = NewUser("admin", admin: true);
    private readonly User _editor = NewUser("editor", admin: false);
    private readonly User _viewer = NewUser("viewer", admin: false);
    private readonly PluginConfiguration _config = new();
    private readonly MetadataDatabase _db;

    public ReviewTests()
    {
        _config.MetadataEditors = [_editor.Id.ToString("N")];
        _db = ExampleWithSources(_folder.Path);
    }

    public void Dispose() => _folder.Dispose();

    [Fact]
    public void MeSaysWhoMayReview()
    {
        Assert.Equal(new MeInfo(true, true), Value<MeInfo>(Controller(_admin).Me()));
        Assert.Equal(new MeInfo(false, true), Value<MeInfo>(Controller(_editor).Me()));
        Assert.Equal(new MeInfo(false, false), Value<MeInfo>(Controller(_viewer).Me()));
    }

    [Fact]
    public void AnySignedInUserFindsEntriesByTitleOrOutsideId()
    {
        var found = Value<List<EntryMatch>>(Controller(_viewer).Search("The Lighthouse Keepers"));
        Assert.Equal([Example.Movie, Example.Series], found.Select(r => r.Id).Order());
        var series = found.Single(r => r.Id == Example.Series);
        Assert.Equal(("series", "The Lighthouse Keepers", 2019, true), (series.Kind, series.Title, series.Year, series.ExactTitle));
        Assert.Equal("Les Gardiens du phare", series.Titles["fr"]);
        Assert.Equal(Example.Series, found[0].Id);

        Assert.Equal([Example.Movie], Value<List<EntryMatch>>(Controller(_viewer).Search("lighthouse", "mv")).Select(r => r.Id));
        Assert.Equal([Example.Bruno], Value<List<EntryMatch>>(Controller(_viewer).Search("bruno")).Select(r => r.Id));
        Assert.Equal([Example.Series], Value<List<EntryMatch>>(Controller(_viewer).Search("tt9990001")).Select(r => r.Id));
        Assert.Equal([Example.Bruno], Value<List<EntryMatch>>(Controller(_viewer).Search("nm9990001")).Select(r => r.Id));
        Execute(_folder, "INSERT INTO external_ids VALUES ($s, 'wikidata', 'Q999000002')", ("$s", Example.Movie));
        Assert.Equal([Example.Movie], Value<List<EntryMatch>>(Controller(_viewer).Search("q999000002")).Select(r => r.Id));
        Assert.Empty(Value<List<EntryMatch>>(Controller(_viewer).Search("  ")));
        Assert.Empty(Value<List<EntryMatch>>(Controller(_viewer).Search("lighthouse", "episodes")));
        Assert.Empty(Value<List<EntryMatch>>(Controller(_viewer).Search("tt0000001")));
        Assert.IsType<ForbidResult>(Controller(null).Search("lighthouse"));
    }

    [Fact]
    public void EditorsMayBeListedWithOrWithoutHyphens()
    {
        Assert.True(ReviewController.IsEditor(_viewer, new PluginConfiguration { MetadataEditors = [_viewer.Id.ToString("D")] }));
        Assert.False(ReviewController.IsEditor(_viewer, new PluginConfiguration { MetadataEditors = ["not a guid", Guid.NewGuid().ToString()] }));
    }

    [Fact]
    public void ReviewListsEveryValueWithItsSource()
    {
        var review = Value<EntryReview>(Controller(_editor).EntryReview(Example.Series));

        Assert.Equal((Example.Series, "series", "The Lighthouse Keepers"), (review.Id, review.Kind, review.Title));
        Assert.Null(review.Locked);

        var fields = review.Fields.ToDictionary(f => f.Field);
        Assert.Equal(new ReviewField("title.en", "The Lighthouse Keepers", null, "wikidata", false), fields["title.en"]);
        Assert.Equal(new ReviewField("overview.en", "Two keepers on a remote island.", null, "wikipedia:en", true), fields["overview.en"]);
        Assert.Equal(("Les Gardiens du phare", "contributor"), (fields["title.fr"].Value, fields["title.fr"].Source));
        Assert.Equal(("Drama, Mystery", "contributor"), (fields["genres"].Value, fields["genres"].Source));
        Assert.Equal("Alice Example (actor, Maud), Bruno Sample (creator)", fields["credits"].Value);
        Assert.Equal("999001", fields["external_ids.tvdb"].Value);
        Assert.Equal("15", fields["content_ratings.GB"].Value);
        Assert.Equal("aired (default), 4 episodes", fields["orderings.aired"].Value);
        Assert.Equal("dvd (default), US discs, 4 episodes", fields["orderings.dvd"].Value);
        Assert.Equal(("Island (setting)", "contributor", false), (fields["tags.island"].Value, fields["tags.island"].Source, fields["tags.island"].AiGenerated));
        Assert.Equal(("wikipedia:en", true), (fields["tags.isolation"].Source, fields["tags.isolation"].AiGenerated));

        Assert.Collection(
            review.Records,
            r => Assert.Equal(new ReviewRecord("wikidata", "Q999001", "2026-11-01", "https://www.wikidata.org/wiki/Q999001"), r),
            r => Assert.Equal("https://en.wikipedia.org/wiki/The_Lighthouse_Keepers_%28TV_series%29", r.Url),
            r => Assert.Null(r.Url));
    }

    [Fact]
    public void ReviewFindsWhatIsMissing()
    {
        var review = Value<EntryReview>(Controller(_admin).EntryReview(Example.Series));

        Assert.Equal(
            [("episodes.overview", "4 of 4 episodes have no overview.")],
            review.Gaps.Select(g => (g.Field, g.Message)));
        Assert.Equal(new CoverageInfo(2, 1, 4, 4, 0, 4, 4, 90), review.Coverage);
        Assert.False(review.EpisodeGapsTruncated);
        Assert.Collection(
            review.EpisodeGaps!,
            e => Assert.Equal((Example.WinterNight, 0, 1, "overview"), (e.Id, e.Season, e.Number, string.Join(',', e.Missing))),
            e => Assert.Equal((Example.Arrival, 1, 1), (e.Id, e.Season, e.Number)),
            e => Assert.Equal(Example.Fog, e.Id),
            e => Assert.Equal((Example.Return, 2, 1), (e.Id, e.Season, e.Number)));

        var movie = Value<EntryReview>(Controller(_admin).EntryReview(Example.Movie));
        Assert.Equal(("movie", "The Lighthouse Keepers: The Film"), (movie.Kind, movie.Title));
        Assert.Equal(["overview.en"], movie.Gaps.Select(g => g.Field));
        Assert.Null(movie.EpisodeGaps);
        Assert.Equal("GB 2021-10-01 (theatrical)", movie.Fields.Single(f => f.Field == "release_dates").Value);

        var person = Value<EntryReview>(Controller(_admin).EntryReview(Example.Alice));
        Assert.Equal(("person", "Alice Example"), (person.Kind, person.Title));
        Assert.Equal(["biography.en"], person.Gaps.Select(g => g.Field));
        Assert.Equal("1980-05", person.Fields.Single(f => f.Field == "birth_date").Value);
    }

    [Fact]
    public void LongTextIsCutWithTheWholeTextBesideIt()
    {
        Execute(_folder, "INSERT INTO texts VALUES ($id, 'overview', 'de', $v)", ("$id", Example.Series), ("$v", new string('x', 400)));

        var field = Value<EntryReview>(Controller(_admin).EntryReview(Example.Series)).Fields.Single(f => f.Field == "overview.de");
        Assert.Equal(301, field.Value.Length);
        Assert.EndsWith("…", field.Value, StringComparison.Ordinal);
        Assert.Equal(400, field.FullText!.Length);
    }

    [Fact]
    public void LocksAreShown()
    {
        Execute(_folder, "INSERT INTO locks VALUES ($id, '2026-12-01', 'Checked against the broadcaster''s listings.')", ("$id", Example.Movie));
        Assert.Equal(new LockInfo("2026-12-01", "Checked against the broadcaster's listings."), Value<EntryReview>(Controller(_admin).EntryReview(Example.Movie)).Locked);
    }

    [Theory]
    [InlineData("tv-3k9x2m7Q")]
    [InlineData("tv-3k9x2m7")]
    [InlineData("tv-3k9x2m7qq")]
    [InlineData("tv-3k9x2m7i")]
    [InlineData("xx-3k9x2m7q")]
    [InlineData("tv_3k9x2m7q")]
    [InlineData("' OR 1=1 --")]
    [InlineData("ep-7d1q9w3e")]
    public void BadIdsAreRejected(string id) =>
        Assert.Equal(StatusCodes.Status400BadRequest, Status(Controller(_editor).EntryReview(id)));

    [Fact]
    public void UnknownIdsAreNotFoundAndOnlyEditorsMayReview()
    {
        Assert.Equal(StatusCodes.Status404NotFound, Status(Controller(_editor).EntryReview("tv-00000000")));
        Assert.IsType<ForbidResult>(Controller(_viewer).EntryReview(Example.Series));
        Assert.IsType<ForbidResult>(Controller(_viewer).EntryReview("not an id"));
        Assert.IsType<ForbidResult>(Controller(_viewer).Coverage());
        Assert.IsType<ForbidResult>(Controller(null).Me());
    }

    [Fact]
    public void CoverageListsLibraryItemsWorstFirst()
    {
        var series = new Series { Id = Guid.NewGuid(), Name = "The Lighthouse Keepers" };
        series.ProviderIds["NitrateDb"] = Example.Series;
        var movie = new Movie { Id = Guid.NewGuid(), Name = "The Lighthouse Keepers: The Film" };
        movie.ProviderIds["NitrateDb"] = Example.Movie;
        var stray = new Movie { Id = Guid.NewGuid(), Name = "Unknown" };
        stray.ProviderIds["NitrateDb"] = "mv-00000000";
        var other = new Movie { Id = Guid.NewGuid(), Name = "No id" };

        var items = Controller(_admin).CoverageOf([series, movie, stray, other], 100);
        Assert.Collection(
            items,
            i => Assert.Equal((Example.Movie, movie.Id, "movie", 60, "overview.en"), (i.NitrateDbId, i.ItemId, i.Kind, i.Score, i.Gaps.Single().Field)),
            i => Assert.Equal((Example.Series, series.Id, "series", 90), (i.NitrateDbId, i.ItemId, i.Kind, i.Score)));
        Assert.Single(Controller(_admin).CoverageOf([series, movie], 1));
    }

    [Theory]
    [InlineData("Plain text.", "Plain text.")]
    [InlineData("<b>Bold</b> move", "Bold move")]
    [InlineData("A <script>alert(1)</script> B", "A alert(1) B")]
    [InlineData("<img src=x onerror=alert(1)>Title", "Title")]
    [InlineData("<scr<b>ipt>x", "x")]
    [InlineData("Before<!-- hidden -->After", "BeforeAfter")]
    [InlineData("Unclosed <a href='x'", "Unclosed")]
    [InlineData("1 < 2 and 3 > 2", "1 < 2 and 3 > 2")]
    [InlineData("I <3 it", "I <3 it")]
    [InlineData("Line one\nLine two", "Line one\nLine two")]
    [InlineData("Tab\there\r\nbell\u0007", "Tabhere\nbell")]
    [InlineData("evil\u202Etxt.exe", "eviltxt.exe")]
    [InlineData("\u2066isolate\u2069 \u200Bzero\uFEFF", "isolate zero")]
    [InlineData("<p></p>", null)]
    [InlineData("", null)]
    [InlineData(null, null)]
    public void TextIsCleanedOfMarkupAndUnsafeCharacters(string? text, string? cleaned) =>
        Assert.Equal(cleaned, TextSafety.Clean(text));

    [Fact]
    public void LocalizedTextIsCleanedAsItIsRead()
    {
        var text = new Localized(new Dictionary<string, string> { ["en"] = "<i>Fog</i>\u202E", ["fr"] = "<br/>" });
        Assert.Equal("Fog", text.Text("en", null));
        Assert.False(text.All.ContainsKey("fr"));
        Assert.Equal(["Island", "Isolation"], Providers.Lookup.Tags(
            [new TagRecord("a", "theme", new Localized(new Dictionary<string, string> { ["en"] = "<b>Island</b>" }), null, false),
             new TagRecord("b", "theme", new Localized(new Dictionary<string, string> { ["en"] = "Isolation\u200B" }), null, false)],
            "en",
            new PluginConfiguration()));
    }

    [Fact]
    public void LinksAreMadeOnlyForWikidataAndWikipedia()
    {
        Assert.Equal("https://www.wikidata.org/wiki/Q42", Review.Url("wikidata", "Q42"));
        Assert.Null(Review.Url("wikidata", "Q42/../x"));
        Assert.Equal("https://pt.wikipedia.org/wiki/S%C3%A3o_Paulo", Review.Url("wikipedia:pt", "São Paulo"));
        Assert.Equal("https://en.wikipedia.org/wiki/AC%2FDC%3F", Review.Url("wikipedia:en", "AC/DC?"));
        Assert.Null(Review.Url("wikipedia:evil.example/x", "Page"));
        Assert.Null(Review.Url("tvmaze", "123"));
    }

    private ReviewController Controller(User? user)
    {
        var controller = new ReviewController(FakeUsers.Of(_admin, _editor, _viewer), FakeLibrary.Create(), _db, NullLogger<ReviewController>.Instance, () => _config, new FakeLibraryItems());
        var claims = user is null ? [] : new[] { new Claim("Jellyfin-UserId", user.Id.ToString()) };
        controller.ControllerContext = new ControllerContext { HttpContext = new DefaultHttpContext { User = new ClaimsPrincipal(new ClaimsIdentity(claims, "Test")) } };
        return controller;
    }

    private static T Value<T>(ActionResult result)
    {
        var ok = Assert.IsType<ObjectResult>(result);
        Assert.Equal(StatusCodes.Status200OK, ok.StatusCode);
        return Assert.IsType<T>(ok.Value);
    }

    private static int? Status(ActionResult result) => Assert.IsType<ObjectResult>(result).StatusCode;

    private static User NewUser(string name, bool admin)
    {
        var user = new User(name, "Default", "Default") { Id = Guid.NewGuid() };
        user.AddDefaultPermissions();
        user.SetPermission(PermissionKind.IsAdministrator, admin);
        return user;
    }

    /// <summary>A copy of the example database, with provenance and source records added to the series as an import would.</summary>
    private static MetadataDatabase ExampleWithSources(string folder)
    {
        var path = Path.Combine(folder, "nitrate-metadata.sqlite");
        File.Copy(Example.Fixture("nitrate-metadata.sqlite"), path);
        var s = ("$s", (object)Example.Series);
        Execute(path, "INSERT INTO provenance VALUES ($s, 'title.en', 'wikidata', 0), ($s, 'overview.en', 'wikipedia:en', 1), ($s, 'first_aired', 'wikidata', 0)", s);
        Execute(path, "INSERT INTO entity_sources VALUES ($s, 'wikidata', 'Q999001', '2026-11-01'), ($s, 'wikipedia:en', 'The Lighthouse Keepers (TV series)', '2026-11-01'), ($s, 'zz-other', 'x', '2026-11-01')", s);
        return new MetadataDatabase(path);
    }

    private static void Execute(TempFolder folder, string sql, params (string Name, object Value)[] args) =>
        Execute(Path.Combine(folder.Path, "nitrate-metadata.sqlite"), sql, args);

    private static void Execute(string path, string sql, params (string Name, object Value)[] args)
    {
        using var connection = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Pooling = false }.ToString());
        connection.Open();
        using var command = connection.CreateCommand();
        command.CommandText = sql;
        foreach (var (name, value) in args)
        {
            command.Parameters.AddWithValue(name, value);
        }

        command.ExecuteNonQuery();
    }
}

/// <summary>An IUserManager that knows a few users; anything else it's asked throws.</summary>
public class FakeUsers : DispatchProxy
{
    private Dictionary<Guid, User> _users = [];

    public static IUserManager Of(params User[] users)
    {
        var proxy = Create<IUserManager, FakeUsers>();
        ((FakeUsers)(object)proxy)._users = users.ToDictionary(u => u.Id);
        return proxy;
    }

    protected override object? Invoke(MethodInfo? targetMethod, object?[]? args) => targetMethod?.Name switch
    {
        nameof(IUserManager.GetUserById) => _users.GetValueOrDefault((Guid)args![0]!),
        _ => throw new NotSupportedException(targetMethod?.Name),
    };
}

/// <summary>An ILibraryManager for tests that don't reach the library: anything asked of it throws.</summary>
public class FakeLibrary : DispatchProxy
{
    public static ILibraryManager Create() => Create<ILibraryManager, FakeLibrary>();

    protected override object? Invoke(MethodInfo? targetMethod, object?[]? args) => throw new NotSupportedException(targetMethod?.Name);
}

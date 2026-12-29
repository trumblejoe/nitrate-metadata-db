using Nitrate.MetadataDb.Database;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public class MetadataDatabaseTests
{
    private readonly MetadataDatabase _db = Example.Database();

    [Fact]
    public void FindsEntriesByExternalIdWithinTheirKind()
    {
        Assert.Equal(Example.Series, _db.FindByExternalId("tv", "tvdb", "999001"));
        Assert.Null(_db.FindByExternalId("mv", "tvdb", "999001"));
        Assert.Equal(Example.Bruno, _db.FindByExternalId("pp", "imdb", "nm9990001"));
    }

    [Fact]
    public void SearchPutsExactTitlesAndCloseYearsFirst()
    {
        var hits = _db.Search("tv", "The Lighthouse Keepers", 2019);
        var hit = Assert.Single(hits);
        Assert.Equal(Example.Series, hit.Id);
        Assert.True(hit.ExactTitle);
        Assert.Equal(2019, hit.Year);

        Assert.False(Assert.Single(_db.Search("tv", "lighthouse", null)).ExactTitle);
        Assert.True(Assert.Single(_db.Search("tv", "Les Gardiens du phare", null)).ExactTitle);
        Assert.Equal(Example.Movie, Assert.Single(_db.Search("mv", "lighthouse keepers film", null)).Id);
        Assert.Empty(_db.Search("tv", "nothing like it", null));
        Assert.Empty(_db.Search("tv", "  --  ", null));
    }

    [Fact]
    public void ReadsASeriesWithItsTextGenresAndCredits()
    {
        var s = Assert.IsType<SeriesRecord>(_db.Series(Example.Series));
        Assert.Equal("The Lighthouse Keepers", s.Text("title").Text("en", "en"));
        Assert.Equal("Les Gardiens du phare", s.Text("title").Text("fr-CA", "en"));
        Assert.Equal("ended", s.Status);
        Assert.Equal(["Drama", "Mystery"], s.Genres.Select(g => g.Text("en", null)));
        Assert.Equal(["Example One"], s.Networks);
        Assert.Equal("15", s.ContentRatings["GB"]);
        Assert.Collection(
            s.Credits,
            c => Assert.Equal((Example.Alice, "actor", "Maud", "Alice Example"), (c.PersonId, c.Role, c.Character, c.PersonName.Text("en", null))),
            c => Assert.Equal((Example.Bruno, "creator", (string?)null), (c.PersonId, c.Role, c.Character)));
    }

    [Fact]
    public void NumbersEpisodesInEachOrdering()
    {
        Assert.Equal(Example.Return, _db.EpisodeByNumber(Example.Series, "aired", 2, 1)?.Id);
        Assert.Equal(Example.WinterNight, _db.EpisodeByNumber(Example.Series, "aired", 0, 1)?.Id);
        Assert.Equal(Example.WinterNight, _db.EpisodeByNumber(Example.Series, "dvd", 1, 3)?.Id);
        Assert.Null(_db.EpisodeByNumber(Example.Series, "aired", 1, 3));

        var special = _db.Episode(Example.WinterNight, "aired")!;
        Assert.Equal((0, 1), (special.Season, special.Number));
        Assert.Equal(new SpecialPlacementRecord(2, 1, null), special.Placement);
        Assert.Null(_db.Episode(Example.WinterNight, "dvd")!.Placement);
        Assert.Equal(4, _db.EpisodeCount(Example.Series, "aired"));
        Assert.Equal(3, _db.EpisodeCount(Example.Series, "fan-no-special"));
    }

    [Fact]
    public void ReadsSpecialsWithTheirKind()
    {
        var specials = _db.Specials(Example.Series, "aired");
        var special = Assert.Single(specials);
        Assert.Equal(Example.WinterNight, special.Id);
        Assert.Equal("special", special.Kind);
        Assert.False(special.IsBonus);
        Assert.Empty(special.Parts!);
        Assert.Null(special.CutOf);
        Assert.Null(_db.Episode(Example.Return, "aired")!.Kind);
        Assert.True((special with { Kind = "recap" }).IsBonus);
    }

    [Fact]
    public void ReadsEditionsBestFirst()
    {
        var movie = _db.Editions(Example.Movie);
        Assert.Equal(["us-4k-extended", "us-bluray"], movie.Select(e => e.Key));
        var best = movie[0];
        Assert.Equal((1, "uhd_bluray", "2160p", "dolby_atmos", "7.1.4", 2), (best.Rank, best.Format, best.Resolution, best.AudioFormat, best.AudioChannels, best.Discs));
        Assert.Equal(["dolby_vision", "hdr10"], best.Hdr);
        Assert.Equal(["free"], best.Regions);
        Assert.Equal(116, best.RuntimeMinutes);
        Assert.Null(movie[1].RuntimeMinutes);
        Assert.Equal("Extended Edition", best.CutName.Text("en", null));
        Assert.Empty(movie[1].Hdr);
        Assert.Equal(Localized.Empty.All, movie[1].CutName.All);

        var series = _db.Editions(Example.Series);
        Assert.Equal([("us-bluray", "dvd"), ("uk-dvd", "dvd-uk")], series.Select(e => (e.Key, e.Ordering!)));
        Assert.Empty(_db.Editions("tv-nothing0"));
    }

    [Fact]
    public void CountsEachSeasonsEpisodesInAnOrdering()
    {
        Assert.Equal([new SeasonCount(0, 1), new SeasonCount(1, 2), new SeasonCount(2, 1)], _db.SeasonCounts(Example.Series, "aired"));
        Assert.Equal([new SeasonCount(1, 4)], _db.SeasonCounts(Example.Series, "dvd"));
        Assert.Empty(_db.SeasonCounts(Example.Series, "no-such-ordering"));
    }

    [Fact]
    public void ReadsEachOrderingsTypeDefaultAndMaker()
    {
        var orderings = _db.Orderings(Example.Series).ToDictionary(o => o.Key);
        Assert.Equal(["aired", "dvd", "dvd-uk", "fan-no-special"], orderings.Keys);
        Assert.True(orderings["aired"].IsDefault);
        Assert.Equal(("dvd", true, "US discs"), (orderings["dvd"].Type, orderings["dvd"].IsDefault, orderings["dvd"].Name.Text("en", null)));
        Assert.Equal(("dvd", false), (orderings["dvd-uk"].Type, orderings["dvd-uk"].IsDefault));

        var fan = orderings["fan-no-special"];
        Assert.Equal(("fan", false, "1.0", "2021"), (fan.Type, fan.IsDefault, fan.Version, fan.Released));
        Assert.Equal("Example Fan Edits", Assert.Single(fan.MadeBy).Name);
    }

    [Fact]
    public void FindsEpisodesByAirDateAndSeasonsByNumber()
    {
        Assert.Equal(Example.Fog, _db.EpisodeByAirDate(Example.Series, new DateOnly(2019, 3, 8), "aired")?.Id);
        Assert.Null(_db.EpisodeByAirDate(Example.Series, new DateOnly(2019, 3, 9), "aired"));

        var specials = _db.Season(Example.Series, "aired", 0)!;
        Assert.Equal("Specials", specials.Name.Text("en", null));
        Assert.Equal(1, specials.EpisodeCount);
        Assert.Null(_db.Season(Example.Series, "aired", 3));
    }

    [Fact]
    public void ReadsMoviesPeopleAndMeta()
    {
        var m = _db.Movie(Example.Movie)!;
        Assert.Equal(2021, m.Year);
        Assert.Equal("One more night.", m.Text("tagline").Text("en", "en"));
        Assert.Equal(new ReleaseRecord("GB", "2021-10-01", "theatrical"), Assert.Single(m.Releases));

        var p = _db.Person(Example.Alice)!;
        Assert.Equal("1980-05", p.BirthDate);
        Assert.Equal("CC-BY-SA-4.0", _db.Meta()["license"]);
        Assert.Equal(MetadataDatabase.SupportedSchemaVersion, MetadataDatabase.SchemaVersionOf(Example.Fixture("nitrate-metadata.sqlite")));
    }

    [Fact]
    public void NothingIsFoundWithoutADatabase()
    {
        var missing = new MetadataDatabase(Path.Combine(Path.GetTempPath(), "no-such-database.sqlite"));
        Assert.False(missing.Exists);
        Assert.Null(missing.Series(Example.Series));
        Assert.Empty(missing.Search("tv", "lighthouse", null));
    }

    [Theory]
    [InlineData("Les Gardiens de l'Île", "les gardiens de l ile")]
    [InlineData("  WALL·E  ", "wall e")]
    [InlineData("Amélie", "amelie")]
    public void TitlesAreComparedWithoutCaseAccentsOrPunctuation(string title, string normalized) =>
        Assert.Equal(normalized, MetadataDatabase.Normalize(title));

    [Fact]
    public void TextFallsBackFromVariantToLanguageToOriginalToEnglish()
    {
        var text = new Localized(new Dictionary<string, string> { ["en"] = "Fog", ["pt"] = "Nevoeiro", ["ja"] = "霧", ["zh-Hant"] = "霧中" });
        Assert.Equal(("Nevoeiro", "pt"), text.Pick("pt-BR", "ja"));
        Assert.Equal(("霧", "ja"), text.Pick("de", "ja"));
        Assert.Equal(("Fog", "en"), text.Pick("de", "ko"));
        Assert.Equal(("霧中", "zh-Hant"), text.Pick("zh", null));
        Assert.Null(Localized.Empty.Pick("en", "en"));
    }

    [Fact]
    public void CollectionsHoldTitlesInReleaseOrderAndNameTheOnesNotHere()
    {
        var films = _db.Collection("co-2n4p6r8t")!;
        Assert.Equal("series", films.Kind);
        Assert.Equal("999003", films.ExternalIds["tmdb"]);
        Assert.Equal([Example.Movie, null], films.Items.Select(i => i.Id));
        Assert.Equal("The Lighthouse Keepers: Landfall", films.Items[1].Title);
        Assert.Equal("999004", films.Items[1].ExternalIds["tmdb"]);

        var franchise = _db.Collection("co-5s7v9x1z")!;
        Assert.Equal(["tv", "co"], franchise.Items.Select(i => i.Id![..2]));
        Assert.Equal([Example.Movie, Example.Series, "Q999000004"], franchise.Orders["story"].Items);
        Assert.Equal("Story order", franchise.Orders["story"].Name.All["en"]);
        Assert.Equal(["co-2n4p6r8t", "co-5s7v9x1z"], _db.Collections().Select(c => c.Id));
        Assert.Equal(["co-2n4p6r8t"], _db.CollectionsOf(Example.Movie).Select(c => c.Id));
        Assert.Null(_db.Collection("co-00000000"));
    }

    [Fact]
    public void TheCompanionGetsEveryCollectionWithItsTitlesNamedAndDated()
    {
        using var json = System.Text.Json.JsonDocument.Parse(Nitrate.MetadataDb.Api.CollectionFeed.Json(_db, "xx")!);
        Assert.Equal(1, json.RootElement.GetProperty("Contract").GetInt32());
        var films = json.RootElement.GetProperty("Collections").EnumerateArray().Single(c => c.GetProperty("Id").GetString() == "co-2n4p6r8t");
        var items = films.GetProperty("Items").EnumerateArray().ToList();
        // Here: by its id, with its name, date and ids. Not here: by name, date and ids alone.
        Assert.Equal(Example.Movie, items[0].GetProperty("Id").GetString());
        Assert.False(string.IsNullOrEmpty(items[0].GetProperty("Title").GetString()));
        Assert.StartsWith("20", items[0].GetProperty("Released").GetString(), StringComparison.Ordinal);
        Assert.True(items[0].GetProperty("ExternalIds").TryGetProperty("tmdb", out _));
        Assert.Equal(System.Text.Json.JsonValueKind.Null, items[1].GetProperty("Id").ValueKind);
        Assert.Equal("The Lighthouse Keepers: Landfall", items[1].GetProperty("Title").GetString());

        Assert.Null(Nitrate.MetadataDb.Api.CollectionFeed.Json(new MetadataDatabase("/nowhere.sqlite"), null));

        // Names come in whatever language there is; a description only in the one asked for, or English.
        var texts = new Localized(new Dictionary<string, string> { ["ja"] = "x" });
        Assert.Equal("x", Nitrate.MetadataDb.Api.CollectionFeed.NameIn(texts, "en"));
        Assert.Null(Nitrate.MetadataDb.Api.CollectionFeed.OverviewIn(texts, "en"));
        Assert.Equal("x", Nitrate.MetadataDb.Api.CollectionFeed.OverviewIn(texts, "ja"));
        var method = typeof(Plugin).GetMethod("CollectionsJson", [typeof(string)]);
        Assert.Equal(typeof(string), method?.ReturnType);
    }

    [Fact]
    public void ADatabaseFromBeforeCollectionsStillReads()
    {
        var old = Path.Combine(Path.GetTempPath(), Guid.NewGuid().ToString("N") + ".sqlite");
        File.Copy(Example.Fixture("nitrate-metadata.sqlite"), old);
        try
        {
            using (var c = new Microsoft.Data.Sqlite.SqliteConnection("Data Source=" + old + ";Pooling=False"))
            {
                c.Open();
                using var command = c.CreateCommand();
                command.CommandText = "DROP TABLE collection_items; DROP TABLE collections; CREATE TABLE collections (id TEXT, name TEXT)";
                command.ExecuteNonQuery();
            }

            var db = new MetadataDatabase(old);
            Assert.NotNull(db.Movie(Example.Movie));
            Assert.Null(db.Movie(Example.Movie)!.Collection);
            Assert.Empty(db.Collections());
            Assert.Empty(db.CollectionsOf(Example.Movie));
            Assert.Null(Nitrate.MetadataDb.Api.CollectionFeed.Json(db, "en"));
        }
        finally
        {
            File.Delete(old);
        }
    }
}

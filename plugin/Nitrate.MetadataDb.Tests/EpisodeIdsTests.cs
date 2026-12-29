using MediaBrowser.Controller.Providers;
using Microsoft.Data.Sqlite;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>Ids an episode has from another episode of its series, as after changing the series' episode order.</summary>
public sealed class EpisodeIdsTests : IDisposable
{
    private readonly TempFolder _folder = new();
    private readonly MetadataDatabase _db;

    public EpisodeIdsTests()
    {
        // The example's aired S01E01 (Arrival) and S02E01 (Return) known to IMDb; Winter Night, S01E03 on the US discs, to nobody.
        var path = Path.Combine(_folder.Path, "db.sqlite");
        File.Copy(Example.Fixture("nitrate-metadata.sqlite"), path);
        using (var c = new SqliteConnection($"Data Source={path};Pooling=False"))
        {
            c.Open();
            using var command = c.CreateCommand();
            command.CommandText = $"INSERT INTO external_ids (entity_id, source, value) VALUES ('{Example.Arrival}', 'imdb', 'tt5000001'), ('{Example.Return}', 'imdb', 'tt5000003')";
            command.ExecuteNonQuery();
        }

        _db = new MetadataDatabase(path);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        _folder.Dispose();
    }

    private static EpisodeInfo Info(int number, params (string Key, string Value)[] ids) => new()
    {
        SeriesProviderIds = new() { [Names.ProviderIdKey] = Example.Series },
        SeriesDisplayOrder = "dvd",
        ParentIndexNumber = 1,
        IndexNumber = number,
        ProviderIds = ids.ToDictionary(i => i.Key, i => i.Value, StringComparer.OrdinalIgnoreCase),
    };

    [Fact]
    public void AnItemBecomingAnotherEpisodeLosesEveryIdOfTheOldOne()
    {
        // TMDB's isn't in the database, but it came with the old episode all the same.
        var info = Info(3, (Names.ProviderIdKey, Example.Return), ("Imdb", "tt5000003"), ("Tmdb", "42"), ("Other", "kept"));

        Assert.True(EpisodeIds.BeforeReplacing(_db, info));
        Assert.Equal([Names.ProviderIdKey, "Other"], info.ProviderIds.Keys.Order());
    }

    [Fact]
    public void TheNewEpisodesOwnIdStaysWhenTheItemAlreadyHasIt()
    {
        var info = Info(4, (Names.ProviderIdKey, Example.Arrival), ("Imdb", "tt5000003"), ("Tmdb", "42"));

        Assert.True(EpisodeIds.BeforeReplacing(_db, info));
        Assert.Equal("tt5000003", info.ProviderIds["Imdb"]);
        Assert.False(info.ProviderIds.ContainsKey("Tmdb"));
    }

    [Fact]
    public void AnEpisodeThatStaysTheSameKeepsItsIds()
    {
        var info = Info(1, (Names.ProviderIdKey, Example.Arrival), ("Imdb", "tt5000001"), ("Tmdb", "42"));

        Assert.False(EpisodeIds.BeforeReplacing(_db, info));
        Assert.False(EpisodeIds.AfterRefresh(_db, info));
        Assert.Equal(3, info.ProviderIds.Count);
    }

    [Fact]
    public void AnotherEpisodesIdPutBackDuringTheRefreshGoesAgain()
    {
        var info = Info(3, (Names.ProviderIdKey, Example.WinterNight), ("Imdb", "tt5000003"), ("Tmdb", "42"));

        Assert.True(EpisodeIds.AfterRefresh(_db, info));
        Assert.False(info.ProviderIds.ContainsKey("Imdb"));
        Assert.Equal("42", info.ProviderIds["Tmdb"]); // not known to be another episode's
    }

    [Fact]
    public void AnItemWhoseDetailsWereNotReplacedKeepsTheIdsThatGoWithThem()
    {
        var info = Info(3, (Names.ProviderIdKey, Example.Return), ("Imdb", "tt5000003"));

        Assert.False(EpisodeIds.AfterRefresh(_db, info));
        Assert.Equal("tt5000003", info.ProviderIds["Imdb"]);
    }

    [Fact]
    public void AnIdThatDiffersFromTheDatabasesOwnIsLeftForAnAdmin()
    {
        var info = Info(1, (Names.ProviderIdKey, Example.Arrival), ("Imdb", "tt5000003"));

        Assert.False(EpisodeIds.BeforeReplacing(_db, info));
        Assert.False(EpisodeIds.AfterRefresh(_db, info));
    }

    [Fact]
    public void AFileHoldingSeveralEpisodesKeepsAnIdOfAnyOfThem()
    {
        var info = Info(3, (Names.ProviderIdKey, Example.WinterNight), ("Imdb", "tt5000003"));
        info.IndexNumberEnd = 4;

        Assert.False(EpisodeIds.AfterRefresh(_db, info));
    }

    [Fact]
    public void AnEpisodeOrSeriesTheDatabaseDoesNotKnowIsLeftAlone()
    {
        var unknownNumber = Info(9, ("Imdb", "tt5000003"));
        var unknownSeries = Info(3, (Names.ProviderIdKey, Example.Return), ("Imdb", "tt5000003"));
        unknownSeries.SeriesProviderIds = new();

        Assert.All([unknownNumber, unknownSeries], i => Assert.False(EpisodeIds.BeforeReplacing(_db, i) || EpisodeIds.AfterRefresh(_db, i)));
    }
}

using MediaBrowser.Controller.Providers;
using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Providers;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>Items with several providers' ids: agreeing, conflicting, and ids the item already has.</summary>
public class ProviderIdTests
{
    // The example film is TMDB 999002; Harbour Lights is IMDb tt9990003. The series is TVDB 999001, IMDb tt9990001.
    private static MovieInfo Conflicting() => new()
    {
        Name = "Harbour Lights",
        Year = 2015,
        Path = "/films/Harbour Lights (2015)/Harbour Lights.mkv",
        ProviderIds = new() { ["Tmdb"] = "999002", ["Imdb"] = "tt9990003" },
    };

    [Fact]
    public async Task IdsPointingToDifferentEntriesMatchNothingAndAreNoted()
    {
        var notes = new IdNotes(null);
        var provider = new MovieProvider(Example.Database(), notes);

        // Not even by its exact title and year: the ids say something is wrong.
        Assert.False((await provider.GetMetadata(Conflicting(), default)).HasMetadata);

        var note = Assert.Single(notes.All);
        Assert.Equal(("conflict", "mv", "Harbour Lights", 2015), (note.Problem, note.Kind, note.Title, note.Year));
        Assert.Equal(
            [new IdPointer("Imdb", "tt9990003", Example.OtherMovie), new IdPointer("Tmdb", "999002", Example.Movie)],
            note.Ids);

        // Identify offers each entry the ids point to, IMDb's first for a film.
        var found = await provider.GetSearchResults(Conflicting(), default);
        Assert.Equal([Example.OtherMovie, Example.Movie], found.Select(r => r.ProviderIds[Names.ProviderIdKey]));

        // A second refresh notes it once.
        await provider.GetMetadata(Conflicting(), default);
        Assert.Single(notes.All);
    }

    [Fact]
    public async Task ChoosingAnEntryInIdentifyClearsTheConflict()
    {
        var notes = new IdNotes(null);
        var provider = new MovieProvider(Example.Database(), notes);
        await provider.GetMetadata(Conflicting(), default);

        // Identify gives the item the chosen result's ids, its own NitrateDb id among them.
        var chosen = Conflicting();
        chosen.ProviderIds = new() { [Names.ProviderIdKey] = Example.OtherMovie, ["Imdb"] = "tt9990003" };
        var result = await provider.GetMetadata(chosen, default);

        Assert.True(result.HasMetadata);
        Assert.Equal("Harbour Lights", result.Item.Name);
        Assert.Empty(notes.All);
    }

    [Fact]
    public async Task IdsTheDatabaseDoesNotKnowDoNotStopAMatch()
    {
        var info = new MovieInfo { Name = "Whatever", ProviderIds = new() { ["Tmdb"] = "999002", ["Imdb"] = "tt0000001" } };
        var result = await new MovieProvider(Example.Database()).GetMetadata(info, default);

        Assert.True(result.QueriedById);
        Assert.Equal(Example.Movie, result.Item.ProviderIds[Names.ProviderIdKey]);
    }

    [Fact]
    public async Task IdsTheItemAlreadyHasAreNeverReplaced()
    {
        var notes = new IdNotes(null);
        var provider = new SeriesProvider(Example.Database(), notes);
        var info = new SeriesInfo { Name = "The Lighthouse Keepers", Path = "/tv/The Lighthouse Keepers", ProviderIds = new() { ["Tvdb"] = "999001", ["Imdb"] = "tt1234567" } };

        var result = await provider.GetMetadata(info, default);

        Assert.True(result.HasMetadata);
        Assert.Equal("999001", result.Item.ProviderIds["Tvdb"]);
        Assert.False(result.Item.ProviderIds.ContainsKey("Imdb"), "the item's own IMDb id stays: ours isn't offered in its place");
        var note = Assert.Single(notes.All);
        Assert.Equal(("differs", "tv", Example.Series), (note.Problem, note.Kind, note.Entry));
        Assert.Equal([new IdPointer("Imdb", "tt1234567", null)], note.Ids);
        Assert.Equal("tt9990001", note.Database["Imdb"]);

        // Once the item's id is corrected (or removed), the note goes.
        info.ProviderIds["Imdb"] = "tt9990001";
        await provider.GetMetadata(info, default);
        Assert.Empty(notes.All);
    }

    [Fact]
    public async Task MissingIdsAreAdded()
    {
        var info = new SeriesInfo { Name = "The Lighthouse Keepers", ProviderIds = new() { ["Tvdb"] = "999001" } };
        var result = await new SeriesProvider(Example.Database(), new IdNotes(null)).GetMetadata(info, default);

        Assert.Equal("tt9990001", result.Item.ProviderIds["Imdb"]);
    }

    [Fact]
    public void NotesLastThroughARestart()
    {
        using var folder = new TempFolder();
        var path = Path.Combine(folder.Path, "id-notes.json");
        new IdNotes(path).Add("conflict", "mv", "Harbour Lights", 2015, null, null, [new IdPointer("Imdb", "tt9990003", Example.OtherMovie)]);

        var note = Assert.Single(new IdNotes(path).All);
        Assert.Equal(Example.OtherMovie, note.Ids.Single().Entry);

        new IdNotes(path).ClearAll();
        Assert.Empty(new IdNotes(path).All);
    }

    [Fact]
    public void EachKindListsItsMostDependableIdsFirst()
    {
        Assert.Equal("imdb", Lookup.SourceOrder("mv")[0]);
        Assert.Equal("tvdb", Lookup.SourceOrder("tv")[0]);
        Assert.All(new[] { "mv", "tv", "pp", "ep" }, kind => Assert.All(Lookup.SourceOrder(kind), s => Assert.True(Lookup.JellyfinKeys.ContainsKey(s))));
    }
}

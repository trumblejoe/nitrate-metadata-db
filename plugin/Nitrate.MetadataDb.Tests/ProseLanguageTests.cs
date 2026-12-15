using Nitrate.MetadataDb.Configuration;
using Nitrate.MetadataDb.Database;
using Nitrate.MetadataDb.Providers;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

/// <summary>Written text reaches Jellyfin in the reader's language or English, never in another language.</summary>
public class ProseLanguageTests
{
    [Fact]
    public void ProseIsInTheReadersLanguageOrEnglishNeverAnotherLanguage()
    {
        var text = new Localized(new Dictionary<string, string> { ["en"] = "A story.", ["pt"] = "Uma história.", ["ja"] = "物語。" });
        Assert.Equal("Uma história.", text.Prose("pt-BR"));
        Assert.Equal("A story.", text.Prose("de"));
        Assert.Equal("A story.", text.Prose(null));
        var noEnglish = new Localized(new Dictionary<string, string> { ["fr"] = "Une histoire." });
        Assert.Null(noEnglish.Prose("en"));
        Assert.Equal("Une histoire.", noEnglish.Prose("fra"));
    }

    [Fact]
    public void IdentifyDescribesInTheReadersLanguageBeforeTakingThePremise()
    {
        // The Dark Knight Rises: a premise only in French, an overview in English and Portuguese.
        var film = new TestEntry(new Dictionary<string, Localized>
        {
            ["premise"] = new(new Dictionary<string, string> { ["fr"] = "Bane mène une attaque." }),
            ["overview"] = new(new Dictionary<string, string> { ["en"] = "A 2012 superhero film.", ["pt"] = "Um filme de super-herói." }),
        });
        Assert.Equal("A 2012 superhero film.", Lookup.Description(film, "en", "en"));
        Assert.Equal("Um filme de super-herói.", Lookup.Description(film, "pt", "en"));
        Assert.Equal("Bane mène une attaque.", Lookup.Description(film, "fr", "en"));
        Assert.Equal("A 2012 superhero film.", Lookup.Description(film, "de", "en"));
        Assert.Equal("A 2012 superhero film.", Lookup.Overview(film, "en", "en", new PluginConfiguration()));
        Assert.Null(Lookup.Overview(film, "en", "en", new PluginConfiguration { OverviewText = OverviewTexts.PremiseOnly }));
        Assert.Equal("Bane mène une attaque.", Lookup.Overview(film, "fr", "en", new PluginConfiguration { OverviewText = OverviewTexts.PremiseOnly }));
        Assert.Null(Lookup.Overview(film, "en", "en", new PluginConfiguration { OverviewText = OverviewTexts.None }));
    }

    private sealed record TestEntry(IReadOnlyDictionary<string, Localized> Texts)
        : Entry("mv-test0000", Texts, new Dictionary<string, string>());
}

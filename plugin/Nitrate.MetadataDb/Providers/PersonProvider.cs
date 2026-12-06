using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Providers;
using MediaBrowser.Model.Providers;
using Nitrate.MetadataDb.Database;

namespace Nitrate.MetadataDb.Providers;

/// <summary>People: names, biographies, birth and death.</summary>
public class PersonProvider : IRemoteMetadataProvider<Person, PersonLookupInfo>
{
    private readonly MetadataDatabase _db;

    /// <summary>Initializes a new instance of the <see cref="PersonProvider"/> class.</summary>
    public PersonProvider(MetadataDatabase db)
    {
        _db = db;
    }

    /// <inheritdoc />
    public string Name => Names.Provider;

    /// <inheritdoc />
    public Task<IEnumerable<RemoteSearchResult>> GetSearchResults(PersonLookupInfo searchInfo, CancellationToken cancellationToken)
    {
        var lang = searchInfo.MetadataLanguage;
        var ids = Lookup.ById(_db, "pp", searchInfo) is { } id ? [id] : _db.Search("pp", searchInfo.Name ?? string.Empty, null).Select(h => h.Id).ToList();
        var results = ids.Select(_db.Person).OfType<PersonRecord>()
            .Select(p => Lookup.Result(p.Id, p.Text("name"), null, null, p.Text("biography").Text(lang, null), p.ExternalIds, lang));
        return Task.FromResult<IEnumerable<RemoteSearchResult>>(results.ToList());
    }

    /// <inheritdoc />
    public Task<MetadataResult<Person>> GetMetadata(PersonLookupInfo info, CancellationToken cancellationToken)
    {
        var result = new MetadataResult<Person>();

        // By id only, or by a name that matches exactly one person: names are too often shared to guess.
        var id = Lookup.ById(_db, "pp", info);
        if (id is null && !string.IsNullOrWhiteSpace(info.Name))
        {
            var exact = _db.Search("pp", info.Name, null).Where(h => h.ExactTitle).ToList();
            id = exact.Count == 1 ? exact[0].Id : null;
        }

        if (id is null || _db.Person(id) is not { } p)
        {
            return Task.FromResult(result);
        }

        var lang = info.MetadataLanguage;
        var name = p.Text("name").Pick(lang, null);
        var item = new Person
        {
            Name = name?.Text,
            Overview = p.Text("biography").Text(lang, null),
            PremiereDate = Lookup.Date(p.BirthDate),
            EndDate = Lookup.Date(p.DeathDate),
            ProductionLocations = Lookup.Safe(p.BirthPlace) is { } place ? [place] : [],
        };
        Lookup.SetIds(item, p.Id, p.ExternalIds);

        result.Item = item;
        result.HasMetadata = true;
        result.Provider = Name;
        result.ResultLanguage = name?.Language;
        return Task.FromResult(result);
    }

    /// <inheritdoc />
    public Task<HttpResponseMessage> GetImageResponse(string url, CancellationToken cancellationToken) => Lookup.NoImage();
}

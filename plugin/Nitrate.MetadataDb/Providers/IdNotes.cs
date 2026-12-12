using System.Text.Json;

namespace Nitrate.MetadataDb.Providers;

/// <summary>One of an item's provider ids, and the entry the database has it on (null when none).</summary>
public sealed record IdPointer(string Key, string Value, string? Entry);

/// <summary>
/// Something about an item's provider ids for an admin to look at, shown on the plugin's page:
/// <list type="bullet">
/// <item><c>conflict</c>: the item's ids point to different entries, so it was not matched by
/// itself (<see cref="Ids"/> says which id points where; Identify offers each);</item>
/// <item><c>differs</c>: the item was matched to <see cref="Entry"/>, and already had ids of its own
/// that the database has differently; those were left as they were (<see cref="Ids"/> holds the
/// item's value, <see cref="Database"/> the database's, per key).</item>
/// </list>
/// </summary>
public sealed record IdNote(
    string Problem,
    string Kind,
    string Title,
    int? Year,
    string? Path,
    string? Entry,
    IReadOnlyList<IdPointer> Ids,
    IReadOnlyDictionary<string, string> Database,
    DateTimeOffset Seen);

/// <summary>
/// The provider id notes (<see cref="IdNote"/>), one per item and kind of problem, newest first and
/// at most <see cref="Limit"/>; kept in the plugin's folder so they last through restarts. An item
/// matched cleanly later drops its notes.
/// </summary>
public sealed class IdNotes
{
    /// <summary>The most notes kept.</summary>
    public const int Limit = 500;

    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    private readonly string? _path;
    private readonly TimeProvider _time;
    private readonly object _gate = new();
    private List<IdNote>? _notes;

    /// <summary>Initializes a new instance of the <see cref="IdNotes"/> class, kept in <paramref name="path"/> (in memory only when null).</summary>
    public IdNotes(string? path, TimeProvider? time = null)
    {
        _path = path;
        _time = time ?? TimeProvider.System;
    }

    /// <summary>Gets the notes, newest first.</summary>
    public IReadOnlyList<IdNote> All
    {
        get
        {
            lock (_gate)
            {
                return Load().ToList();
            }
        }
    }

    /// <summary>Notes a problem with an item's ids, replacing any earlier note of that problem for the item.</summary>
    internal void Add(string problem, string kind, string title, int? year, string? path, string? entry, IReadOnlyList<IdPointer> ids, IReadOnlyDictionary<string, string>? database = null)
    {
        var note = new IdNote(problem, kind, title, year, path, entry, ids, database ?? new Dictionary<string, string>(), _time.GetUtcNow());
        lock (_gate)
        {
            var notes = Load();
            notes.RemoveAll(n => n.Problem == problem && SameItem(n, kind, title, year, path));
            notes.Insert(0, note);
            if (notes.Count > Limit)
            {
                notes.RemoveRange(Limit, notes.Count - Limit);
            }

            Save(notes);
        }
    }

    /// <summary>Drops an item's notes of one problem (or of every problem when null), as when it's matched cleanly.</summary>
    internal void Clear(string kind, string title, int? year, string? path, string? problem = null)
    {
        lock (_gate)
        {
            var notes = Load();
            if (notes.RemoveAll(n => (problem is null || n.Problem == problem) && SameItem(n, kind, title, year, path)) > 0)
            {
                Save(notes);
            }
        }
    }

    /// <summary>Drops every note.</summary>
    public void ClearAll()
    {
        lock (_gate)
        {
            Save([]);
        }
    }

    // An item is its file where Jellyfin gives one, else its kind, title and year.
    private static bool SameItem(IdNote n, string kind, string title, int? year, string? path) =>
        n.Kind == kind && (!string.IsNullOrEmpty(path) || !string.IsNullOrEmpty(n.Path)
            ? string.Equals(n.Path, path, StringComparison.Ordinal)
            : n.Title == title && n.Year == year);

    private List<IdNote> Load()
    {
        if (_notes is not null)
        {
            return _notes;
        }

        try
        {
            _notes = _path is not null && File.Exists(_path) ? JsonSerializer.Deserialize<List<IdNote>>(File.ReadAllText(_path), Json) ?? [] : [];
        }
        catch (Exception e) when (e is IOException or JsonException or UnauthorizedAccessException)
        {
            _notes = [];
        }

        return _notes;
    }

    private void Save(List<IdNote> notes)
    {
        _notes = notes;
        if (_path is null)
        {
            return;
        }

        try
        {
            Directory.CreateDirectory(System.IO.Path.GetDirectoryName(_path)!);
            var temp = _path + ".tmp";
            File.WriteAllText(temp, JsonSerializer.Serialize(notes, Json));
            File.Move(temp, _path, overwrite: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // The notes are a help, not a record: kept in memory when they can't be written.
        }
    }
}

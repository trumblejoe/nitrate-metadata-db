using System.Globalization;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.Data.Sqlite;

namespace Nitrate.MetadataDb.Database;

/// <summary>An update file that doesn't fit the database it was meant for.</summary>
public sealed class PatchException : Exception
{
    /// <summary>Initializes a new instance of the <see cref="PatchException"/> class.</summary>
    public PatchException(string message)
        : base(message)
    {
    }

    /// <summary>Initializes a new instance of the <see cref="PatchException"/> class.</summary>
    public PatchException()
    {
    }

    /// <summary>Initializes a new instance of the <see cref="PatchException"/> class.</summary>
    public PatchException(string message, Exception inner)
        : base(message, inner)
    {
    }
}

/// <summary>
/// The database's contents and its update files (the repository's <c>Patch.kt</c>; docs/database.md,
/// "Update files"). An update file is data, never SQL: table and column names are checked against
/// the database's own schema and every value is bound as a parameter.
/// </summary>
public static class DatabasePatch
{
    private sealed record Shape(string Name, IReadOnlyList<string> Columns, IReadOnlyList<string> Key, bool Virtual);

    /// <summary>Opens <paramref name="path"/> for writing, unpooled so the file can be moved once it's closed.</summary>
    public static SqliteConnection OpenForWriting(string path)
    {
        var connection = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Mode = SqliteOpenMode.ReadWrite, Pooling = false }.ToString());
        connection.Open();
        return connection;
    }

    /// <summary>
    /// A hash of the contents: every table's rows by table name, in the order of all their columns,
    /// each value written with its kind, exactly as the repository's tools work it out. A patched
    /// copy and a fresh download hash the same though their bytes differ.
    /// </summary>
    public static string ContentSha256(SqliteConnection c)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        void Put(string text) => hash.AppendData(Encoding.UTF8.GetBytes(text));
        foreach (var t in Shapes(c))
        {
            Put("T" + t.Name + "\n");
            using var command = c.CreateCommand();
            command.CommandText = "SELECT * FROM " + Quoted(t.Name) + " ORDER BY " + string.Join(",", Enumerable.Range(1, t.Columns.Count));
            using var r = command.ExecuteReader();
            while (r.Read())
            {
                for (var i = 0; i < t.Columns.Count; i++)
                {
                    switch (r.GetValue(i))
                    {
                        case DBNull:
                            Put("N");
                            break;
                        case long n:
                            Put("I" + n.ToString(CultureInfo.InvariantCulture) + ";");
                            break;
                        case string s:
                            var bytes = Encoding.UTF8.GetBytes(s);
                            Put("S" + bytes.Length.ToString(CultureInfo.InvariantCulture) + ":");
                            hash.AppendData(bytes);
                            break;
                        default:
                            throw new PatchException($"{t.Name} holds a value that isn't a whole number, text or null.");
                    }
                }

                Put("\n");
            }
        }

        return Convert.ToHexStringLower(hash.GetHashAndReset());
    }

    /// <summary>The contents hash of the database file at <paramref name="path"/>.</summary>
    public static string ContentSha256(string path)
    {
        using var c = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = path, Mode = SqliteOpenMode.ReadOnly, Pooling = false }.ToString());
        c.Open();
        return ContentSha256(c);
    }

    /// <summary>
    /// Applies one gzipped update file to the database open on <paramref name="c"/>, in one
    /// transaction: rows deleted by key, a virtual table's changed groups replaced, then rows
    /// inserted. Throws <see cref="PatchException"/> if the file doesn't fit the database.
    /// </summary>
    public static void Apply(SqliteConnection c, Stream gzipped, int schemaVersion)
    {
        JsonDocument document;
        try
        {
            using var gzip = new GZipStream(gzipped, CompressionMode.Decompress, leaveOpen: true);
            document = JsonDocument.Parse(gzip);
        }
        catch (Exception e) when (e is JsonException or InvalidDataException)
        {
            throw new PatchException("The update file could not be read.", e);
        }

        using (document)
        {
            var root = document.RootElement;
            if (!root.TryGetProperty("schema_version", out var version) || version.GetInt32() != schemaVersion)
            {
                throw new PatchException("The update file is for another schema version.");
            }

            var shapes = Shapes(c).ToDictionary(s => s.Name, StringComparer.Ordinal);
            using var transaction = c.BeginTransaction();
            foreach (var table in root.GetProperty("tables").EnumerateArray())
            {
                var name = table.GetProperty("name").GetString() ?? string.Empty;
                if (!shapes.TryGetValue(name, out var shape))
                {
                    throw new PatchException($"The update file names a table the database doesn't have: {name}.");
                }

                var columns = Strings(table.GetProperty("columns"));
                if (!columns.SequenceEqual(shape.Columns, StringComparer.Ordinal))
                {
                    throw new PatchException($"The update file's columns for {name} differ from the database's.");
                }

                if (table.TryGetProperty("replace_by", out var replaceBy))
                {
                    var by = replaceBy.GetString();
                    if (!shape.Virtual || by is null || !shape.Columns.Contains(by, StringComparer.Ordinal))
                    {
                        throw new PatchException($"The update file replaces {name} by a column it can't use.");
                    }

                    Replace(c, transaction, shape, by, table.GetProperty("replace"));
                }
                else
                {
                    var key = Strings(table.GetProperty("key"));
                    if (shape.Virtual || !key.SequenceEqual(shape.Key, StringComparer.Ordinal))
                    {
                        throw new PatchException($"The update file's key for {name} differs from the database's.");
                    }

                    Run(c, transaction, "DELETE FROM " + Quoted(name) + " WHERE " + string.Join(" AND ", key.Select((k, i) => Quoted(k) + " = $p" + i)), table.GetProperty("delete"), key.Count);
                }

                Run(c, transaction, "INSERT INTO " + Quoted(name) + " (" + string.Join(",", columns.Select(Quoted)) + ") VALUES (" + string.Join(",", columns.Select((_, i) => "$p" + i)) + ")", table.GetProperty("insert"), columns.Count);
            }

            transaction.Commit();
        }
    }

    private static void Replace(SqliteConnection c, SqliteTransaction transaction, Shape shape, string by, JsonElement groups)
    {
        // The search's columns aren't indexed: one pass over the table for all the groups, not one each.
        using (var create = c.CreateCommand())
        {
            create.Transaction = transaction;
            create.CommandText = "CREATE TEMP TABLE patch_groups (value)";
            create.ExecuteNonQuery();
        }

        Run(c, transaction, "INSERT INTO temp.patch_groups VALUES ($p0)", groups, 1, single: true);
        using var delete = c.CreateCommand();
        delete.Transaction = transaction;
        delete.CommandText = "DELETE FROM " + Quoted(shape.Name) + " WHERE " + Quoted(by) + " IN (SELECT value FROM temp.patch_groups); DROP TABLE temp.patch_groups";
        delete.ExecuteNonQuery();
    }

    private static void Run(SqliteConnection c, SqliteTransaction transaction, string sql, JsonElement rows, int width, bool single = false)
    {
        using var command = c.CreateCommand();
        command.Transaction = transaction;
        command.CommandText = sql;
        var parameters = Enumerable.Range(0, width).Select(i => command.Parameters.Add(new SqliteParameter("$p" + i, null))).ToList();
        foreach (var row in rows.EnumerateArray())
        {
            var values = single ? [row] : row.EnumerateArray().ToList();
            if (values.Count != width)
            {
                throw new PatchException("The update file has a row of the wrong length.");
            }

            for (var i = 0; i < width; i++)
            {
                parameters[i].Value = values[i].ValueKind switch
                {
                    JsonValueKind.Null => DBNull.Value,
                    JsonValueKind.Number => values[i].GetInt64(),
                    JsonValueKind.String => values[i].GetString(),
                    _ => throw new PatchException("The update file has a value that isn't a whole number, text or null."),
                };
            }

            command.ExecuteNonQuery();
        }
    }

    private static List<string> Strings(JsonElement array) => array.EnumerateArray().Select(e => e.GetString() ?? string.Empty).ToList();

    private static string Quoted(string name) => "\"" + name.Replace("\"", "\"\"", StringComparison.Ordinal) + "\"";

    /// <summary>The tables that make up the contents, by name, without virtual tables' own storage.</summary>
    private static List<Shape> Shapes(SqliteConnection c)
    {
        var all = new List<(string Name, string Sql)>();
        using (var command = c.CreateCommand())
        {
            command.CommandText = "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY name";
            using var r = command.ExecuteReader();
            while (r.Read())
            {
                all.Add((r.GetString(0), r.IsDBNull(1) ? string.Empty : r.GetString(1)));
            }
        }

        var virtualTables = all.Where(t => t.Sql.TrimStart().StartsWith("CREATE VIRTUAL TABLE", StringComparison.OrdinalIgnoreCase)).Select(t => t.Name).ToHashSet(StringComparer.Ordinal);
        var shapes = new List<Shape>();
        foreach (var (name, _) in all.Where(t => !virtualTables.Any(v => t.Name.StartsWith(v + "_", StringComparison.Ordinal))))
        {
            var info = new List<(string Column, int Pk, int Cid)>();
            using var command = c.CreateCommand();
            command.CommandText = "SELECT name, pk, cid FROM pragma_table_info($t)";
            command.Parameters.AddWithValue("$t", name);
            using var r = command.ExecuteReader();
            while (r.Read())
            {
                info.Add((r.GetString(0), r.GetInt32(1), r.GetInt32(2)));
            }

            shapes.Add(new Shape(
                name,
                info.OrderBy(i => i.Cid).Select(i => i.Column).ToList(),
                info.Where(i => i.Pk > 0).OrderBy(i => i.Pk).Select(i => i.Column).ToList(),
                virtualTables.Contains(name)));
        }

        return shapes;
    }
}

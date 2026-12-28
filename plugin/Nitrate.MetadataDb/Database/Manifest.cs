using System.Text.Json;
using System.Text.Json.Serialization;

namespace Nitrate.MetadataDb.Database;

/// <summary>The manifest released next to the database (written by the repository's <c>nmdb build</c>).</summary>
public sealed record Manifest(
    [property: JsonPropertyName("schema_version")] int SchemaVersion,
    [property: JsonPropertyName("file")] string File,
    [property: JsonPropertyName("size")] long Size,
    [property: JsonPropertyName("sha256")] string Sha256,
    [property: JsonPropertyName("database_size")] long DatabaseSize,
    [property: JsonPropertyName("database_sha256")] string DatabaseSha256,
    [property: JsonPropertyName("source_commit")] string? SourceCommit,
    [property: JsonPropertyName("counts")] ManifestCounts Counts,
    [property: JsonPropertyName("license")] string License,
    [property: JsonPropertyName("credit")] string Credit,
    [property: JsonPropertyName("tdm_reservation")] string TdmReservation,
    [property: JsonPropertyName("content_sha256")] string? ContentSha256 = null,
    [property: JsonPropertyName("patch")] ManifestPatch? Patch = null)
{
    /// <summary>Reads a manifest, or null if it isn't one.</summary>
    public static Manifest? Parse(string json)
    {
        try
        {
            return JsonSerializer.Deserialize<Manifest>(json);
        }
        catch (JsonException)
        {
            return null;
        }
    }
}

/// <summary>How many entries the database holds.</summary>
public sealed record ManifestCounts(
    [property: JsonPropertyName("series")] int Series,
    [property: JsonPropertyName("episodes")] int Episodes,
    [property: JsonPropertyName("movies")] int Movies,
    [property: JsonPropertyName("people")] int People,
    [property: JsonPropertyName("collections")] int Collections = 0);

/// <summary>A release's update file: from the database whose contents hash to <see cref="From"/> to the release's.</summary>
public sealed record ManifestPatch(
    [property: JsonPropertyName("file")] string File,
    [property: JsonPropertyName("size")] long Size,
    [property: JsonPropertyName("sha256")] string Sha256,
    [property: JsonPropertyName("from")] string From);

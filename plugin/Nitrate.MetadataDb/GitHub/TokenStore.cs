using System.Text.Json;
using System.Text.Json.Serialization;

namespace Nitrate.MetadataDb.GitHub;

/// <summary>A GitHub sign-in: the account and its tokens.</summary>
public sealed record StoredToken(
    [property: JsonPropertyName("login")] string Login,
    [property: JsonPropertyName("access_token")] string AccessToken,
    [property: JsonPropertyName("expires_at")] DateTimeOffset? ExpiresAt,
    [property: JsonPropertyName("refresh_token")] string? RefreshToken,
    [property: JsonPropertyName("refresh_token_expires_at")] DateTimeOffset? RefreshTokenExpiresAt);

/// <summary>
/// Keeps the GitHub sign-in in its own file, apart from the plugin's configuration (which the
/// dashboard reads and writes whole), readable only by the server's own account on Linux and macOS.
/// </summary>
public sealed class TokenStore
{
    private readonly string _path;
    private readonly Lock _lock = new();

    /// <summary>Initializes a new instance of the <see cref="TokenStore"/> class.</summary>
    public TokenStore(string path)
    {
        _path = path;
    }

    /// <summary>The saved sign-in, or null.</summary>
    public StoredToken? Load()
    {
        lock (_lock)
        {
            try
            {
                return File.Exists(_path) ? JsonSerializer.Deserialize<StoredToken>(File.ReadAllText(_path)) : null;
            }
            catch (JsonException)
            {
                return null;
            }
        }
    }

    /// <summary>Saves a sign-in, replacing any earlier one.</summary>
    public void Save(StoredToken token)
    {
        lock (_lock)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            var temporary = _path + ".tmp";
            File.Delete(temporary);
            if (OperatingSystem.IsWindows())
            {
                File.WriteAllText(temporary, JsonSerializer.Serialize(token));
            }
            else
            {
                // Created owner-only, so the token is never readable by others, even briefly.
                var options = new FileStreamOptions { Mode = FileMode.CreateNew, Access = FileAccess.Write, UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite };
                using var stream = new FileStream(temporary, options);
                using var writer = new StreamWriter(stream);
                writer.Write(JsonSerializer.Serialize(token));
            }

            File.Move(temporary, _path, overwrite: true);
        }
    }

    /// <summary>Forgets the sign-in.</summary>
    public void Clear()
    {
        lock (_lock)
        {
            File.Delete(_path);
        }
    }
}

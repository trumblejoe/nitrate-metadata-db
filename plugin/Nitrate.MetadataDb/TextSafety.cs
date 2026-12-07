using System.Text;
using System.Text.RegularExpressions;

namespace Nitrate.MetadataDb;

/// <summary>
/// Makes text from the database safe to hand to Jellyfin and its apps. The repository already
/// rejects markup, but a copy of the database could come from anywhere, and some apps show
/// overviews as HTML: so, as a second line of defence, anything that looks like an HTML tag or
/// comment is removed, and so are control characters (except newlines), bidirectional overrides
/// and isolates (which can make text read differently from what it is), zero-width spaces and
/// byte order marks.
/// </summary>
public static partial class TextSafety
{
    /// <summary>The text without tags or unsafe characters, trimmed; null if nothing is left.</summary>
    public static string? Clean(string? text)
    {
        if (string.IsNullOrEmpty(text))
        {
            return null;
        }

        var builder = new StringBuilder(text.Length);
        foreach (var ch in text)
        {
            if (!IsUnsafe(ch))
            {
                builder.Append(ch);
            }
        }

        // Removing one tag can join the pieces of another (<scr<b>ipt>): repeat until nothing changes.
        var cleaned = builder.ToString();
        string previous;
        do
        {
            previous = cleaned;
            cleaned = Comment().Replace(cleaned, string.Empty);
            cleaned = Tag().Replace(cleaned, string.Empty);
        }
        while (cleaned != previous);

        cleaned = cleaned.Trim();
        return cleaned.Length == 0 ? null : cleaned;
    }

    /// <summary>
    /// A web address that is safe to link to: http or https, a plain host name, no user name or
    /// password, no spaces, quotes or angle brackets, at most 500 characters; null otherwise.
    /// </summary>
    public static string? SafeUrl(string? url)
    {
        if (string.IsNullOrEmpty(url) || url.Length > 500 || !WebAddress().IsMatch(url))
        {
            return null;
        }

        return Uri.TryCreate(url, UriKind.Absolute, out var uri) && (uri.Scheme == Uri.UriSchemeHttps || uri.Scheme == Uri.UriSchemeHttp)
            && string.IsNullOrEmpty(uri.UserInfo) ? url : null;
    }

    /// <summary>The address of a YouTube video, from its id; null unless the id is one (11 letters, digits, - and _).</summary>
    public static string? YouTubeUrl(string? key) =>
        key is not null && YouTubeId().IsMatch(key) ? "https://www.youtube.com/watch?v=" + key : null;

    [GeneratedRegex(@"^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[^\s""<>]*)?$")]
    private static partial Regex WebAddress();

    [GeneratedRegex("^[A-Za-z0-9_-]{11}$")]
    private static partial Regex YouTubeId();

    /// <summary>Each text cleaned with <see cref="Clean"/>, leaving out those with nothing left.</summary>
    public static string[] Clean(IEnumerable<string> texts) => texts.Select(Clean).OfType<string>().ToArray();

    private static bool IsUnsafe(char ch) =>
        (char.IsControl(ch) && ch != '\n')
        || ch is >= '\u202A' and <= '\u202E'
        || ch is >= '\u2066' and <= '\u2069'
        || ch is '\u200B' or '\uFEFF';

    // A comment, closed or running to the end.
    [GeneratedRegex(@"<!--.*?(-->|$)", RegexOptions.Singleline)]
    private static partial Regex Comment();

    // Anything shaped like a tag: <b>, </p >, <img src=x onerror=…>, <!DOCTYPE …>, <?xml …?>, or one left open at the end.
    [GeneratedRegex(@"<\s*[/!?]?\s*[A-Za-z][^<>]*(>|$)", RegexOptions.Singleline)]
    private static partial Regex Tag();
}

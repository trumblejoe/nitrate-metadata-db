using System.Globalization;

namespace Nitrate.MetadataDb;

/// <summary>
/// Language codes as the database keeps them (BCP 47: ISO 639-1 two-letter where there is one,
/// <c>en</c>, <c>pt-BR</c>, <c>zh-Hant</c>), from whatever form a server or a file gives:
/// two-letter, three-letter (ISO 639-2/T <c>deu</c> or 639-2/B <c>ger</c>, ISO 639-3), any case,
/// with <c>_</c> or <c>-</c> before a region or script.
/// </summary>
public static class Languages
{
    // ISO 639-2 codes with a two-letter equivalent, both the terminology (T) and the bibliographic
    // (B) forms, so the table works even where .NET runs without culture data (invariant mode).
    private static readonly Dictionary<string, string> Table = new(StringComparer.Ordinal)
    {
        ["afr"] = "af", ["amh"] = "am", ["ara"] = "ar", ["asm"] = "as", ["aze"] = "az", ["bel"] = "be", ["ben"] = "bn",
        ["bod"] = "bo", ["tib"] = "bo", ["bos"] = "bs", ["bre"] = "br", ["bul"] = "bg", ["cat"] = "ca", ["ces"] = "cs", ["cze"] = "cs",
        ["cym"] = "cy", ["wel"] = "cy", ["dan"] = "da", ["deu"] = "de", ["ger"] = "de", ["ell"] = "el", ["gre"] = "el",
        ["eng"] = "en", ["epo"] = "eo", ["est"] = "et", ["eus"] = "eu", ["baq"] = "eu", ["fas"] = "fa", ["per"] = "fa",
        ["fin"] = "fi", ["fil"] = "fil", ["fra"] = "fr", ["fre"] = "fr", ["fry"] = "fy", ["gle"] = "ga", ["gla"] = "gd",
        ["glg"] = "gl", ["guj"] = "gu", ["heb"] = "he", ["hin"] = "hi", ["hrv"] = "hr", ["hun"] = "hu", ["hye"] = "hy",
        ["arm"] = "hy", ["ind"] = "id", ["isl"] = "is", ["ice"] = "is", ["ita"] = "it", ["jpn"] = "ja", ["jav"] = "jv",
        ["kat"] = "ka", ["geo"] = "ka", ["kaz"] = "kk", ["khm"] = "km", ["kan"] = "kn", ["kor"] = "ko", ["kur"] = "ku",
        ["kir"] = "ky", ["lat"] = "la", ["ltz"] = "lb", ["lao"] = "lo", ["lit"] = "lt", ["lav"] = "lv", ["mkd"] = "mk",
        ["mac"] = "mk", ["mal"] = "ml", ["mon"] = "mn", ["mar"] = "mr", ["msa"] = "ms", ["may"] = "ms", ["mlt"] = "mt",
        ["mya"] = "my", ["bur"] = "my", ["nob"] = "nb", ["nep"] = "ne", ["nld"] = "nl", ["dut"] = "nl", ["nno"] = "nn",
        ["nor"] = "no", ["ori"] = "or", ["pan"] = "pa", ["pol"] = "pl", ["pus"] = "ps", ["por"] = "pt", ["que"] = "qu",
        ["roh"] = "rm", ["ron"] = "ro", ["rum"] = "ro", ["rus"] = "ru", ["san"] = "sa", ["sin"] = "si", ["slk"] = "sk",
        ["slo"] = "sk", ["slv"] = "sl", ["som"] = "so", ["sqi"] = "sq", ["alb"] = "sq", ["srp"] = "sr", ["swe"] = "sv",
        ["swa"] = "sw", ["tam"] = "ta", ["tel"] = "te", ["tgk"] = "tg", ["tha"] = "th", ["tuk"] = "tk", ["tgl"] = "tl",
        ["tur"] = "tr", ["tat"] = "tt", ["uig"] = "ug", ["ukr"] = "uk", ["urd"] = "ur", ["uzb"] = "uz", ["vie"] = "vi",
        ["yid"] = "yi", ["yor"] = "yo", ["zho"] = "zh", ["chi"] = "zh", ["zul"] = "zu", ["xho"] = "xh", ["hat"] = "ht",
        ["haw"] = "haw", ["mri"] = "mi", ["mao"] = "mi", ["smo"] = "sm", ["ton"] = "to", ["fao"] = "fo", ["kal"] = "kl",
    };

    private static readonly Lazy<Dictionary<string, string>> ThreeToTwo = new(() =>
    {
        var map = new Dictionary<string, string>(Table, StringComparer.Ordinal);
        foreach (var culture in CultureInfo.GetCultures(CultureTypes.NeutralCultures))
        {
            var two = culture.TwoLetterISOLanguageName;
            var three = culture.ThreeLetterISOLanguageName;
            if (two.Length == 2 && three.Length == 3 && three != two)
            {
                map.TryAdd(three.ToLowerInvariant(), two.ToLowerInvariant());
            }
        }

        return map;
    });

    /// <summary>
    /// The database's form of a language code: <c>ENG</c>, <c>eng</c> and <c>en</c> give <c>en</c>;
    /// <c>ger</c> and <c>deu</c> give <c>de</c>; <c>pt_br</c> and <c>por-BR</c> give <c>pt-BR</c>;
    /// <c>zh-hant</c> gives <c>zh-Hant</c>. A three-letter code with no two-letter one stays as it is
    /// (<c>yue</c>). Null or blank gives null.
    /// </summary>
    public static string? Normalize(string? code)
    {
        if (string.IsNullOrWhiteSpace(code))
        {
            return null;
        }

        var parts = code.Trim().Replace('_', '-').Split('-', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length == 0)
        {
            return null;
        }

        var language = parts[0].ToLowerInvariant();
        if (language.Length == 3 && ThreeToTwo.Value.TryGetValue(language, out var two))
        {
            language = two;
        }

        var rest = parts.Skip(1).Select(p => p.Length switch
        {
            2 => p.ToUpperInvariant(), // region: BR
            4 => char.ToUpperInvariant(p[0]) + p[1..].ToLowerInvariant(), // script: Hant
            _ => p.ToLowerInvariant(), // variants and anything else: yue in zh-yue
        });
        return string.Join('-', new[] { language }.Concat(rest));
    }

    /// <summary>The base language of a code, in the database's form: <c>pt</c> for <c>por-BR</c>.</summary>
    public static string? BaseOf(string? code) => Normalize(code) is { } normal ? normal.Split('-')[0] : null;

    /// <summary>Whether two codes name the same language (and region or script, where either gives one).</summary>
    public static bool Same(string? a, string? b) => Normalize(a) is { } x && string.Equals(x, Normalize(b), StringComparison.OrdinalIgnoreCase);
}

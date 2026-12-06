using System.Net.Http.Json;
using System.Net.Http.Headers;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.Extensions.Logging;
using Nitrate.MetadataDb.Configuration;

namespace Nitrate.MetadataDb.GitHub;

/// <summary>Where signing in to GitHub stands, for the dashboard and the apps.</summary>
public sealed record GitHubStatus(
    GitHubState State,
    string? Login = null,
    string? UserCode = null,
    string? VerificationUri = null,
    DateTimeOffset? ExpiresAt = null,
    string? Message = null);

/// <summary>The states of <see cref="GitHubStatus"/>.</summary>
[JsonConverter(typeof(JsonStringEnumConverter<GitHubState>))]
public enum GitHubState
{
    /// <summary>No GitHub App client id is set, so signing in isn't offered.</summary>
    NotConfigured,

    /// <summary>Not signed in.</summary>
    SignedOut,

    /// <summary>Waiting for someone to enter the code at GitHub.</summary>
    Waiting,

    /// <summary>Signed in.</summary>
    SignedIn,
}

/// <summary>
/// Signs the server in to GitHub with the device flow: the dashboard (or a Nitrate app) shows a
/// short code, an admin enters it at github.com/login/device, and the plugin receives a token.
/// The token is only ever used by the plugin, on the server: to download releases of a private
/// repository now, and later to send contributions.
/// </summary>
public sealed class GitHubAuth : IDisposable
{
    private const string DeviceGrant = "urn:ietf:params:oauth:grant-type:device_code";

    private readonly IHttpClientFactory _http;
    private readonly TokenStore _store;
    private readonly Func<PluginConfiguration> _config;
    private readonly ILogger _log;
    private readonly TimeProvider _time;
    private readonly bool _pollInBackground;
    private readonly Lock _lock = new();
    private readonly SemaphoreSlim _refreshing = new(1, 1);

    private Pending? _pending;
    private CancellationTokenSource? _polling;
    private string? _message;

    /// <summary>Initializes a new instance of the <see cref="GitHubAuth"/> class.</summary>
    public GitHubAuth(
        IHttpClientFactory http,
        TokenStore store,
        Func<PluginConfiguration> config,
        ILogger<GitHubAuth> log,
        TimeProvider time,
        bool pollInBackground = true,
        string webBase = "https://github.com",
        string apiBase = "https://api.github.com")
    {
        _http = http;
        _store = store;
        _config = config;
        _log = log;
        _time = time;
        _pollInBackground = pollInBackground;
        WebBase = webBase.TrimEnd('/');
        ApiBase = apiBase.TrimEnd('/');
    }

    /// <summary>Gets GitHub's website, for the device flow.</summary>
    public string WebBase { get; }

    /// <summary>Gets GitHub's API.</summary>
    public string ApiBase { get; }

    private string ClientId => _config().GitHubClientId.Trim();

    /// <summary>Where signing in stands.</summary>
    public GitHubStatus Status()
    {
        lock (_lock)
        {
            if (_store.Load() is { } token)
            {
                return new GitHubStatus(GitHubState.SignedIn, Login: token.Login);
            }

            if (_pending is { } p && p.ExpiresAt > _time.GetUtcNow())
            {
                return new GitHubStatus(GitHubState.Waiting, UserCode: p.UserCode, VerificationUri: p.VerificationUri, ExpiresAt: p.ExpiresAt);
            }

            return ClientId.Length == 0
                ? new GitHubStatus(GitHubState.NotConfigured, Message: "Set the GitHub App's client id to sign in.")
                : new GitHubStatus(GitHubState.SignedOut, Message: _message);
        }
    }

    /// <summary>Starts signing in: asks GitHub for a code to show, and waits for it to be entered.</summary>
    public async Task<GitHubStatus> StartSignInAsync(CancellationToken cancellationToken)
    {
        var clientId = ClientId;
        if (clientId.Length == 0)
        {
            return Status();
        }

        using var response = await Send(HttpMethod.Post, WebBase + "/login/device/code", Form(("client_id", clientId)), null, cancellationToken).ConfigureAwait(false);
        var body = await ReadJson<DeviceCodeResponse>(response, cancellationToken).ConfigureAwait(false);
        if (!response.IsSuccessStatusCode || body?.DeviceCode is null || body.UserCode is null)
        {
            _log.LogWarning("GitHub refused to start signing in: {Status} {Error}", response.StatusCode, body?.Error);
            lock (_lock)
            {
                _message = body?.Error == "device_flow_disabled"
                    ? "Device flow is turned off for this GitHub App: turn it on in the app's settings on GitHub."
                    : "GitHub did not start signing in. Check the GitHub App's client id.";
            }

            return Status();
        }

        var pending = new Pending(
            body.DeviceCode,
            body.UserCode,
            body.VerificationUri ?? "https://github.com/login/device",
            _time.GetUtcNow().AddSeconds(body.ExpiresIn > 0 ? body.ExpiresIn : 900),
            TimeSpan.FromSeconds(Math.Max(body.Interval, 5)));
        CancellationTokenSource polling;
        lock (_lock)
        {
            _polling?.Cancel();
            _polling?.Dispose();
            _polling = polling = new CancellationTokenSource();
            _pending = pending;
            _message = null;
        }

        if (_pollInBackground)
        {
            _ = Task.Run(() => PollUntilDoneAsync(pending, polling.Token), CancellationToken.None);
        }

        return Status();
    }

    /// <summary>Signs out: forgets the token and stops any sign-in in progress.</summary>
    public GitHubStatus SignOut()
    {
        lock (_lock)
        {
            _polling?.Cancel();
            _pending = null;
            _message = null;
            _store.Clear();
        }

        return Status();
    }

    /// <summary>
    /// A token for GitHub's API, refreshed first if it has expired, or null when not signed in
    /// (or when the sign-in can no longer be refreshed, which signs out).
    /// </summary>
    public async Task<string?> AccessTokenAsync(CancellationToken cancellationToken)
    {
        var token = _store.Load();
        if (token is null || !Expired(token.ExpiresAt))
        {
            return token?.AccessToken;
        }

        await _refreshing.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            token = _store.Load();
            if (token is null || !Expired(token.ExpiresAt))
            {
                return token?.AccessToken;
            }

            if (token.RefreshToken is not null && !Expired(token.RefreshTokenExpiresAt) && ClientId.Length > 0)
            {
                using var response = await Send(HttpMethod.Post, WebBase + "/login/oauth/access_token",
                    Form(("client_id", ClientId), ("grant_type", "refresh_token"), ("refresh_token", token.RefreshToken)), null, cancellationToken).ConfigureAwait(false);
                var body = await ReadJson<TokenResponse>(response, cancellationToken).ConfigureAwait(false);
                if (body?.AccessToken is not null)
                {
                    var refreshed = ToStored(token.Login, body);
                    _store.Save(refreshed);
                    return refreshed.AccessToken;
                }

                _log.LogWarning("GitHub did not refresh the sign-in of {Login}: {Error}", token.Login, body?.Error);
            }

            lock (_lock)
            {
                _store.Clear();
                _message = "The GitHub sign-in expired. Sign in again.";
            }

            return null;
        }
        finally
        {
            _refreshing.Release();
        }
    }

    /// <summary>Asks GitHub once whether the code was entered. True when finished (signed in, refused or expired).</summary>
    internal async Task<bool> PollOnceAsync(CancellationToken cancellationToken)
    {
        Pending? pending;
        lock (_lock)
        {
            pending = _pending;
        }

        if (pending is null)
        {
            return true;
        }

        if (pending.ExpiresAt <= _time.GetUtcNow())
        {
            Finish(pending, "The code expired before it was entered. Start again.");
            return true;
        }

        using var response = await Send(HttpMethod.Post, WebBase + "/login/oauth/access_token",
            Form(("client_id", ClientId), ("device_code", pending.DeviceCode), ("grant_type", DeviceGrant)), null, cancellationToken).ConfigureAwait(false);
        var body = await ReadJson<TokenResponse>(response, cancellationToken).ConfigureAwait(false);
        switch (body?.Error)
        {
            case null when body?.AccessToken is not null:
                var login = await LoginAsync(body.AccessToken, cancellationToken).ConfigureAwait(false);
                if (login is null)
                {
                    Finish(pending, "GitHub gave a token but not the account it belongs to. Start again.");
                    return true;
                }

                _store.Save(ToStored(login, body));
                _log.LogInformation("Signed in to GitHub as {Login}", login);
                Finish(pending, null);
                return true;
            case "authorization_pending":
                return false;
            case "slow_down":
                pending.Interval += TimeSpan.FromSeconds(5);
                return false;
            case "access_denied":
                Finish(pending, "Signing in was cancelled on GitHub.");
                return true;
            case "expired_token":
                Finish(pending, "The code expired before it was entered. Start again.");
                return true;
            default:
                _log.LogWarning("GitHub sign-in failed: {Status} {Error}", response.StatusCode, body?.Error);
                Finish(pending, "GitHub did not complete signing in. Start again.");
                return true;
        }
    }

    /// <inheritdoc />
    public void Dispose()
    {
        _polling?.Cancel();
        _polling?.Dispose();
        _refreshing.Dispose();
    }

    private async Task PollUntilDoneAsync(Pending pending, CancellationToken cancellationToken)
    {
        try
        {
            while (!cancellationToken.IsCancellationRequested)
            {
                await Task.Delay(pending.Interval, _time, cancellationToken).ConfigureAwait(false);
                if (await PollOnceAsync(cancellationToken).ConfigureAwait(false))
                {
                    return;
                }
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (HttpRequestException e)
        {
            _log.LogWarning(e, "GitHub could not be reached while signing in");
            Finish(pending, "GitHub could not be reached. Start again.");
        }
    }

    private void Finish(Pending pending, string? message)
    {
        lock (_lock)
        {
            if (ReferenceEquals(_pending, pending))
            {
                _pending = null;
                _message = message;
            }
        }
    }

    private async Task<string?> LoginAsync(string accessToken, CancellationToken cancellationToken)
    {
        using var response = await Send(HttpMethod.Get, ApiBase + "/user", null, accessToken, cancellationToken).ConfigureAwait(false);
        var user = await ReadJson<UserResponse>(response, cancellationToken).ConfigureAwait(false);
        return response.IsSuccessStatusCode ? user?.Login : null;
    }

    private StoredToken ToStored(string login, TokenResponse body)
    {
        var now = _time.GetUtcNow();
        return new StoredToken(
            login,
            body.AccessToken!,
            body.ExpiresIn > 0 ? now.AddSeconds(body.ExpiresIn) : null,
            body.RefreshToken,
            body.RefreshTokenExpiresIn > 0 ? now.AddSeconds(body.RefreshTokenExpiresIn) : null);
    }

    private bool Expired(DateTimeOffset? at) => at is { } t && t <= _time.GetUtcNow().AddMinutes(1);

    private async Task<HttpResponseMessage> Send(HttpMethod method, string url, HttpContent? content, string? token, CancellationToken cancellationToken)
    {
        using var request = new HttpRequestMessage(method, url) { Content = content };
        request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
        request.Headers.UserAgent.Add(GitHubApi.UserAgent);
        if (token is not null)
        {
            request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
        }

        return await _http.CreateClient(GitHubApi.HttpClientName).SendAsync(request, cancellationToken).ConfigureAwait(false);
    }

    private static FormUrlEncodedContent Form(params (string Key, string Value)[] fields) =>
        new(fields.Select(f => new KeyValuePair<string, string>(f.Key, f.Value)));

    private static async Task<T?> ReadJson<T>(HttpResponseMessage response, CancellationToken cancellationToken)
        where T : class
    {
        try
        {
            return await response.Content.ReadFromJsonAsync<T>(cancellationToken).ConfigureAwait(false);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private sealed class Pending(string deviceCode, string userCode, string verificationUri, DateTimeOffset expiresAt, TimeSpan interval)
    {
        public string DeviceCode { get; } = deviceCode;

        public string UserCode { get; } = userCode;

        public string VerificationUri { get; } = verificationUri;

        public DateTimeOffset ExpiresAt { get; } = expiresAt;

        public TimeSpan Interval { get; set; } = interval;
    }

    private sealed record DeviceCodeResponse(
        [property: JsonPropertyName("device_code")] string? DeviceCode,
        [property: JsonPropertyName("user_code")] string? UserCode,
        [property: JsonPropertyName("verification_uri")] string? VerificationUri,
        [property: JsonPropertyName("expires_in")] int ExpiresIn,
        [property: JsonPropertyName("interval")] int Interval,
        [property: JsonPropertyName("error")] string? Error);

    private sealed record TokenResponse(
        [property: JsonPropertyName("access_token")] string? AccessToken,
        [property: JsonPropertyName("expires_in")] int ExpiresIn,
        [property: JsonPropertyName("refresh_token")] string? RefreshToken,
        [property: JsonPropertyName("refresh_token_expires_in")] int RefreshTokenExpiresIn,
        [property: JsonPropertyName("error")] string? Error);

    private sealed record UserResponse([property: JsonPropertyName("login")] string? Login);
}

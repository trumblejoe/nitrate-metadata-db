using System.Net;
using Nitrate.MetadataDb.GitHub;
using Xunit;

namespace Nitrate.MetadataDb.Tests;

public sealed class GitHubAuthTests : IDisposable
{
    private const string DeviceCode = "https://web.test/login/device/code";
    private const string Token = "https://web.test/login/oauth/access_token";

    private readonly TempFolder _folder = new();
    private readonly AuthSetup _setup;

    public GitHubAuthTests()
    {
        _setup = new AuthSetup(_folder.Path);
        _setup.Http
            .OnJson(HttpMethod.Post, DeviceCode, """{"device_code":"dev-1","user_code":"WDJB-MJHT","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""")
            .OnJson(HttpMethod.Get, "https://api.test/user", """{"login":"octo"}""");
    }

    public void Dispose()
    {
        _setup.Dispose();
        _folder.Dispose();
    }

    [Fact]
    public async Task SignsInWithTheDeviceFlow()
    {
        Assert.Equal(GitHubState.SignedOut, _setup.Auth.Status().State);

        var started = await _setup.Auth.StartSignInAsync(default);
        Assert.Equal(GitHubState.Waiting, started.State);
        Assert.Equal("WDJB-MJHT", started.UserCode);
        Assert.Equal("https://github.com/login/device", started.VerificationUri);
        Assert.Contains("client_id=Iv1.example", _setup.Http.Requests[0].Body, StringComparison.Ordinal);

        _setup.Http.OnJson(HttpMethod.Post, Token, """{"error":"authorization_pending"}""");
        Assert.False(await _setup.Auth.PollOnceAsync(default));
        Assert.Equal(GitHubState.Waiting, _setup.Auth.Status().State);

        _setup.Http.OnJson(HttpMethod.Post, Token, """{"access_token":"ghu_abc","expires_in":28800,"refresh_token":"ghr_def","refresh_token_expires_in":15897600}""");
        Assert.True(await _setup.Auth.PollOnceAsync(default));

        var status = _setup.Auth.Status();
        Assert.Equal((GitHubState.SignedIn, "octo"), (status.State, status.Login));
        Assert.Equal("ghu_abc", await _setup.Auth.AccessTokenAsync(default));
        Assert.Contains("grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code", _setup.Http.Requests.Last(r => r.Request.RequestUri!.ToString() == Token).Body, StringComparison.Ordinal);
    }

    [Fact]
    public void TheTokenFileIsReadableOnlyByTheServer()
    {
        if (OperatingSystem.IsWindows())
        {
            return;
        }

        _setup.Store.Save(new StoredToken("octo", "ghu_abc", null, null, null));
        Assert.Equal(UnixFileMode.UserRead | UnixFileMode.UserWrite, File.GetUnixFileMode(Path.Combine(_folder.Path, "github.json")));
    }

    [Fact]
    public async Task ReportsACancelledOrExpiredSignIn()
    {
        await _setup.Auth.StartSignInAsync(default);
        _setup.Http.OnJson(HttpMethod.Post, Token, """{"error":"access_denied"}""");
        Assert.True(await _setup.Auth.PollOnceAsync(default));
        Assert.Equal((GitHubState.SignedOut, "Signing in was cancelled on GitHub."), (_setup.Auth.Status().State, _setup.Auth.Status().Message));

        await _setup.Auth.StartSignInAsync(default);
        _setup.Time.Advance(TimeSpan.FromMinutes(16));
        Assert.True(await _setup.Auth.PollOnceAsync(default));
        Assert.Contains("expired", _setup.Auth.Status().Message, StringComparison.Ordinal);
    }

    [Fact]
    public async Task SlowsDownWhenGitHubAsks()
    {
        await _setup.Auth.StartSignInAsync(default);
        _setup.Http.OnJson(HttpMethod.Post, Token, """{"error":"slow_down"}""");
        Assert.False(await _setup.Auth.PollOnceAsync(default));
        Assert.Equal(GitHubState.Waiting, _setup.Auth.Status().State);
    }

    [Fact]
    public async Task RefreshesAnExpiredToken()
    {
        var now = _setup.Time.GetUtcNow();
        _setup.Store.Save(new StoredToken("octo", "old", now.AddMinutes(-5), "ghr_def", now.AddDays(30)));
        _setup.Http.OnJson(HttpMethod.Post, Token, """{"access_token":"new","expires_in":28800,"refresh_token":"ghr_next","refresh_token_expires_in":15897600}""");

        Assert.Equal("new", await _setup.Auth.AccessTokenAsync(default));
        Assert.Equal("ghr_next", _setup.Store.Load()?.RefreshToken);
        Assert.Contains("grant_type=refresh_token", _setup.Http.Requests.Single().Body, StringComparison.Ordinal);
    }

    [Fact]
    public async Task SignsOutWhenTheTokenCanNoLongerBeRefreshed()
    {
        var now = _setup.Time.GetUtcNow();
        _setup.Store.Save(new StoredToken("octo", "old", now.AddMinutes(-5), "ghr_def", now.AddDays(30)));
        _setup.Http.OnJson(HttpMethod.Post, Token, """{"error":"bad_refresh_token"}""", HttpStatusCode.OK);

        Assert.Null(await _setup.Auth.AccessTokenAsync(default));
        Assert.Equal(GitHubState.SignedOut, _setup.Auth.Status().State);
        Assert.Contains("expired", _setup.Auth.Status().Message, StringComparison.Ordinal);
    }

    [Fact]
    public async Task SigningInNeedsAClientId()
    {
        _setup.Config.GitHubClientId = string.Empty;
        Assert.Equal(GitHubState.NotConfigured, (await _setup.Auth.StartSignInAsync(default)).State);
        Assert.Empty(_setup.Http.Requests);
    }

    [Fact]
    public async Task SigningOutForgetsTheToken()
    {
        _setup.Store.Save(new StoredToken("octo", "ghu_abc", null, null, null));
        Assert.Equal(GitHubState.SignedOut, _setup.Auth.SignOut().State);
        Assert.Null(await _setup.Auth.AccessTokenAsync(default));
    }
}

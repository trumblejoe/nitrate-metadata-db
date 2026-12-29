using MediaBrowser.Controller.Configuration;
using MediaBrowser.Controller.Entities;
using MediaBrowser.Controller.Library;
using MediaBrowser.Model.Configuration;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;

namespace Nitrate.MetadataDb;

/// <summary>
/// Carries the libraries' choices over from the provider's first name to its new one, as the server
/// starts and before anything is scanned: Jellyfin keeps them by name, so the provider would be
/// switched off otherwise. Nothing to do from the second start on.
/// </summary>
public sealed class ProviderRenamed(ILibraryManager library, IServerConfigurationManager server, ILogger<ProviderRenamed> log) : IHostedService
{
    /// <inheritdoc />
    public Task StartAsync(CancellationToken cancellationToken)
    {
        try
        {
            var libraries = 0;
            foreach (var folder in library.GetUserRootFolder().Children.OfType<CollectionFolder>())
            {
                var options = folder.GetLibraryOptions();
                if (Rename(options))
                {
                    folder.UpdateLibraryOptions(options);
                    libraries++;
                }
            }

            // What libraries without choices of their own go by.
            if (Rename(server.Configuration.MetadataOptions ?? []))
            {
                server.SaveConfiguration();
            }

            if (libraries > 0)
            {
                log.LogInformation("Raven Metadata DB: its new name was put into {Count} libraries' settings", libraries);
            }
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            // The server starts all the same.
            log.LogError(e, "Raven Metadata DB: couldn't put its new name into the libraries' settings; choose it again under each library's metadata downloaders");
        }

        return Task.CompletedTask;
    }

    /// <inheritdoc />
    public Task StopAsync(CancellationToken cancellationToken) => Task.CompletedTask;

    /// <summary>Renames the provider in one library's settings; whether anything changed.</summary>
    public static bool Rename(LibraryOptions options)
    {
        var changed = false;
        foreach (var type in options.TypeOptions ?? [])
        {
            type.MetadataFetchers = Renamed(type.MetadataFetchers, ref changed);
            type.MetadataFetcherOrder = Renamed(type.MetadataFetcherOrder, ref changed);
            type.ImageFetchers = Renamed(type.ImageFetchers, ref changed);
            type.ImageFetcherOrder = Renamed(type.ImageFetcherOrder, ref changed);
        }

        return changed;
    }

    /// <summary>Renames the provider in the server's own settings; whether anything changed.</summary>
    public static bool Rename(IEnumerable<MetadataOptions> server)
    {
        var changed = false;
        foreach (var type in server)
        {
            type.DisabledMetadataFetchers = Renamed(type.DisabledMetadataFetchers, ref changed);
            type.MetadataFetcherOrder = Renamed(type.MetadataFetcherOrder, ref changed);
            type.DisabledImageFetchers = Renamed(type.DisabledImageFetchers, ref changed);
            type.ImageFetcherOrder = Renamed(type.ImageFetcherOrder, ref changed);
        }

        return changed;
    }

    /// <summary>The new name in the first one's place, never listed twice.</summary>
    private static string[] Renamed(string[]? names, ref bool changed)
    {
        static bool IsFirst(string name) => string.Equals(name, Names.First, StringComparison.OrdinalIgnoreCase);
        if (names is null || !names.Any(IsFirst))
        {
            return names ?? [];
        }

        changed = true;
        return names.Select(n => IsFirst(n) ? Names.Provider : n).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
    }
}

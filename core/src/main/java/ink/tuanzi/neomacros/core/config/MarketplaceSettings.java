package ink.tuanzi.neomacros.core.config;

/**
 * The {@code core.marketplace} section: policy knobs for the script
 * marketplace backend (cache TTL, archive size/entry caps, and HTTP policy).
 * Configured sources and installed package provenance live in dedicated sidecar
 * files ({@code marketplace-sources.json} and {@code marketplace-installed.json})
 * beside {@code config.json}.
 */
public final class MarketplaceSettings {

    /** Whether the marketplace endpoints are active on the web panel API. */
    @Option(description = "Enable marketplace endpoints in the web panel API")
    public boolean enabled = true;

    /** Minutes a fetched source index remains fresh before re-fetching. */
    @Option(description = "Source index cache TTL in minutes", min = 1, max = 1440)
    public int cacheTtlMinutes = 15;

    /** Upper bound in MiB for both compressed and extracted package bytes. */
    @Option(description = "Maximum marketplace tar.gz package size in MiB", min = 1, max = 50)
    public int maxPackageSizeMb = 10;

    /** Maximum number of files allowed inside a single script package. */
    @Option(description = "Maximum file entries inside one script archive", min = 10, max = 2000)
    public int maxArchiveEntries = 200;

    /** How many packages one dependency install may touch at once. */
    public int maxDependencyCount = 32;

    /**
     * Whether non-loopback plain {@code http://} marketplace sources and
     * download URLs are permitted (loopback {@code 127.0.0.1}/{@code localhost}
     * is always allowed for local development).
     */
    @Option(description = "Allow non-loopback plain HTTP marketplace sources")
    public boolean allowHttpSources = false;
}

package ink.tuanzi.neomacros.fabric.marketplace.dependency;

import java.net.URI;
import java.util.Locale;

/**
 * URL normalization for source comparison only ({@code SourceUrls.normalize}
 * from the dependencies plan): trim, lowercase scheme and host, drop an empty
 * port, trailing slashes, and the fragment. The user-entered value on disk
 * stays untouched — this form never persists.
 */
public final class SourceUrls {

    private SourceUrls() {
    }

    /** The normalized form of {@code raw}, or null when it is not an absolute http(s) URL. */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https") || host.isEmpty()) {
            return null;
        }
        StringBuilder out = new StringBuilder(scheme).append("://").append(host);
        if (uri.getPort() >= 0) {
            out.append(':').append(uri.getPort());
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        out.append(path);
        if (uri.getQuery() != null) {
            out.append('?').append(uri.getQuery());
        }
        return out.toString();
    }
}

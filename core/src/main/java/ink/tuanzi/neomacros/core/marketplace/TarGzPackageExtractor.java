package ink.tuanzi.neomacros.core.marketplace;

import ink.tuanzi.neomacros.core.module.PackageCompat;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParseException;
import ink.tuanzi.neomacros.core.module.manifest.ManifestParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Zero-dependency POSIX {@code ustar} / PAX ({@code x}) / GNU LongLink
 * ({@code L}) {@code .tar.gz} package inspector and extractor for NeoMacros
 * Marketplace archives.
 *
 * <p>Enforces every package security invariant in memory before anything
 * touches the filesystem: compressed &amp; decompressed byte caps (gzip bomb
 * protection), archive entry count cap, tar header checksum validation, strict
 * rejection of symlinks/hardlinks/devices/FIFOs, path-traversal and Windows
 * hostname/segment checks, extension allowlist, unambiguous single top-level
 * directory unwrapping, and full manifest validation. Installing never
 * rewrites a byte: the files are hashed exactly as packed.
 */
public final class TarGzPackageExtractor {

    /** Text files viewable in the Editor code-review pane. */
    public static final Set<String> TEXT_EXTENSIONS = Set.of(
            "js", "mjs", "cjs", "yml", "yaml", "json", "md", "txt", "properties", "lang");

    /** Safe static media files permitted inside script packages alongside text files. */
    public static final Set<String> ASSET_EXTENSIONS = Set.of(
            "png", "jpg", "jpeg", "webp", "ogg", "wav");

    /** The manifest file names, the current one first. */
    private static final List<String> MANIFEST_NAMES = List.of(
            ManifestParser.FILE_NAME, ManifestParser.LEGACY_FILE_NAME);

    private static final int BLOCK_SIZE = 512;

    private TarGzPackageExtractor() {
    }

    /**
     * Validated, fully unpacked in-memory package ready for preview or staging.
     * A pre-0.9 package installs as it is — the installer only reports that
     * it will need migration; rewriting it is the migrator's job.
     *
     * @param manifest   the package identity as declared
     * @param compat     whether the package is current or predates 0.9
     * @param files      package-relative path to content
     * @param fileHashes package-relative path to the SHA-256 of the content
     */
    public record ExtractedPackage(
            MacroManifest manifest,
            PackageCompat compat,
            Map<String, byte[]> files,
            Map<String, String> fileHashes) {

        /** Whether the installed package will be listed as needing migration. */
        public boolean needsMigration() {
            return compat != PackageCompat.OK;
        }
    }

    /**
     * Unpacks and validates a {@code .tar.gz} package completely in memory.
     *
     * @param tarGzBytes        raw archive bytes
     * @param expectedPackageId required {@code package_id} (nullable for direct-URL installs)
     * @param maxBytes          upper bound for both compressed and extracted total bytes
     * @param maxEntries        maximum regular file entries allowed
     * @param warn              non-fatal manifest warning sink
     * @throws IllegalArgumentException on any archive, security, or manifest validation failure
     */
    public static ExtractedPackage inspect(byte[] tarGzBytes,
                                           String expectedPackageId,
                                           long maxBytes,
                                           int maxEntries,
                                           Consumer<String> warn) {
        Consumer<String> warnSink = warn != null ? warn : m -> { };
        if (tarGzBytes == null || tarGzBytes.length == 0) {
            throw new IllegalArgumentException("empty tar.gz archive");
        }
        if (tarGzBytes.length > maxBytes) {
            throw new IllegalArgumentException("archive exceeds maximum size of " + maxBytes + " bytes");
        }
        Map<String, byte[]> rawFiles = readTarEntries(tarGzBytes, maxBytes, maxEntries);
        if (rawFiles.isEmpty()) {
            throw new IllegalArgumentException("archive contains no files");
        }
        Map<String, byte[]> normalized = unwrapSingleTopDirectory(rawFiles);

        // Validate every final path and extension.
        Map<String, byte[]> validatedFiles = new TreeMap<>(
                Comparator.comparing((String p) -> !MANIFEST_NAMES.contains(p))
                        .thenComparing(Comparator.naturalOrder()));
        for (Map.Entry<String, byte[]> entry : normalized.entrySet()) {
            String relPath = validateAndNormalizePath(entry.getKey());
            String ext = extensionOf(relPath);
            if (!TEXT_EXTENSIONS.contains(ext) && !ASSET_EXTENSIONS.contains(ext)) {
                throw new IllegalArgumentException(
                        "file extension not allowed in script package: " + relPath);
            }
            if (validatedFiles.put(relPath, entry.getValue()) != null) {
                throw new IllegalArgumentException("duplicate archive entry: " + relPath);
            }
        }

        // Locate the manifest, the current file name first.
        String manifestName = null;
        for (String candidate : MANIFEST_NAMES) {
            if (validatedFiles.containsKey(candidate)) {
                manifestName = candidate;
                break;
            }
        }
        if (manifestName == null) {
            throw new IllegalArgumentException(
                    "package is missing " + ManifestParser.FILE_NAME + " at its root");
        }
        String manifestText = new String(validatedFiles.get(manifestName), StandardCharsets.UTF_8);

        // Same classification as discovery: a YAML manifest is a legacy
        // package whatever it holds; a JSON one must parse as strict JSON
        // and is legacy when it carries an old behavior field.
        MacroManifest manifest;
        PackageCompat compat;
        try {
            if (manifestName.equals(ManifestParser.LEGACY_FILE_NAME)) {
                manifest = LegacyManifestParser.parseText(manifestText, manifestName).identity();
                compat = PackageCompat.LEGACY_MANIFEST;
            } else {
                Map<String, Object> document = ManifestParser.readDocument(manifestText, manifestName);
                if (LegacyManifestParser.hasLegacyFields(document)) {
                    manifest = LegacyManifestParser.parseText(manifestText, manifestName).identity();
                    compat = PackageCompat.LEGACY_MANIFEST;
                } else {
                    manifest = ManifestParser.parseText(manifestText, manifestName, warnSink);
                    compat = PackageCompat.OK;
                }
            }
        } catch (ManifestParseException e) {
            throw new IllegalArgumentException("invalid package manifest: " + e.getMessage(), e);
        }

        if (expectedPackageId != null && !expectedPackageId.isBlank()
                && !expectedPackageId.equals(manifest.packageId())) {
            throw new IllegalArgumentException("package manifest package_id '" + manifest.packageId()
                    + "' does not match expected '" + expectedPackageId + "'");
        }

        // Verify the entry file exists inside the package (npm semantics:
        // a declared main wins over a coexisting index.js and must exist).
        String entryPath = resolveEntryPath(manifest, validatedFiles);
        if (entryPath == null) {
            throw new IllegalArgumentException("package is missing entry file (index.js or manifest main)");
        }

        Map<String, String> hashes = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : validatedFiles.entrySet()) {
            hashes.put(entry.getKey(), sha256Hex(entry.getValue()));
        }
        return new ExtractedPackage(manifest, compat, Map.copyOf(validatedFiles), Map.copyOf(hashes));
    }

    /** Writes a validated package into {@code targetDir} (must be an empty or non-existent staging dir). */
    public static void extractToDirectory(ExtractedPackage pkg, Path targetDir) throws IOException {
        Path normalizedRoot = targetDir.toAbsolutePath().normalize();
        Files.createDirectories(normalizedRoot);
        for (Map.Entry<String, byte[]> entry : pkg.files().entrySet()) {
            Path dest = normalizedRoot.resolve(entry.getKey()).normalize();
            if (!dest.startsWith(normalizedRoot)) {
                throw new IllegalArgumentException("path escapes target directory: " + entry.getKey());
            }
            Files.createDirectories(dest.getParent());
            Files.write(dest, entry.getValue());
        }
    }

    /** Whether a package-relative path is a text file safe to render in the code viewer. */
    public static boolean isTextFile(String path) {
        return TEXT_EXTENSIONS.contains(extensionOf(path));
    }

    /** Computes lowercase 64-char SHA-256 hex digest of {@code bytes}. */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Builds a deterministic POSIX {@code ustar} (with PAX {@code x} header
     * when paths exceed 100 bytes or contain non-ASCII) {@code .tar.gz} archive
     * from relative paths to raw bytes. Primarily used in tests and tooling.
     */
    public static byte[] createTarGz(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzOut)) {
            List<String> sortedKeys = files.keySet().stream().sorted().toList();
            for (String path : sortedKeys) {
                byte[] content = files.get(path);
                byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
                if (pathBytes.length > 100 || !isPureAscii(path)) {
                    byte[] paxPayload = encodePaxRecord("path", path);
                    writeTarHeader(gzip, "PaxHeaders/" + Math.abs(path.hashCode()),
                            paxPayload.length, (byte) 'x');
                    writePaddedData(gzip, paxPayload);
                }
                String headerName = pathBytes.length <= 100 && isPureAscii(path)
                        ? path : "entry_" + Math.abs(path.hashCode());
                writeTarHeader(gzip, headerName, content.length, (byte) '0');
                writePaddedData(gzip, content);
            }
            // End-of-archive marker: two 512-byte zero blocks.
            gzip.write(new byte[BLOCK_SIZE * 2]);
        }
        return gzOut.toByteArray();
    }

    // ---- tar reader ---------------------------------------------------------

    private static Map<String, byte[]> readTarEntries(byte[] tarGzBytes, long maxBytes, int maxEntries) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        long totalExtracted = 0;
        byte[] header = new byte[BLOCK_SIZE];
        String nextPaxPath = null;
        Long nextPaxSize = null;
        String nextGnuLongName = null;

        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(tarGzBytes))) {
            while (true) {
                int read = readFullyOrEof(gzip, header);
                if (read == 0) {
                    break;
                }
                if (read < BLOCK_SIZE) {
                    throw new IllegalArgumentException("truncated tar header");
                }
                if (isAllZero(header)) {
                    break;
                }
                verifyChecksum(header);

                byte typeFlag = header[156];
                long size = nextPaxSize != null ? nextPaxSize : parseTarSize(header, 124, 12);
                if (size < 0 || size > maxBytes) {
                    throw new IllegalArgumentException("tar entry size out of bounds: " + size);
                }

                String name = nextPaxPath != null ? nextPaxPath
                        : (nextGnuLongName != null ? nextGnuLongName : parseHeaderName(header));
                nextPaxPath = null;
                nextPaxSize = null;
                nextGnuLongName = null;

                if (typeFlag == 'x') {
                    byte[] paxBytes = readEntryPayload(gzip, size, maxBytes);
                    Map<String, String> attrs = parsePaxAttributes(paxBytes);
                    if (attrs.containsKey("path")) {
                        nextPaxPath = attrs.get("path");
                    }
                    if (attrs.containsKey("size")) {
                        try {
                            nextPaxSize = Long.parseLong(attrs.get("size"));
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("invalid PAX size attribute", e);
                        }
                    }
                    continue;
                }
                if (typeFlag == 'g') {
                    // Global PAX header: consume and ignore safely.
                    readEntryPayload(gzip, size, maxBytes);
                    continue;
                }
                if (typeFlag == 'L') {
                    byte[] longBytes = readEntryPayload(gzip, size, maxBytes);
                    int len = longBytes.length;
                    while (len > 0 && longBytes[len - 1] == 0) {
                        len--;
                    }
                    nextGnuLongName = new String(longBytes, 0, len, StandardCharsets.UTF_8);
                    continue;
                }
                if (typeFlag == '5') {
                    // Directory entry: consume any unexpected payload (normally 0) and continue.
                    if (size > 0) {
                        readEntryPayload(gzip, size, maxBytes);
                    }
                    continue;
                }
                if (typeFlag == '1' || typeFlag == '2') {
                    throw new IllegalArgumentException(
                            "symlinks and hardlinks are forbidden in script packages: " + name);
                }
                if (typeFlag != '0' && typeFlag != 0) {
                    throw new IllegalArgumentException(
                            "unsupported tar entry type '" + (char) typeFlag + "' for: " + name);
                }

                // Regular file
                if (files.size() >= maxEntries) {
                    throw new IllegalArgumentException(
                            "archive exceeds maximum file count of " + maxEntries);
                }
                totalExtracted += size;
                if (totalExtracted > maxBytes) {
                    throw new IllegalArgumentException(
                            "extracted archive exceeds maximum size of " + maxBytes + " bytes");
                }
                byte[] content = readEntryPayload(gzip, size, maxBytes);
                String cleaned = stripLeadingDotSlash(name);
                // Ignore macOS AppleDouble metadata entries (`._*`) inside archives.
                String base = cleaned.contains("/")
                        ? cleaned.substring(cleaned.lastIndexOf('/') + 1) : cleaned;
                if (base.startsWith("._") || cleaned.startsWith("__MACOSX/")) {
                    continue;
                }
                if (files.put(cleaned, content) != null) {
                    throw new IllegalArgumentException("duplicate tar entry: " + cleaned);
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid or corrupt tar.gz archive: " + e.getMessage(), e);
        }
        return files;
    }

    private static byte[] readEntryPayload(InputStream in, long size, long maxBytes) throws IOException {
        if (size > maxBytes || size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("tar entry exceeds size cap");
        }
        int len = (int) size;
        byte[] data = new byte[len];
        int offset = 0;
        while (offset < len) {
            int n = in.read(data, offset, len - offset);
            if (n < 0) {
                throw new EOFException("unexpected EOF inside tar entry");
            }
            offset += n;
        }
        long remainder = size % BLOCK_SIZE;
        if (remainder != 0) {
            long pad = BLOCK_SIZE - remainder;
            while (pad > 0) {
                long skipped = in.skip(pad);
                if (skipped <= 0) {
                    if (in.read() < 0) {
                        throw new EOFException("unexpected EOF in tar padding");
                    }
                    pad--;
                } else {
                    pad -= skipped;
                }
            }
        }
        return data;
    }

    private static int readFullyOrEof(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) {
                return total;
            }
            total += n;
        }
        return total;
    }

    private static boolean isAllZero(byte[] buf) {
        for (byte b : buf) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static void verifyChecksum(byte[] header) {
        long stored = parseOctal(header, 148, 8);
        long unsignedSum = 0;
        long signedSum = 0;
        for (int i = 0; i < BLOCK_SIZE; i++) {
            byte b = (i >= 148 && i < 156) ? (byte) ' ' : header[i];
            unsignedSum += (b & 0xFF);
            signedSum += b;
        }
        if (stored != unsignedSum && stored != signedSum) {
            throw new IllegalArgumentException("corrupt tar header checksum");
        }
    }

    private static long parseTarSize(byte[] header, int offset, int length) {
        if ((header[offset] & 0x80) != 0) {
            // GNU base-256 encoding
            long val = header[offset] & 0x7F;
            for (int i = 1; i < length; i++) {
                val = (val << 8) | (header[offset + i] & 0xFF);
            }
            return val;
        }
        return parseOctal(header, offset, length);
    }

    private static long parseOctal(byte[] header, int offset, int length) {
        long result = 0;
        int end = offset + length;
        int i = offset;
        while (i < end && (header[i] == ' ' || header[i] == 0)) {
            i++;
        }
        while (i < end && header[i] != 0 && header[i] != ' ') {
            byte b = header[i];
            if (b < '0' || b > '7') {
                throw new IllegalArgumentException("invalid octal value in tar header");
            }
            result = (result << 3) + (b - '0');
            i++;
        }
        return result;
    }

    private static String parseHeaderName(byte[] header) {
        String name = readNullTerminatedString(header, 0, 100);
        String magic = readNullTerminatedString(header, 257, 6);
        if ("ustar".equals(magic) || magic.startsWith("ustar")) {
            String prefix = readNullTerminatedString(header, 345, 155);
            if (!prefix.isEmpty()) {
                return prefix + "/" + name;
            }
        }
        return name;
    }

    private static String readNullTerminatedString(byte[] buf, int offset, int maxLen) {
        int end = offset;
        int limit = offset + maxLen;
        while (end < limit && buf[end] != 0) {
            end++;
        }
        return new String(buf, offset, end - offset, StandardCharsets.UTF_8);
    }

    private static Map<String, String> parsePaxAttributes(byte[] data) {
        Map<String, String> attrs = new LinkedHashMap<>();
        int pos = 0;
        while (pos < data.length) {
            int space = pos;
            while (space < data.length && data[space] != ' ') {
                space++;
            }
            if (space >= data.length) {
                break;
            }
            int recordLen;
            try {
                recordLen = Integer.parseInt(new String(data, pos, space - pos, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recordLen <= 0 || pos + recordLen > data.length) {
                break;
            }
            String record = new String(data, space + 1, pos + recordLen - (space + 1), StandardCharsets.UTF_8);
            if (record.endsWith("\n")) {
                record = record.substring(0, record.length() - 1);
            }
            int eq = record.indexOf('=');
            if (eq > 0) {
                attrs.put(record.substring(0, eq), record.substring(eq + 1));
            }
            pos += recordLen;
        }
        return attrs;
    }

    // ---- path normalization & manifest checks -------------------------------

    private static String stripLeadingDotSlash(String raw) {
        String p = raw;
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        return p;
    }

    private static Map<String, byte[]> unwrapSingleTopDirectory(Map<String, byte[]> files) {
        // If a manifest already sits at the archive root, never unwrap.
        for (String manifestName : MANIFEST_NAMES) {
            if (files.containsKey(manifestName)) {
                return files;
            }
        }
        String commonPrefix = null;
        for (String path : files.keySet()) {
            int slash = path.indexOf('/');
            if (slash <= 0) {
                return files;
            }
            String first = path.substring(0, slash);
            if (commonPrefix == null) {
                commonPrefix = first;
            } else if (!commonPrefix.equals(first)) {
                return files;
            }
        }
        if (commonPrefix == null) {
            return files;
        }
        Map<String, byte[]> unwrapped = new LinkedHashMap<>();
        int skip = commonPrefix.length() + 1;
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String stripped = entry.getKey().substring(skip);
            if (!stripped.isEmpty()) {
                unwrapped.put(stripped, entry.getValue());
            }
        }
        return unwrapped;
    }

    private static String validateAndNormalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            throw new IllegalArgumentException("empty archive entry path");
        }
        if (rawPath.startsWith("/") || rawPath.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("illegal path in archive: " + rawPath);
        }
        String[] segments = rawPath.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)
                    || seg.endsWith(".") || seg.endsWith(" ")) {
                throw new IllegalArgumentException("unsafe path segment in archive: " + rawPath);
            }
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                if (c < 0x20 || c == 0x7F || ":*?\"<>|\\".indexOf(c) >= 0) {
                    throw new IllegalArgumentException("illegal character in archive path: " + rawPath);
                }
            }
        }
        return String.join("/", segments);
    }

    /** The entry module: the manifest {@code main} when declared (it must exist), else {@code index.js}. */
    private static String resolveEntryPath(MacroManifest manifest, Map<String, byte[]> files) {
        String main = manifest.main();
        if (main.isBlank()) {
            return files.containsKey("index.js") ? "index.js" : null;
        }
        String normalized = stripLeadingDotSlash(main.replace('\\', '/'));
        return files.containsKey(normalized) ? normalized : null;
    }

    private static String extensionOf(String path) {
        int slash = path.lastIndexOf('/');
        String fileName = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ---- tar writer helpers (for tests & tooling) ---------------------------

    private static void writeTarHeader(GZIPOutputStream out, String name, long size, byte typeFlag)
            throws IOException {
        byte[] header = new byte[BLOCK_SIZE];
        putAscii(header, 0, 100, name);
        putAscii(header, 100, 8, "0000644\0");
        putAscii(header, 108, 8, "0000000\0");
        putAscii(header, 116, 8, "0000000\0");
        putAscii(header, 124, 12, String.format(Locale.ROOT, "%011o\0", size));
        putAscii(header, 136, 12, "00000000000\0");
        for (int i = 148; i < 156; i++) {
            header[i] = ' ';
        }
        header[156] = typeFlag;
        putAscii(header, 257, 6, "ustar\0");
        putAscii(header, 263, 2, "00");
        long sum = 0;
        for (byte b : header) {
            sum += (b & 0xFF);
        }
        putAscii(header, 148, 8, String.format(Locale.ROOT, "%06o\0 ", sum));
        out.write(header);
    }

    private static void writePaddedData(GZIPOutputStream out, byte[] data) throws IOException {
        out.write(data);
        int rem = data.length % BLOCK_SIZE;
        if (rem != 0) {
            out.write(new byte[BLOCK_SIZE - rem]);
        }
    }

    private static byte[] encodePaxRecord(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int bodyLen = body.getBytes(StandardCharsets.UTF_8).length;
        int totalLen = bodyLen + String.valueOf(bodyLen).length();
        while (totalLen != bodyLen + String.valueOf(totalLen).length()) {
            totalLen = bodyLen + String.valueOf(totalLen).length();
        }
        return (totalLen + body).getBytes(StandardCharsets.UTF_8);
    }

    private static void putAscii(byte[] buf, int offset, int maxLen, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, buf, offset, Math.min(bytes.length, maxLen));
    }

    private static boolean isPureAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }
}

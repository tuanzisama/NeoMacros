package ink.tuanzi.neomacros.engine;

import ink.tuanzi.neomacros.core.runtime.ModulePackage;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessMode;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.util.Map;
import java.util.Set;

/**
 * Sandboxed file system of the script engine: real module files are served
 * from the default file system, but only inside the owning module's folder
 * ({@code moduleRoot}) or one of the session's mapped dependency packages.
 * Bare specifiers — a relative path whose first segment names a mapped
 * package — resolve onto that package ({@code <id>} is its entry,
 * {@code <id>/<sub>} a file or an {@code exports} key inside it); every
 * other relative shape is an unknown package. Absolute paths (relative
 * imports arrive as absolute URIs resolved against the importer) stay
 * confined to the module folder or a package folder, so imports cannot
 * escape in any shape ({@code ..} segments, absolute paths, {@code file:}
 * URIs).
 */
final class ScriptSandboxFileSystem implements org.graalvm.polyglot.io.FileSystem {

    /** Module specifiers of the removed ESM import channel. */
    private static final String MODULE_PREFIX = "@neomacros";

    private final Path moduleRoot;
    private final Map<String, ModulePackage> packages;
    private final org.graalvm.polyglot.io.FileSystem delegate =
            org.graalvm.polyglot.io.FileSystem.newDefaultFileSystem();

    ScriptSandboxFileSystem(Path moduleRoot) {
        this(moduleRoot, Map.of());
    }

    ScriptSandboxFileSystem(Path moduleRoot, Map<String, ModulePackage> packages) {
        this.moduleRoot = moduleRoot.toAbsolutePath().normalize();
        this.packages = Map.copyOf(packages);
    }

    /**
     * Rejects access to any real path outside the module folder and the
     * mapped package folders. Windows path comparison is case-insensitive,
     * so drive-letter and casing drift in URIs do not create a bypass.
     * Specifiers of the removed module import channel fail with a hint
     * pointing at the {@code neo} global.
     */
    private void checkAllowed(Path path) throws IOException {
        if (!path.isAbsolute() && path.getNameCount() > 0
                && path.getName(0).toString().startsWith(MODULE_PREFIX)) {
            String specifier = path.subpath(0, path.getNameCount()).toString().replace('\\', '/');
            throw new IOException("unknown module '" + specifier
                    + "': API modules live on the neo global object, not in imports");
        }
        Path absolute = path.isAbsolute() ? path.normalize() : path.toAbsolutePath().normalize();
        if (!inside(absolute)) {
            throw new IOException("path escapes the module folder: " + path);
        }
    }

    /** Whether the absolute path is inside the module folder or a mapped package. */
    private boolean inside(Path absolute) {
        if (absolute.startsWith(moduleRoot)) {
            return true;
        }
        for (ModulePackage pkg : packages.values()) {
            if (absolute.startsWith(pkg.folder().toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Maps a bare specifier onto its package: {@code <id>} is the package's
     * entry file ({@code exports["."]}, else the manifest {@code main}, else
     * {@code index.js}); {@code <id>/<sub>} is a file of the package, or,
     * when the manifest declares {@code exports}, exactly one of its keys.
     * Anything else (an unknown first segment — a bare file name included)
     * fails with the ambiguity hint. The result is absolute and stays inside
     * the package folder.
     */
    private Path resolveSpecifier(Path path) throws IOException {
        String first = path.getName(0).toString();
        ModulePackage pkg = packages.get(first);
        if (pkg == null) {
            throw new IOException("unknown package '" + first
                    + "': not a dependency of this script (local files need './" + first + "')");
        }
        Path folder = pkg.folder().toAbsolutePath().normalize();
        if (path.getNameCount() == 1) {
            return entryFile(pkg, folder);
        }
        String sub = path.subpath(1, path.getNameCount()).toString().replace('\\', '/');
        Path resolved;
        if (!pkg.exports().isEmpty()) {
            String declared = pkg.exports().get("./" + sub);
            if (declared == null) {
                throw new IOException("package '" + pkg.id() + "' does not export './" + sub + "'");
            }
            resolved = folder.resolve(declared.startsWith("./") ? declared.substring(2) : declared);
        } else {
            resolved = folder.resolve(sub);
        }
        resolved = resolved.normalize();
        if (!resolved.startsWith(folder)) {
            throw new IOException("path escapes the package folder: " + sub);
        }
        return resolved;
    }

    /** The file {@code import '<id>'} loads (§5.2: exports["."] wins over main/index). */
    private static Path entryFile(ModulePackage pkg, Path folder) {
        if (!pkg.exports().isEmpty()) {
            String declared = pkg.exports().get(".");
            if (declared != null) {
                return folder.resolve(declared.startsWith("./") ? declared.substring(2) : declared);
            }
        }
        return pkg.main().isEmpty() ? folder.resolve("index.js") : folder.resolve(pkg.main());
    }

    /** Relative paths are bare specifiers and resolve; absolute paths pass through. */
    private Path mapped(Path path) throws IOException {
        if (path.isAbsolute()) {
            return path;
        }
        // The removed import channel keeps its dedicated migration hint,
        // whatever the mapping table holds.
        if (path.getNameCount() > 0
                && path.getName(0).toString().startsWith(MODULE_PREFIX)) {
            String specifier = path.subpath(0, path.getNameCount()).toString().replace('\\', '/');
            throw new IOException("unknown module '" + specifier
                    + "': API modules live on the neo global object, not in imports");
        }
        return resolveSpecifier(path);
    }

    @Override
    public Path parsePath(String path) {
        return delegate.parsePath(path);
    }

    @Override
    public Path parsePath(URI uri) {
        return delegate.parsePath(uri);
    }

    @Override
    public void checkAccess(Path path, Set<? extends AccessMode> modes, LinkOption... options)
            throws IOException {
        Path mapped = mapped(path);
        checkAllowed(mapped);
        delegate.checkAccess(mapped, modes, options);
    }

    @Override
    public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options,
                                              FileAttribute<?>... attrs) throws IOException {
        Path mapped = mapped(path);
        checkAllowed(mapped);
        return delegate.newByteChannel(mapped, options, attrs);
    }

    @Override
    public DirectoryStream<Path> newDirectoryStream(Path dir,
                                                    DirectoryStream.Filter<? super Path> filter) throws IOException {
        Path mapped = mapped(dir);
        checkAllowed(mapped);
        return delegate.newDirectoryStream(mapped, filter);
    }

    @Override
    public Path toAbsolutePath(Path path) {
        return delegate.toAbsolutePath(path);
    }

    @Override
    public Path toRealPath(Path path, LinkOption... options) throws IOException {
        Path mapped = mapped(path);
        checkAllowed(mapped);
        return delegate.toRealPath(mapped, options);
    }

    @Override
    public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options)
            throws IOException {
        Path mapped = mapped(path);
        checkAllowed(mapped);
        return delegate.readAttributes(mapped, attributes, options);
    }

    @Override
    public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
        throw new IOException("the script sandbox is read-only");
    }

    @Override
    public void delete(Path path) throws IOException {
        throw new IOException("the script sandbox is read-only");
    }

    @Override
    public String getMimeType(Path path) {
        return delegate.getMimeType(path);
    }
}

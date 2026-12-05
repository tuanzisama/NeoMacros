package ink.tuanzi.neomacros.core.api;

import ink.tuanzi.neomacros.core.api.bindgen.LoadTracker;
import ink.tuanzi.neomacros.core.module.LoadedModule;
import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.doc.api.ApiLoader;
import ink.tuanzi.neomacros.doc.api.ApiMC;
import ink.tuanzi.neomacros.doc.api.ApiModule;
import ink.tuanzi.neomacros.doc.api.ApiReadOnly;
import ink.tuanzi.neomacros.doc.api.ApiSince;

import java.util.Locale;

/**
 * The {@code neo.package} module: the identity of the package whose code is
 * running — the manifest fields and nothing else. Read from another
 * package's imported code it still answers with the <em>loading</em>
 * package, since imported modules run inside the importer's context.
 *
 * <p>Outside any package (the DevTools console) every property is
 * {@code null}.</p>
 *
 * @zh {@code neo.package}：当前运行代码所属包的身份，只读；在 DevTools 控制台里各属性为 {@code null}。
 */
@ApiModule(name = "package", category = "核心")
@ApiSince("0.9.0")
@ApiMC("*")
@ApiLoader("*")
public final class PackageApi {

    /** Creates the package identity module. */
    public PackageApi() {
    }

    private static ScriptMeta current() {
        LoadedModule module = LoadTracker.current();
        return module == null ? null : module.meta();
    }

    /**
     * The package id ({@code <author>.<name>}), the runtime key of this package.
     *
     * @zh 包 id（{@code <author>.<name>}），即本包的运行时主键。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public String getId() {
        ScriptMeta meta = current();
        return meta == null ? null : meta.id();
    }

    /**
     * The manifest name.
     *
     * @zh 清单里的 {@code name}。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public String getName() {
        ScriptMeta meta = current();
        return meta == null ? null : meta.name();
    }

    /**
     * The manifest version.
     *
     * @zh 清单里的 {@code version}。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public String getVersion() {
        ScriptMeta meta = current();
        return meta == null ? null : meta.version();
    }

    /**
     * The manifest author.
     *
     * @zh 清单里的 {@code author}。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public String getAuthor() {
        ScriptMeta meta = current();
        return meta == null ? null : meta.author();
    }

    /**
     * When the host loads this package: {@code always}, {@code world}, or {@code manual}.
     *
     * @zh 宿主何时加载本包：{@code always}、{@code world} 或 {@code manual}。
     */
    @ApiSince("0.9.0")
    @ApiMC("*")
    @ApiLoader("*")
    @ApiReadOnly
    public String getLifecycle() {
        ScriptMeta meta = current();
        return meta == null ? null : meta.lifecycle().name().toLowerCase(Locale.ROOT);
    }
}

package ink.tuanzi.neomacros.core.runtime;

import java.nio.file.Path;
import java.util.Map;

/**
 * One dependency package a session may import, as the closure resolver
 * resolved it: its folder on disk and its {@code exports} / {@code main}
 * declaration. The engine maps bare specifiers ({@code <id>},
 * {@code <id>/<sub>}) onto these — the sandbox stays closed otherwise.
 *
 * @param id      the package id ({@code author.name}) the importer spells
 * @param folder  the package folder (directly below the macros root)
 * @param exports the manifest {@code exports} map (empty when undeclared:
 *                then any file of the package may be imported)
 * @param main    the manifest {@code main} (empty means {@code index.js})
 */
public record ModulePackage(String id, Path folder, Map<String, String> exports, String main) {
}

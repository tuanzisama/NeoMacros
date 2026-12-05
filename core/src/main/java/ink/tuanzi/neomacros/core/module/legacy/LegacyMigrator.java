package ink.tuanzi.neomacros.core.module.legacy;

import ink.tuanzi.neomacros.core.module.ScriptMeta;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyFacts;
import ink.tuanzi.neomacros.core.module.legacy.LegacyManifestParser.LegacyPackage;
import ink.tuanzi.neomacros.core.module.manifest.MacroManifest;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns one pre-0.9 package into a current one, as a pure function: it
 * reads the old manifest's facts and the entry source and writes the new
 * {@code neomacro.json} text and the new entry source. Nothing touches the
 * disk here — the caller previews, backs up, and applies.
 *
 * <p>The manifest is written fresh in the fixed key order. The code change
 * is <em>semantically equivalent</em>: no function is renamed and no body is
 * touched, the {@code export} of {@code startup} (and {@code dispose}) goes
 * away, and the registrations the old host used to do for the package are
 * appended at the end of the entry file.</p>
 */
public final class LegacyMigrator {

    /** The binding name of a migrated manifest-driven keypress package. */
    public static final String BINDING_NAME = "main";

    /** The comment that heads the appended lines. */
    public static final String MARKER = "// --- migrated by NeoMacros 0.9 ---";

    /** Why a package cannot be migrated automatically. */
    public static final String STARTUP_NOT_FOUND = "startup_not_found";
    /** The entry declares {@code startup} more than once. */
    public static final String STARTUP_AMBIGUOUS = "startup_ambiguous";
    /** A {@code registerKeybind} call whose arguments are not a key literal and a named handler. */
    public static final String REGISTER_UNSUPPORTED = "register_unsupported_arguments";
    /** The old manifest did not parse into migration facts. */
    public static final String MANIFEST_UNREADABLE = "manifest_unreadable";

    /**
     * One migration plan.
     *
     * @param packageId        the package the plan is for
     * @param applicable       whether it can be applied as it is
     * @param reason           why not, when {@code applicable} is false (one of the {@code *_…} codes)
     * @param manifestFileName the old manifest's file name ({@code neomacro.yml} or an old-style {@code neomacro.json})
     * @param manifestBefore   the old manifest text
     * @param manifestAfter    the new {@code neomacro.json} text
     * @param entryFile        the entry file, relative to the package folder
     * @param entryBefore      the entry source as it is
     * @param entryAfter       the entry source as it will be
     * @param lifecycle        the lifecycle the new manifest declares
     * @param deactivateAfter  whether the package ends up switched off ({@code autostart: false})
     * @param version          the version the version table receives, so the first load is no {@code onInstall}
     * @param notes            what the plan did and what the author should look at
     */
    public record Plan(String packageId, boolean applicable, String reason,
                       String manifestFileName, String manifestBefore, String manifestAfter,
                       String entryFile, String entryBefore, String entryAfter,
                       ScriptMeta.Lifecycle lifecycle, boolean deactivateAfter,
                       String version, List<String> notes) {
    }

    /** One {@code export} keyword to drop: the span of {@code export} plus the whitespace after it. */
    private record Span(int start, int end) {
    }

    /** One edit of the entry source: replace {@code [start, end)} with {@code text}. */
    private record Edit(int start, int end, String text) {
    }

    /** A lifecycle declaration ({@code export [async] function name} / {@code export const name}), over blanked source. */
    private static final Pattern DECLARATION = Pattern.compile(
            "\\bexport\\s+((?:async\\s+)?function|const)\\s+([A-Za-z_$][\\w$]*)");

    /** The old runtime-registration calls, over blanked source. */
    private static final Pattern REGISTER_CALL = Pattern.compile("\\b(registerKeybind|registerKeyPress)\\s*\\(");

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][\\w$]*");

    private static final String UNBOUND = "key.keyboard.unknown";

    private LegacyMigrator() {
    }

    /**
     * Plans the migration of one legacy package.
     *
     * @param legacy       the package as discovery read it
     * @param entryFile    the entry file name, relative to the package folder
     * @param entrySource  the entry source text
     * @param vanillaKey   the key the vanilla controls menu currently holds for a mapping name,
     *                     or null when it cannot be read
     * @param keyOverrides the pre-0.9 {@code core.keybinds} overrides, by package id
     */
    public static Plan plan(LegacyPackage legacy, String entryFile, String entrySource,
                            Function<String, String> vanillaKey, Map<String, String> keyOverrides) {
        String packageId = legacy.identity().packageId();
        String manifestBefore = legacy.manifestText();
        String manifestFileName = legacy.manifestFileName();
        ScriptMeta.Lifecycle lifecycle = legacy.facts().lifecycle();
        boolean deactivateAfter = legacy.facts().startsDisabled();
        String version = legacy.identity().version();

        Builder plan = new Builder(packageId, manifestFileName, manifestBefore,
                manifest(legacy), entryFile, entrySource, lifecycle, deactivateAfter, version);
        if (!MacroManifest.isValidPackageId(packageId)) {
            return plan.reject(MANIFEST_UNREADABLE);
        }

        String blanked = blank(entrySource);
        List<Span> startup = declarations(blanked, "startup");
        if (startup.isEmpty()) {
            return plan.reject(STARTUP_NOT_FOUND);
        }
        if (startup.size() > 1) {
            return plan.reject(STARTUP_AMBIGUOUS);
        }
        List<Edit> edits = new ArrayList<>();
        edits.add(dropExport(startup.get(0)));
        List<Span> dispose = declarations(blanked, "dispose");
        for (Span span : dispose) {
            edits.add(dropExport(span));
        }

        Set<String> used = new LinkedHashSet<>();
        used.add(BINDING_NAME);
        Matcher calls = REGISTER_CALL.matcher(blanked);
        List<String> registered = new ArrayList<>();
        while (calls.find()) {
            RewrittenCall call = rewriteCall(entrySource, blanked, calls.end());
            if (call == null) {
                return plan.reject(REGISTER_UNSUPPORTED, "line " + lineOf(entrySource, calls.start()) + ": the"
                        + " arguments of " + calls.group(1) + " are not a key name and a named handler;"
                        + " rewrite it as neo.input.bindKey('<name>', key, handler) by hand");
            }
            String name = bindingName(call.handler(), lineOf(entrySource, calls.start()), used);
            // The method name and the first argument become the binding name,
            // the key, and the handler: bindKey('<name>', <key>, <handler>).
            edits.add(new Edit(calls.start(), call.handlerAt(),
                    "bindKey('" + name + "', " + call.key() + ", "));
            registered.add(calls.group(1) + " on line " + lineOf(entrySource, calls.start())
                    + " is now bindKey('" + name + "', ...)");
        }

        LegacyFacts facts = legacy.facts();
        List<String> appended = new ArrayList<>();
        switch (facts.kind()) {
            case KEYPRESS -> {
                String key = effectiveKey(packageId, facts, vanillaKey, keyOverrides, plan);
                if (key.isEmpty()) {
                    plan.note("the old manifest declared no key, so no bindKey line was written:"
                            + " bind the key in onLoad yourself");
                } else {
                    String on = facts.on();
                    appended.add("neo.input.bindKey('" + BINDING_NAME + "', '" + key + "', startup,"
                            + " { on: '" + on + "', modifiers: [" + quoted(facts.modifiers()) + "] });");
                    plan.note("the key binding is now neo.input.bindKey('" + BINDING_NAME + "', '" + key
                            + "', startup, ...) at the end of the entry file; the vanilla controls entry is"
                            + " neomacros.key." + packageId + "." + BINDING_NAME);
                }
            }
            case EVENT -> {
                for (String event : facts.events()) {
                    appended.add("neo.events.on('" + event.replace("'", "\\'") + "', startup);");
                }
                plan.note("the " + facts.events().size() + " event subscription(s) of the old manifest are"
                        + " now neo.events.on(..., startup) lines at the end of the entry file");
            }
            case SERVICES -> plan.note("startup is now the onLoad hook: the host calls it after every load"
                    + " and does not wait for it");
        }
        if (facts.events().isEmpty() && facts.kind() == LegacyManifestParser.Kind.EVENT) {
            plan.note("the old manifest listed no event, so no subscription line was written");
        }
        if (!dispose.isEmpty()) {
            plan.note("dispose is now the onUnload hook");
        }
        plan.notes(registered);
        if (deactivateAfter) {
            plan.note("the package was switched off by autostart: false; it stays off after the migration");
        }

        appended.add(facts.kind() == LegacyManifestParser.Kind.SERVICES && !dispose.isEmpty()
                ? "export { startup as onLoad, dispose as onUnload };"
                : facts.kind() == LegacyManifestParser.Kind.SERVICES
                ? "export { startup as onLoad };"
                : !dispose.isEmpty() ? "export { dispose as onUnload };" : null);
        String entryAfter = apply(entrySource, edits) + tail(entrySource, appended);
        return plan.apply(entryAfter);
    }

    /** The new manifest, in the fixed key order; the old behavior fields are left behind. */
    private static String manifest(LegacyPackage legacy) {
        MacroManifest identity = legacy.identity();
        return new MacroManifest(identity.packageId(), identity.name(), identity.version(), identity.author(),
                identity.description(), identity.license(), identity.homepage(), identity.supportURL(),
                identity.main(), Map.of(), legacy.facts().lifecycle(), Map.of(), Map.of(),
                new MacroManifest.Engines(">=0.9.0", List.of()), identity.permissions(), List.of()).toJson();
    }

    /** The key the old package actually ran on: the vanilla value, then the override, then the manifest. */
    private static String effectiveKey(String packageId, LegacyFacts facts, Function<String, String> vanillaKey,
                                        Map<String, String> keyOverrides, Builder plan) {
        String vanilla = vanillaKey == null ? null : vanillaKey.apply("neomacros.script." + packageId);
        if (vanilla != null && !vanilla.isBlank() && !UNBOUND.equals(vanilla)) {
            return vanilla;
        }
        String override = keyOverrides == null ? null : keyOverrides.get(packageId);
        if (override != null && !override.isBlank()) {
            plan.note("the key the vanilla controls menu holds for this package could not be read, so the"
                    + " core.keybinds override was written as the default");
            return override;
        }
        plan.note("the key the vanilla controls menu holds for this package could not be read, so the old"
                + " manifest key is the default; rebind it in the controls menu if you had changed it");
        return facts.key();
    }

    /** The lifecycle declarations of {@code name}, over blanked source. */
    private static List<Span> declarations(String blanked, String name) {
        List<Span> spans = new ArrayList<>();
        Matcher matcher = DECLARATION.matcher(blanked);
        while (matcher.find()) {
            if (matcher.group(2).equals(name)) {
                spans.add(new Span(matcher.start(), matcher.start(1)));
            }
        }
        return spans;
    }

    private static Edit dropExport(Span span) {
        return new Edit(span.start(), span.end(), "");
    }

    /**
     * Reads the arguments of one old registration call: a plain key string
     * literal and a plain handler identifier, right up to the closing
     * parenthesis. Anything else (a call, an inline function, extra
     * arguments) is left to the author.
     */
    private static RewrittenCall rewriteCall(String source, String blanked, int afterParen) {
        int at = skipWhitespace(source, afterParen);
        if (at >= source.length() || (source.charAt(at) != '\'' && source.charAt(at) != '"')) {
            return null;
        }
        char quote = source.charAt(at);
        int closingQuote = blanked.indexOf(quote, at + 1);
        if (closingQuote < 0) {
            return null;
        }
        String key = source.substring(at, closingQuote + 1);
        int comma = skipWhitespace(source, closingQuote + 1);
        if (comma >= source.length() || source.charAt(comma) != ',') {
            return null;
        }
        int handlerAt = skipWhitespace(source, comma + 1);
        Matcher identifier = IDENTIFIER.matcher(source);
        if (!identifier.find(handlerAt) || identifier.start() != handlerAt) {
            return null;
        }
        int closeParen = skipWhitespace(source, identifier.end());
        if (closeParen >= source.length() || source.charAt(closeParen) != ')') {
            return null;
        }
        return new RewrittenCall(key, identifier.group(), handlerAt);
    }

    /** The key literal, the handler identifier, and where the handler starts (the edit's end). */
    private record RewrittenCall(String key, String handler, int handlerAt) {
    }

    /**
     * The binding name of a rewritten registration: the handler's
     * identifier as a slug, else {@code key_<line>}; a name already taken
     * in this package gets a sequence number.
     */
    private static String bindingName(String handler, int line, Set<String> used) {
        String slug = handler.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        if (slug.isEmpty() || slug.length() > 64) {
            slug = "key_" + line;
        }
        String candidate = slug;
        for (int sequence = 2; !used.add(candidate); sequence++) {
            candidate = slug + "_" + sequence;
        }
        return candidate;
    }

    /** Applies the edits, last one first so earlier offsets stay valid. */
    private static String apply(String source, List<Edit> edits) {
        edits.sort(java.util.Comparator.comparingInt(Edit::start).reversed());
        StringBuilder out = new StringBuilder(source);
        for (Edit edit : edits) {
            out.replace(edit.start(), edit.end(), edit.text());
        }
        return out.toString();
    }

    /** The marker and the appended lines, after a blank line. */
    private static String tail(String source, List<String> lines) {
        StringBuilder out = new StringBuilder();
        if (!source.endsWith("\n")) {
            out.append('\n');
        }
        if (!source.endsWith("\n\n")) {
            out.append('\n');
        }
        out.append(MARKER).append('\n');
        for (String line : lines) {
            if (line != null) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String quoted(List<String> values) {
        return values.stream().map(value -> "'" + value + "'").collect(java.util.stream.Collectors.joining(", "));
    }

    private static int skipWhitespace(String text, int at) {
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) {
            at++;
        }
        return at;
    }

    /** The 1-based line {@code at} falls on. */
    static int lineOf(String text, int at) {
        int line = 1;
        for (int i = 0; i < at && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    /**
     * The source with every comment and string literal blanked to spaces
     * (same length, so offsets stay valid): declarations and calls are then
     * searched where they are real, not inside a comment or a string.
     */
    static String blank(String source) {
        char[] out = source.toCharArray();
        int i = 0;
        int length = out.length;
        while (i < length) {
            char c = out[i];
            if (c == '/' && i + 1 < length && out[i + 1] == '/') {
                int end = i;
                while (end < length && out[end] != '\n') {
                    end++;
                }
                blank(out, i, end);
                i = end;
            } else if (c == '/' && i + 1 < length && out[i + 1] == '*') {
                int end = source.indexOf("*/", i + 2);
                end = end < 0 ? length : end + 2;
                blank(out, i, end);
                i = end;
            } else if (c == '\'' || c == '"' || c == '`') {
                // The quotes stay: string spans remain visible to the reader.
                int end = i + 1;
                while (end < length && out[end] != c) {
                    end += out[end] == '\\' ? 2 : 1;
                }
                blank(out, i + 1, Math.min(end, length));
                i = Math.min(end + 1, length);
            } else {
                i++;
            }
        }
        return new String(out);
    }

    private static void blank(char[] text, int from, int to) {
        for (int i = from; i < to; i++) {
            if (text[i] != '\n' && text[i] != '\r') {
                text[i] = ' ';
            }
        }
    }

    /** Collects a plan while it is computed. */
    private static final class Builder {
        private final String packageId;
        private final String manifestFileName;
        private final String manifestBefore;
        private final String manifestAfter;
        private final String entryFile;
        private final String entryBefore;
        private final ScriptMeta.Lifecycle lifecycle;
        private final boolean deactivateAfter;
        private final String version;
        private final List<String> notes = new ArrayList<>();

        Builder(String packageId, String manifestFileName, String manifestBefore, String manifestAfter,
                String entryFile, String entryBefore, ScriptMeta.Lifecycle lifecycle, boolean deactivateAfter,
                String version) {
            this.packageId = packageId;
            this.manifestFileName = manifestFileName;
            this.manifestBefore = manifestBefore;
            this.manifestAfter = manifestAfter;
            this.entryFile = entryFile;
            this.entryBefore = entryBefore;
            this.lifecycle = lifecycle;
            this.deactivateAfter = deactivateAfter;
            this.version = version;
        }

        void note(String note) {
            notes.add(note);
        }

        void notes(List<String> more) {
            notes.addAll(more);
        }

        /** A plan that cannot be applied: the entry is shown unchanged. */
        Plan reject(String reason) {
            return new Plan(packageId, false, reason, manifestFileName, manifestBefore, manifestAfter,
                    entryFile, entryBefore, entryBefore, lifecycle, deactivateAfter, version, List.copyOf(notes));
        }

        Plan reject(String reason, String note) {
            note(note);
            return reject(reason);
        }

        /** A plan that can be applied. */
        Plan apply(String entryAfter) {
            return new Plan(packageId, true, null, manifestFileName, manifestBefore, manifestAfter,
                    entryFile, entryBefore, entryAfter, lifecycle, deactivateAfter, version, List.copyOf(notes));
        }
    }
}

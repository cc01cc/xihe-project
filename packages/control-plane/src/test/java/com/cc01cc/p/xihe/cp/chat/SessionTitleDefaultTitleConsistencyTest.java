package com.cc01cc.p.xihe.cp.chat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The register for {@link SessionTitleRule#DEFAULT_TITLES} (D-1866 / task-24).
 *
 * <p>Why this test exists: the UI sends its <b>localised</b> {@code workspace.sessionDefaultTitle}
 * as the title when it creates a Session
 * ({@code packages/ui/src/stores/session.ts#createSession}), so "still the default" is a
 * UI-defined marker, not a CP one. Hard-coding those strings in CP is unavoidable (CP cannot read
 * TypeScript at runtime), but hard-coding them <i>without a guard</i> fails silently: adding a
 * locale would leave every session in that language permanently unnamed, with no error anywhere.
 *
 * <p>So this test reads the UI locale files and fails when a locale value is not registered on the
 * CP side. {@link #addingANewLocaleDefaultTitleTurnsThisTestRed()} feeds a synthetic new locale
 * through the same check, so a broken extractor cannot make the guard vacuous.
 *
 * <p><b>Which files it reads (task-1047):</b> task-1027 split the single {@code src/i18n/index.ts}
 * into per-domain files under {@code src/i18n/messages/}, and task-1031 splits those further into
 * subdirectories. A guard pinned to {@code index.ts} ends up reading an aggregate that holds no copy
 * literals at all (measured: 2 leaf lines left, against 6,802 under {@code messages/**}): this
 * extractor returned an empty list, and only the {@code size >= 2} assertion is what made that
 * visible. So this test walks <b>every</b> {@code .ts} under {@code src/i18n/messages/} at any depth
 * (recursion, not a file-name list, is what survives the next split), plus {@code index.ts} for the
 * pre-split shape. When nothing can be read it throws instead of passing: a guard that skips itself
 * is worse than no guard. {@code internal/A03-xihe/scripts/check-i18n-consumers.mjs} is the gate
 * that fails when a domain file appears without being registered, or when a registered consumer's
 * declared read face no longer carries the key it depends on.
 */
class SessionTitleDefaultTitleConsistencyTest {

    private static final Pattern UI_DEFAULT_TITLE_PATTERN =
            Pattern.compile("sessionDefaultTitle:\\s*\"([^\"]*)\"");

    /**
     * A quoted key whose value is an object. In the UI locale files that shape occurs <b>only</b> at
     * locale level (measured on the split tree: 32 domain files x 2 locales = 64 hits, no others),
     * so it is a safe locale marker; unquoted keys such as {@code workspace: {} } are namespaces.
     */
    /**
     * Matches a locale root at the message-shard's first nesting level (four spaces): either a
     * quoted BCP-47-ish key ({@code "zh-Hans"}) or the unquoted two/three-letter form the shards
     * use for {@code en}. The 2–3 letter body deliberately excludes namespace keys such as
     * {@code workspace} or {@code common} (nested one level deeper, and longer than a language tag),
     * which is why this can read unquoted roots without treating every object key as a locale.
     */
    private static final Pattern LOCALE_ROOT_PATTERN = Pattern.compile(
            "(?m)^    (?:\"([A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*)\""
                    + "|([A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*))\\s*:\\s*\\{");

    /** Every UI locale source this guard reads, resolved once and in a stable order. */
    private static final List<Path> UI_LOCALE_FILES = locateUiLocaleFiles();

    /** The concatenated locale face every assertion reads from. */
    private static final String UI_LOCALE_SOURCE = UI_LOCALE_FILES.stream()
            .map(SessionTitleDefaultTitleConsistencyTest::readFile)
            .collect(Collectors.joining("\n"));

    @Test
    void everyUiLocaleDefaultTitleIsRegisteredAsCpDefault() {
        List<String> uiValues = extractSessionDefaultTitles(UI_LOCALE_SOURCE);
        assertTrue(uiValues.size() >= 2,
                "expected at least the zh-Hans and en workspace.sessionDefaultTitle values, got "
                        + uiValues + " (sources: " + describeSources() + ")");
        List<String> missing = notRegisteredOnCp(uiValues);
        assertTrue(missing.isEmpty(), () -> "UI locale defaults absent from SessionTitleRule.DEFAULT_TITLES "
                + missing + " - add them on the CP side, otherwise sessions in those languages are"
                + " never auto-named. (UI values read: " + uiValues + " from " + describeSources() + ")");
    }

    @Test
    void addingANewLocaleDefaultTitleTurnsThisTestRed() {
        String hypotheticalNewLocale = UI_LOCALE_SOURCE
                + "\n                sessionDefaultTitle: \"Sitzung ohne Titel\",\n";
        List<String> uiValues = extractSessionDefaultTitles(hypotheticalNewLocale);
        List<String> missing = notRegisteredOnCp(uiValues);
        assertTrue(missing.contains("Sitzung ohne Titel"),
                "the guard must report a newly added locale value as unregistered, got " + missing
                        + " (sources: " + describeSources() + ")");
    }

    @Test
    void cpFallbackTitleIsRegistered() {
        // SessionService.normalizeTitle stores this when the caller sends no title at all.
        assertTrue(SessionTitleRule.DEFAULT_TITLES.contains("Untitled"));
    }

    /**
     * Structural guard for the task-1027 regression shape: the locale face must still be reachable,
     * and <b>every</b> locale root found in it must still carry at least one {@code sessionDefaultTitle}.
     *
     * <p>Deliberately structural rather than a copy assertion: task-1051 / task-1053 edit exactly
     * this wording, and a guard pinned to literal strings would go red for reasons that have nothing
     * to do with the registration it protects. The locale set is derived from the files, so adding a
     * third locale widens this check on its own - and if the extraction ever reads a face that no
     * longer holds the keys, some locale comes back empty instead of the whole check passing.
     */
    @Test
    void everyLocaleRootCarriesItsOwnDefaultTitle() {
        Map<String, List<String>> byLocale = localeBlocks(UI_LOCALE_SOURCE);
        assertTrue(byLocale.size() >= 2,
                "expected at least two locale roots in the UI locale face, got " + byLocale.keySet()
                        + " from " + describeSources());
        List<String> blind = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : byLocale.entrySet()) {
            if (entry.getValue().isEmpty()) {
                blind.add(entry.getKey());
            }
        }
        assertTrue(blind.isEmpty(),
                "locale roots whose blocks carry no sessionDefaultTitle (extraction went blind for"
                        + " them): " + blind + " from " + describeSources());
    }

    /**
     * Cuts the locale face into per-locale blocks in document order - each {@code "xx": {} } marker
     * opens a block ending at the next marker - and collects the default titles found in each.
     */
    private static Map<String, List<String>> localeBlocks(String source) {
        List<Integer> starts = new ArrayList<>();
        List<Integer> ends = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Matcher matcher = LOCALE_ROOT_PATTERN.matcher(source);
        while (matcher.find()) {
            starts.add(matcher.start());
            ends.add(matcher.end());
            names.add(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
        }
        Map<String, List<String>> byLocale = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            int from = ends.get(i);
            int to = i + 1 < starts.size() ? starts.get(i + 1) : source.length();
            byLocale.computeIfAbsent(names.get(i), key -> new ArrayList<>())
                    .addAll(extractSessionDefaultTitles(source.substring(from, Math.max(from, to))));
        }
        return byLocale;
    }

    private static List<String> notRegisteredOnCp(List<String> uiValues) {
        List<String> missing = new ArrayList<>();
        for (String value : uiValues) {
            if (!SessionTitleRule.DEFAULT_TITLES.contains(value)) {
                missing.add(value);
            }
        }
        return missing;
    }

    private static List<String> extractSessionDefaultTitles(String source) {
        List<String> values = new ArrayList<>();
        Matcher matcher = UI_DEFAULT_TITLE_PATTERN.matcher(source);
        while (matcher.find()) {
            values.add(matcher.group(1));
        }
        return values;
    }

    private static String readFile(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException cause) {
            throw new UncheckedIOException("cannot read " + file, cause);
        }
    }

    private static String describeSources() {
        return UI_LOCALE_FILES.size() + " file(s) under packages/ui/src/i18n";
    }

    /**
     * Resolves the UI locale face from the module directory: {@code packages/ui/src/i18n/index.ts}
     * plus <b>every</b> {@code .ts} under {@code packages/ui/src/i18n/messages/} recursively. Fails
     * loudly when no locale source is found, and when the messages directory exists but cannot be
     * walked: an empty read must never look like a pass.
     */
    private static List<Path> locateUiLocaleFiles() {
        Path cursor = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && cursor != null; depth++, cursor = cursor.getParent()) {
            Path i18nDir = cursor.resolve("packages/ui/src/i18n");
            if (!Files.isDirectory(i18nDir)) {
                continue;
            }
            List<Path> found = new ArrayList<>();
            Path index = i18nDir.resolve("index.ts");
            if (Files.isRegularFile(index)) {
                found.add(index);
            }
            Path messages = i18nDir.resolve("messages");
            if (Files.isDirectory(messages)) {
                try (Stream<Path> walk = Files.walk(messages)) {
                    walk.filter(Files::isRegularFile)
                            .filter(path -> path.getFileName().toString().endsWith(".ts"))
                            .sorted(Comparator.comparing(Path::toString))
                            .forEach(found::add);
                } catch (IOException cause) {
                    throw new UncheckedIOException("cannot walk " + messages, cause);
                }
            }
            if (!found.isEmpty()) {
                return found;
            }
        }
        throw new IllegalStateException(
                "no UI locale source found: packages/ui/src/i18n/index.ts and every .ts under"
                        + " packages/ui/src/i18n/messages/ are absent above "
                        + Path.of("").toAbsolutePath());
    }
}

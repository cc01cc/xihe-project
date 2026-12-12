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

class SessionTitleDefaultTitleConsistencyTest {
    private static final Pattern UI_DEFAULT_TITLE_PATTERN =
            Pattern.compile("sessionDefaultTitle:\\s*\"([^\"]*)\"");
    private static final Pattern LOCALE_ROOT_PATTERN = Pattern.compile(
            "(?m)^    (?:\"([A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*)\""
                    + "|([A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8})*))\\s*:\\s*\\{");
    private static final List<Path> UI_LOCALE_FILES = locateUiLocaleFiles();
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
        assertTrue(SessionTitleRule.DEFAULT_TITLES.contains("Untitled"));
    }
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

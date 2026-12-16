package io.tarsdb.common.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The ADR index ({@code docs/adr/README.md}) must agree with the ADR files.
 *
 * <p>The index has two tables: one by ADR number, and one by design section, which is read beside the design
 * to see which sections were filled in or changed. A record missing from either table is a decision a reader
 * of that table never learns about, so every record must appear in both, and every link must name a file
 * that exists. Whether a row's wording is right is left to review; this test only catches omissions.
 */
class AdrIndexTest {

    private static final Pattern ADR_FILE = Pattern.compile("(\\d{4})-[a-z0-9-]+\\.md");
    private static final Pattern LINK = Pattern.compile("\\]\\((" + ADR_FILE.pattern() + ")\\)");
    private static final String BY_SECTION = "## By design section";
    private static final String BY_NUMBER = "## By number";

    @Test
    void everyRecordIsInBothTablesAndEveryLinkResolves() throws IOException {
        Path adrDirectory = adrDirectory();
        SortedSet<String> files = new TreeSet<>();
        try (Stream<Path> paths = Files.list(adrDirectory)) {
            paths.map(path -> path.getFileName().toString())
                    .filter(name -> ADR_FILE.matcher(name).matches() && !name.startsWith("0000-"))
                    .forEach(files::add);
        }
        String index = Files.readString(adrDirectory.resolve("README.md"));

        assertEquals(List.of(), problems(files, index));
    }

    @Test
    void theCheckCatchesEachKindOfMistake() {
        SortedSet<String> files = new TreeSet<>(List.of("0001-a.md", "0002-b.md"));
        String good = index("[0001](0001-a.md) [0002](0002-b.md)", "[0001](0001-a.md), [0002](0002-b.md)");
        assertEquals(List.of(), problems(files, good));

        String missingFromSection = index("[0001](0001-a.md) [0002](0002-b.md)", "[0001](0001-a.md)");
        assertEquals(List.of("0002-b.md is missing from the by-section table"), problems(files, missingFromSection));

        String missingFromNumber = index("[0001](0001-a.md)", "[0001](0001-a.md) [0002](0002-b.md)");
        assertEquals(List.of("0002-b.md is missing from the by-number table"), problems(files, missingFromNumber));

        String dangling =
                index("[0001](0001-a.md) [0002](0002-b.md) [0003](0003-c.md)", "[0001](0001-a.md) [0002](0002-b.md)");
        assertEquals(
                List.of("the by-number table links to 0003-c.md, which does not exist"), problems(files, dangling));

        assertTrue(problems(files, "no headings here").contains("the index has no \"" + BY_SECTION + "\" table"));
    }

    /** Every disagreement between the ADR files and the two tables, in a stable order; empty if none. */
    static List<String> problems(SortedSet<String> files, String index) {
        int section = index.indexOf(BY_SECTION);
        int number = index.indexOf(BY_NUMBER);
        if (section < 0 || number < 0 || number < section) {
            return List.of("the index has no \"" + (section < 0 ? BY_SECTION : BY_NUMBER) + "\" table");
        }
        List<String> problems = new ArrayList<>();
        check("by-section", files, links(index.substring(section, number)), problems);
        check("by-number", files, links(index.substring(number)), problems);
        return problems;
    }

    private static void check(String table, SortedSet<String> files, SortedSet<String> linked, List<String> out) {
        for (String file : files) {
            if (!linked.contains(file)) {
                out.add(file + " is missing from the " + table + " table");
            }
        }
        for (String link : linked) {
            if (!files.contains(link)) {
                out.add("the " + table + " table links to " + link + ", which does not exist");
            }
        }
    }

    private static SortedSet<String> links(String text) {
        SortedSet<String> found = new TreeSet<>();
        Matcher matcher = LINK.matcher(text);
        while (matcher.find()) {
            if (!matcher.group(1).startsWith("0000-")) {
                found.add(matcher.group(1));
            }
        }
        return found;
    }

    private static String index(String byNumber, String bySection) {
        return "# ADRs\n" + BY_SECTION + "\n" + bySection + "\n" + BY_NUMBER + "\n" + byNumber + "\n";
    }

    /** Maven runs tests from the module folder; the ADRs are in the repository root, one or more levels up. */
    private static Path adrDirectory() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve("docs/adr");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("no docs/adr folder above " + Path.of("").toAbsolutePath());
    }
}

package gov.cms.ab2d.testjobs;

import gov.cms.ab2d.testjobs.DataDictionary.Mismatch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The basis field coverage report, as plain-text tables.
 */
class CoverageReport {

    private static final String RULE = "=".repeat(100);

    private final StringBuilder out = new StringBuilder("\nBasis field coverage\n");
    private int sectionNumber;

    /** Compares the dictionaries against claims fetched from BFD */
    CoverageReport live(List<Long> benes, BasisFieldCoverage.Report report, Map<String, Set<ClaimType>> bfdAbsent,
                        Map<String, String> pathErrors) {
        part("LIVE: sandbox claims vs the dictionaries",
                "Benes: " + benes, "Claims by type: " + report.claimsByType());
        section("Overshare", "values in the claims that AB2D's dictionary doesn't allow for that claim type",
                List.of("Element", "Kind", "Claim types", "Values", "Sample"),
                report.overshare().stream()
                        .sorted(Comparator.comparing(BasisFieldCoverage.Overshare::kind)
                                .thenComparing(BasisFieldCoverage.Overshare::signature))
                        .map(o -> List.of(shorten(o.signature()), o.kind(), claimTypes(o.claimTypes()),
                                String.valueOf(o.count()), String.valueOf(o.sample())))
                        .toList());
        section("Undershare or path error", "AB2D dictionary fields with no value in any sampled claim of the type",
                List.of("Field", "No value for"), byClaimType(report.undershare()));
        section("Missing from claims", "BFD dictionary fields with no value in any sampled claim of the type",
                List.of("BFD field", "No value for"), byClaimType(bfdAbsent));
        section("Path errors", "dictionary paths that failed to evaluate",
                List.of("Field", "Error"), pathErrors.entrySet().stream()
                        .map(e -> List.of(e.getKey(), e.getValue())).toList());
        return this;
    }

    /** Compares AB2D's dictionary with the Basis profiles */
    CoverageReport profiles(Map<String, Set<ClaimType>> requiredNotShared,
                            Map<String, Set<ClaimType>> notInProfile) {
        part("STATIC: AB2D's dictionary vs the CARIN BB Basis profiles");
        section("Required, not in AB2D's dictionary", "required profile elements no dictionary row reaches",
                List.of("Element", "Claim types"), byClaimType(requiredNotShared));
        section("Not in profile", "AB2D dictionary paths naming an element the profile doesn't define",
                List.of("Field", "Claim types"), byClaimType(notInProfile));
        return this;
    }

    /** Compares AB2D's dictionary with BFD's, by path and claim type */
    CoverageReport dictionaries(List<Mismatch> bfdOnly, List<Mismatch> ab2dOnly) {
        part("STATIC: AB2D's dictionary vs BFD's Basis dictionary");
        List<String> header = List.of("Field", "Kind", "Claim types", "Same element as", "Path");
        section("In BFD's, not in AB2D's", "BFD dictionary rows with no AB2D row for the same path and claim type",
                header, mismatches(bfdOnly));
        section("In AB2D's, not in BFD's", "AB2D dictionary rows with no BFD row for the same path and claim type",
                header, mismatches(ab2dOnly));
        return this;
    }

    /** using system.out so that the table doesn't get separated into different lines */
    void publish() throws IOException {
        System.out.println(out);

        // adds backticks so we get a code block for the table. Another more arduous option is to make the table markdown
        String summary = System.getenv("GITHUB_STEP_SUMMARY");
        if (summary != null) {
            Files.writeString(Path.of(summary), "```\n" + out + "\n```\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    @Override
    public String toString() {
        return out.toString();
    }

    private void part(String title, String... details) {
        out.append('\n').append(RULE).append('\n').append(title).append('\n');
        Arrays.stream(details).forEach(d -> out.append(d).append('\n'));
        out.append(RULE).append("\n\n");
    }

    private void section(String title, String description, List<String> header, List<List<String>> rows) {
        String heading = ++sectionNumber + ". " + title + " (" + rows.size() + ")";
        out.append(heading).append('\n').append("-".repeat(heading.length())).append('\n');
        out.append(description).append("\n\n");
        out.append(rows.isEmpty() ? "none\n" : table(header, rows)).append('\n');
    }

    private static List<List<String>> byClaimType(Map<String, Set<ClaimType>> rows) {
        return rows.entrySet().stream().map(e -> List.of(shorten(e.getKey()), claimTypes(e.getValue()))).toList();
    }

    private static List<List<String>> mismatches(List<Mismatch> rows) {
        return rows.stream()
                .map(m -> List.of(m.name(), m.pathFound() ? "claim types differ"
                                : m.sameElement().isEmpty() ? "no matching path" : "different path",
                        claimTypes(m.claimTypes()), String.join(", ", m.sameElement()), shorten(m.path())))
                .toList();
    }

    private static String shorten(String signature) {
        return signature.replaceFirst("^ExplanationOfBenefit\\.", "").replace("/Coding]", "]")
                .replaceAll("\\[[^\\]]*/([^/\\]]+)]", "[$1]");
    }

    private static String claimTypes(Set<ClaimType> types) {
        return types.containsAll(EnumSet.allOf(ClaimType.class)) ? "all"
                : types.stream().map(String::valueOf).collect(Collectors.joining(", "));
    }

    private static String table(List<String> header, List<List<String>> rows) {
        int[] widths = new int[header.size()];
        for (List<String> row : Stream.concat(Stream.of(header), rows.stream()).toList()) {
            for (int i = 0; i < row.size(); i++) {
                widths[i] = Math.max(widths[i], row.get(i).length());
            }
        }
        StringBuilder table = new StringBuilder();
        appendRow(table, header, widths);
        appendRow(table, Arrays.stream(widths).mapToObj("-"::repeat).toList(), widths);
        rows.forEach(row -> appendRow(table, row, widths));
        return table.toString();
    }

    private static void appendRow(StringBuilder out, List<String> row, int[] widths) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < row.size(); i++) {
            line.append(i == 0 ? "" : " | ").append(String.format("%-" + widths[i] + "s", row.get(i)));
        }
        out.append(line.toString().stripTrailing()).append('\n');
    }
}

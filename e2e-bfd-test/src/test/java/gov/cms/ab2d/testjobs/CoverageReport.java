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

    private final StringBuilder out = new StringBuilder("\nBasis field coverage\n");

    CoverageReport(List<Long> benes, Map<ClaimType, Integer> claimsByType) {
        out.append("Benes: ").append(benes).append('\n');
        out.append("Claims by type: ").append(claimsByType).append("\n\n");
    }

    /** Sections that compare the dictionaries against the sampled claims */
    CoverageReport live(BasisFieldCoverage.Report report, Map<String, Set<ClaimType>> bfdAbsent) {
        section("Overshare", List.of("Element", "Kind", "Claim types", "Values", "Sample"),
                report.overshare().stream()
                        .sorted(Comparator.comparing(BasisFieldCoverage.Overshare::kind)
                                .thenComparing(BasisFieldCoverage.Overshare::signature))
                        .map(o -> List.of(shorten(o.signature()), o.kind(), claimTypes(o.claimTypes()),
                                String.valueOf(o.count()), String.valueOf(o.sample())))
                        .toList());
        section("Undershare or path error", List.of("Field", "No value for"), byClaimType(report.undershare()));
        section("In BFD's Basis dictionary but no value in sampled claims", List.of("BFD field", "No value for"),
                byClaimType(bfdAbsent));
        return this;
    }

    /** Sections that compare AB2D's dictionary with BFD's, by path and claim type */
    CoverageReport dictionaries(List<Mismatch> bfdOnly, List<Mismatch> ab2dOnly) {
        List<String> header = List.of("Field", "Kind", "Claim types", "Same element as", "Path");
        section("In BFD's Basis dictionary, not in AB2D's", header, mismatches(bfdOnly));
        section("In AB2D's dictionary, not in BFD's Basis dictionary", header, mismatches(ab2dOnly));
        return this;
    }

    /** Sections that compare AB2D's dictionary with the Basis profiles */
    CoverageReport profiles(Map<String, Set<ClaimType>> requiredNotShared,
                            Map<String, Set<ClaimType>> notInProfile) {
        section("Required by Basis profile, not in AB2D's dictionary", List.of("Element", "Claim types"),
                byClaimType(requiredNotShared));
        section("AB2D dictionary path not in Basis profile", List.of("Field", "Claim types"), byClaimType(notInProfile));
        return this;
    }

    CoverageReport pathErrors(Map<String, String> errors) {
        errors.forEach((field, error) ->
                out.append("Dictionary path failed to evaluate: ").append(field).append(": ").append(error).append('\n'));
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

    private void section(String title, List<String> header, List<List<String>> rows) {
        out.append(title).append(" (").append(rows.size()).append(")\n");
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

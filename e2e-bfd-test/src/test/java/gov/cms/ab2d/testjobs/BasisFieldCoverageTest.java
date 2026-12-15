package gov.cms.ab2d.testjobs;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import gov.cms.ab2d.AB2DLocalstackContainer;
import gov.cms.ab2d.bfd.client.BFDClient;
import gov.cms.ab2d.bfd.client.BfdClientVersions;
import gov.cms.ab2d.common.util.AB2DPostgresqlContainer;
import gov.cms.ab2d.fhir.FhirVersion;
import org.apache.http.HttpStatus;
import org.apache.http.client.HttpClient;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.hl7.fhir.r4.model.Bundle;
import org.hl7.fhir.r4.model.ExplanationOfBenefit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests BFD basis profile eobs against v3 data dictionary
 * The report contains the overshared/undershared values. It's possible that structural elements show up as
 * overshared even though they're technically fine by default.
 * Benes are found by searching the sandbox bene id range in order, so the same benes are used while sandbox data
 * stays the same.
 */
@SpringBootTest(properties = "spring.profiles.active=prod")
@ComponentScan(basePackages = {"gov.cms.ab2d.bfd.client"})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
@Tag("e2e-bfd-test")
class BasisFieldCoverageTest {

    /** Synthetic sandbox benes are -700000000001 to -700000000999 */
    private static final long FIRST_CANDIDATE = -700000000001L;
    private static final int MAX_CANDIDATES = 300;
    private static final int CLAIMS_PER_TYPE = 5;

    private static final String PROFILE = "http://hl7.org/fhir/us/carin-bb/StructureDefinition/C4BB-ExplanationOfBenefit-";
    private static final String BASIS_PROFILES = String.join(",",
            PROFILE + "Inpatient-Institutional-Basis%7C2.2.0",
            PROFILE + "Outpatient-Institutional-Basis%7C2.2.0",
            PROFILE + "Professional-NonClinician-Basis%7C2.2.0");

    @Container
    private static final AB2DLocalstackContainer LOCALSTACK_CONTAINER = new AB2DLocalstackContainer();

    @Container
    private static final PostgreSQLContainer postgres = new AB2DPostgresqlContainer();

    @Autowired
    private HttpClient bfdHttpClient;

    @Autowired
    private BfdClientVersions bfdClientVersions;

    private final IParser parser = FhirContext.forR4Cached().newJsonParser();

    @Test
    void basisFieldCoverage() throws IOException {
        List<BasisFieldCoverage.Field> dictionary;
        try (InputStream csv = getClass().getResourceAsStream("/ab2d-v3-dictionary.csv")) {
            dictionary = BasisFieldCoverage.readDictionary(csv);
        }

        List<Long> benes = new ArrayList<>();
        List<ExplanationOfBenefit> eobs = new ArrayList<>();
        findBenes(benes, eobs);

        BasisFieldCoverage.Report report = new BasisFieldCoverage(dictionary).check(eobs);
        printReport(report, benes);

        List<String> missing = BasisFieldCoverage.CLAIM_TYPES.stream()
                .filter(t -> !report.claimsByType().containsKey(t)).toList();
        assertTrue(missing.isEmpty(), "No claims for " + missing + " (benes " + benes + ")");
    }

    /** searches for benes, and if they have a claim that we don't have enough of yet, keep the id */
    private void findBenes(List<Long> benes, List<ExplanationOfBenefit> eobs) throws IOException {
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < MAX_CANDIDATES && !hasEnough(counts); i++) {
            long bene = FIRST_CANDIDATE - i;
            List<ExplanationOfBenefit> found = fetchBasisEobs(bene);
            boolean useful = found.stream()
                    .anyMatch(e -> counts.getOrDefault(BasisFieldCoverage.claimType(e), 0) < CLAIMS_PER_TYPE);
            if (useful) {
                benes.add(bene);
                eobs.addAll(found);
                found.forEach(e -> counts.merge(BasisFieldCoverage.claimType(e), 1, Integer::sum));
            }
        }
    }

    private static boolean hasEnough(Map<String, Integer> counts) {
        return BasisFieldCoverage.CLAIM_TYPES.stream().allMatch(t -> counts.getOrDefault(t, 0) >= CLAIMS_PER_TYPE);
    }

    private List<ExplanationOfBenefit> fetchBasisEobs(long bene) throws IOException {
        List<ExplanationOfBenefit> eobs = new ArrayList<>();
        String url = bfdClientVersions.getUrl(FhirVersion.R4V3) + "ExplanationOfBenefit?patient=" + bene
                + "&_source=NCH&_security:not=42CFRPart2&_profile=" + BASIS_PROFILES;
        while (url != null) {
            HttpGet request = new HttpGet(url);
            request.addHeader(BFDClient.BFD_HDR_BULK_CLIENTID, "basis-field-coverage");
            request.addHeader(BFDClient.BFD_HDR_BULK_JOBID, "basis-field-coverage");
            Bundle bundle;
            try (CloseableHttpResponse response = (CloseableHttpResponse) bfdHttpClient.execute(request)) {
                String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                assertEquals(HttpStatus.SC_OK, response.getStatusLine().getStatusCode(), body);
                bundle = parser.parseResource(Bundle.class, body);
            }
            bundle.getEntry().forEach(e -> eobs.add((ExplanationOfBenefit) e.getResource()));
            url = bundle.getLink(Bundle.LINK_NEXT) == null ? null : bundle.getLink(Bundle.LINK_NEXT).getUrl();
        }
        return eobs;
    }

    /** using system.out so that the table doesn't get separated into different lines */
    private static void printReport(BasisFieldCoverage.Report report, List<Long> benes) throws IOException {
        List<List<String>> overshare = report.overshare().stream()
                .sorted(Comparator.comparing(BasisFieldCoverage.Overshare::kind)
                        .thenComparing(BasisFieldCoverage.Overshare::signature))
                .map(o -> List.of(shorten(o.signature()), o.kind(), claimTypes(o.claimTypes()),
                        String.valueOf(o.count()), String.valueOf(o.sample())))
                .toList();
        List<List<String>> undershare = report.undershare().entrySet().stream()
                .map(e -> List.of(e.getKey(), claimTypes(e.getValue())))
                .toList();

        StringBuilder out = new StringBuilder("\nBasis field coverage\n");
        out.append("Benes: ").append(benes).append('\n');
        out.append("Claims by type: ").append(report.claimsByType()).append("\n\n");
        out.append("Overshare (").append(overshare.size()).append(")\n");
        out.append(table(List.of("Element", "Kind", "Claim types", "Values", "Sample"), overshare)).append('\n');
        out.append("Undershare or path error (").append(undershare.size()).append(")\n");
        out.append(table(List.of("Field", "No value for"), undershare));
        report.pathErrors().forEach((field, error) ->
                out.append("\nDictionary path failed to evaluate: ").append(field).append(": ").append(error));
        System.out.println(out);

        // adds backticks so we get a code block for the table. Another more arduous option is to make the table markdown
        String summary = System.getenv("GITHUB_STEP_SUMMARY");
        if (summary != null) {
            Files.writeString(Path.of(summary), "```\n" + out + "\n```\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private static String shorten(String signature) {
        return signature.replaceFirst("^ExplanationOfBenefit\\.", "").replace("/Coding]", "]")
                .replaceAll("\\[[^\\]]*/([^/\\]]+)]", "[$1]");
    }

    private static String claimTypes(Set<String> types) {
        return types.size() == BasisFieldCoverage.CLAIM_TYPES.size() ? "all" : String.join(", ", types);
    }

    private static String table(List<String> header, List<List<String>> rows) {
        int[] widths = new int[header.size()];
        for (List<String> row : Stream.concat(Stream.of(header), rows.stream()).toList()) {
            for (int i = 0; i < row.size(); i++) {
                widths[i] = Math.max(widths[i], row.get(i).length());
            }
        }
        StringBuilder out = new StringBuilder();
        appendRow(out, header, widths);
        appendRow(out, Arrays.stream(widths).mapToObj("-"::repeat).toList(), widths);
        rows.forEach(row -> appendRow(out, row, widths));
        return out.toString();
    }

    private static void appendRow(StringBuilder out, List<String> row, int[] widths) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < row.size(); i++) {
            line.append(i == 0 ? "" : " | ").append(String.format("%-" + widths[i] + "s", row.get(i)));
        }
        out.append(line.toString().stripTrailing()).append('\n');
    }
}

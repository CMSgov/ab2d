package gov.cms.ab2d.testjobs;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import gov.cms.ab2d.AB2DLocalstackContainer;
import gov.cms.ab2d.bfd.client.BFDClient;
import gov.cms.ab2d.bfd.client.BfdClientVersions;
import gov.cms.ab2d.common.util.AB2DPostgresqlContainer;
import gov.cms.ab2d.fhir.FhirVersion;
import gov.cms.ab2d.testjobs.DataDictionary.Field;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests BFD basis profile eobs against v3 data dictionary
 * The report contains the overshared/undershared values. It's possible that structural elements show up as
 * overshared even though they're technically fine by default.
 * Benes are found by searching the sandbox bene id range in order, so the same benes are used while sandbox data
 * stays the same.
 * The test also checks the dictionary against BFD's dictionary and the CARIN BB Basis profiles and reports
 * a static analysis of possible gaps.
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

    private static final String BASIS_PROFILES = ClaimType.byBasisProfile().keySet().stream()
            .map(name -> "http://hl7.org/fhir/us/carin-bb/StructureDefinition/C4BB-ExplanationOfBenefit-"
                    + name + "-Basis%7C2.2.0")
            .collect(Collectors.joining(","));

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
        List<Field> dictionary;
        try (InputStream csv = getClass().getResourceAsStream("/ab2d-v3-dictionary.csv")) {
            dictionary = DataDictionary.readAb2d(csv);
        }
        List<Field> bfdDictionary;
        try (InputStream yaml = getClass().getResourceAsStream("/bfd-eob-dictionary.yaml")) {
            bfdDictionary = DataDictionary.readBfd(yaml);
        }
        BasisProfiles profiles = new BasisProfiles();

        List<Long> benes = new ArrayList<>();
        List<ExplanationOfBenefit> eobs = new ArrayList<>();
        findBenes(benes, eobs);

        BasisFieldCoverage coverage = new BasisFieldCoverage(dictionary);
        BasisFieldCoverage.Report report = coverage.check(eobs);

        new CoverageReport(benes, report.claimsByType())
                .live(report, coverage.absent(bfdDictionary, eobs))
                .dictionaries(DataDictionary.missingFrom(bfdDictionary, dictionary),
                        DataDictionary.missingFrom(dictionary, bfdDictionary))
                .profiles(profiles.requiredNotShared(dictionary), profiles.notInProfile(dictionary))
                .pathErrors(coverage.pathErrors())
                .publish();

        List<ClaimType> missing = Arrays.stream(ClaimType.values())
                .filter(t -> !report.claimsByType().containsKey(t)).toList();
        assertTrue(missing.isEmpty(), "No claims for " + missing + " (benes " + benes + ")");
    }

    /** searches for benes, and if they have a claim that we don't have enough of yet, keep the id */
    private void findBenes(List<Long> benes, List<ExplanationOfBenefit> eobs) throws IOException {
        Map<ClaimType, Integer> counts = new EnumMap<>(ClaimType.class);
        for (int i = 0; i < MAX_CANDIDATES && !hasEnough(counts); i++) {
            long bene = FIRST_CANDIDATE - i;
            List<ExplanationOfBenefit> found = fetchBasisEobs(bene);
            boolean useful = found.stream()
                    .anyMatch(e -> counts.getOrDefault(ClaimType.of(e), 0) < CLAIMS_PER_TYPE);
            if (useful) {
                benes.add(bene);
                eobs.addAll(found);
                found.forEach(e -> counts.merge(ClaimType.of(e), 1, Integer::sum));
            }
        }
    }

    private static boolean hasEnough(Map<ClaimType, Integer> counts) {
        return Arrays.stream(ClaimType.values()).allMatch(t -> counts.getOrDefault(t, 0) >= CLAIMS_PER_TYPE);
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
}

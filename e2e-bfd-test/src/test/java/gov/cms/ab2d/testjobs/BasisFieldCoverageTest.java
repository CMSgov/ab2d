package gov.cms.ab2d.testjobs;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.parser.IParser;
import gov.cms.ab2d.AB2DLocalstackContainer;
import gov.cms.ab2d.bfd.client.BFDClient;
import gov.cms.ab2d.bfd.client.BfdClientVersions;
import gov.cms.ab2d.common.util.AB2DPostgresqlContainer;
import gov.cms.ab2d.fhir.FhirVersion;
import lombok.extern.slf4j.Slf4j;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests BFD basis profile eobs against v3 data dictionary
 * The report contains the overshared/undershared values. It's possible that structural elements show up as
 * overshared even though they're technically fine by default.
 * Can take bene ids to hardcode its test set, but otherwise it just searches over sandbox bene id range
 */
@Slf4j
@SpringBootTest(properties = "spring.profiles.active=prod")
@ComponentScan(basePackages = {"gov.cms.ab2d.bfd.client"})
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
@Tag("e2e-bfd-test")
class BasisFieldCoverageTest {

    /** Add to this list if we want specific bene ids
     * the pro is that it makes the test repeatable/consistent, the con is that the test has to be updated if bfd is */
    private static final List<Long> BENES = List.of();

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
        if (BENES.isEmpty()) {
            findBenes(benes, eobs);
        } else {
            for (long bene : BENES) {
                benes.add(bene);
                eobs.addAll(fetchBasisEobs(bene));
            }
        }

        BasisFieldCoverage.Report report = new BasisFieldCoverage(dictionary).check(eobs);
        logReport(report, benes);

        List<String> missing = BasisFieldCoverage.CLAIM_TYPES.stream()
                .filter(t -> !report.claimsByType().containsKey(t)).toList();
        assertTrue(missing.isEmpty(), "No claims for " + missing + " (benes " + benes + "); if BENES is pinned, empty it to search again");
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

    private static void logReport(BasisFieldCoverage.Report report, List<Long> benes) {
        log.info("Benes: {}", benes);
        log.info("Claims by type: {}", report.claimsByType());
        log.info("Overshare ({}):", report.overshare().size());
        report.overshare().forEach(o -> log.info("  {} [{}] types={} values={} sample={}",
                o.signature(), o.kind(), o.claimTypes(), o.count(), o.sample()));
        log.info("Undershare or path error ({}):", report.undershare().size());
        report.undershare().forEach((field, types) -> log.info("  {} no value for {}", field, types));
        report.pathErrors().forEach((field, error) -> log.info("Dictionary path failed to evaluate: {}: {}", field, error));
    }
}

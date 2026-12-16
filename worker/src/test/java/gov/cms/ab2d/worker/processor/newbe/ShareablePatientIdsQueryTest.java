package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.coverage.CoverageV3PostgresContainer;
import gov.cms.ab2d.coverage.model.ContractForCoverageDTO;
import gov.cms.ab2d.coverage.model.CoveragePagingRequest;
import gov.cms.ab2d.coverage.service.v3.CoverageV3Service;
import gov.cms.ab2d.coverage.service.v3.CoverageV3ServiceImpl;
import gov.cms.ab2d.coverage.service.v3.CoverageV3SyncService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
@ExtendWith(MockitoExtension.class)
class ShareablePatientIdsQueryTest {

    @Container
    private static final CoverageV3PostgresContainer container = new CoverageV3PostgresContainer();

    private CoverageV3Service coverageV3Service;
    private ShareablePatientIdsQuery query;

    @BeforeEach
    void setUp() {
        coverageV3Service = new CoverageV3ServiceImpl(
                container.getDataSource(),
                Mockito.mock(PropertiesService.class),
                Mockito.mock(CoverageV3SyncService.class)
        );
        query = new ShareablePatientIdsQuery(container.getDataSource(), coverageV3Service);
    }

    @Test
    void whenBeneHasSeveralMbisAndOneOptedOut_thenBeneIsSkipped() {
        // Each MBI is a separate row in the aggregated table
        JdbcTemplate jdbc = new JdbcTemplate(container.getDataSource());
        jdbc.update("""
                INSERT INTO v3.coverage_v3(patient_id, contract, "year", "month", current_mbi)
                VALUES (123, 'Z5555', 2026, 1, '1S00A00AA01'),
                       (123, 'Z5555', 2026, 2, '1S00A00AA02'),
                       (456, 'Z5555', 2026, 1, '1S00A00AA03'),
                       (456, 'Z5555', 2026, 2, '1S00A00AA04'),
                       (789, 'Z5555', 2026, 1, '1S00A00AA05')
                """);
        jdbc.update("""
                INSERT INTO current_mbi(mbi, effective_date, share_data)
                VALUES ('1S00A00AA01', '2025-01-01', false),
                       ('1S00A00AA02', '2025-01-01', true),
                       ('1S00A00AA03', '2025-01-01', true),
                       ('1S00A00AA04', '2025-01-01', null),
                       ('1S00A00AA05', '2025-01-01', true)
                """);
        coverageV3Service.createAggregatedAttributionTable("Z5555");

        assertEquals(List.of(123L, 123L, 456L, 456L, 789L),
                jdbc.queryForList("SELECT patient_id FROM v3.coverage_v3_aggregated_z5555 ORDER BY patient_id", Long.class));
        assertEquals(List.of(456L, 789L), streamed("Z5555"));
        assertEquals(paged("Z5555"), streamed("Z5555"));
    }

    @Test
    void whenContractMissesCoverageMonths_thenFails() {
        coverageV3Service.createAggregatedAttributionTable("S0000");
        CoveragePagingRequest request = CoveragePagingRequest.ofV3(0, null, contract("S0000"), OffsetDateTime.now());

        assertThrows(IllegalArgumentException.class, () -> query.stream(request, id -> { }));
    }

    private static ContractForCoverageDTO contract(String contractNumber) {
        ContractForCoverageDTO dto = new ContractForCoverageDTO();
        dto.setContractNumber(contractNumber);
        dto.setAttestedOn(OffsetDateTime.now().minusMonths(6));
        return dto;
    }

    private List<Long> streamed(String contractNumber) {
        List<Long> ids = new ArrayList<>();
        long count = query.stream(CoveragePagingRequest.ofV3(0, null, contract(contractNumber), OffsetDateTime.now()), ids::add);
        assertEquals(ids.size(), count);
        return ids;
    }

    // Patients the worker sends to BFD
    private List<Long> paged(String contractNumber) {
        List<Long> ids = new ArrayList<>();
        Optional<CoveragePagingRequest> request =
                Optional.of(CoveragePagingRequest.ofV3(1, -1L, contract(contractNumber), OffsetDateTime.now()));
        while (request.isPresent()) {
            var page = coverageV3Service.pageCoverage(request.get());
            page.getCoverageSummaries().forEach(summary -> ids.add(summary.getIdentifiers().getPatientIdV3()));
            request = page.getNextRequest();
        }
        return ids;
    }
}

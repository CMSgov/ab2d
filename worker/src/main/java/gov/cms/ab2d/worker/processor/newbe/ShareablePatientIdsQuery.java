package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.coverage.model.CoveragePagingRequest;
import gov.cms.ab2d.coverage.query.GetAggregatedCoverageMembership;
import gov.cms.ab2d.coverage.repository.CoverageServiceRepository;
import gov.cms.ab2d.coverage.service.v3.CoverageV3Service;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.MessageFormat;
import java.util.function.LongConsumer;

/**
 * Reads the beneficiary list from the job's aggregated table: one BENE_SK per patient, without opt-outs.
 * A patient with several MBIs has one row per MBI. The patient is left out if any of those rows has
 * {@code share_data = false}, the same rule as {@code GetAggregatedCoverageMembership.reduceAndFilter}.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "ab2d.newbe", name = "enabled", havingValue = "true")
public class ShareablePatientIdsQuery {

    private static final String SHAREABLE_PATIENT_IDS = """
            SELECT patient_id, bool_and(share_data IS NOT false) AS shareable
            FROM {0}
            GROUP BY patient_id
            ORDER BY patient_id
            """;

    static final int FETCH_SIZE = 10_000;

    private final DataSource dataSource;
    private final CoverageV3Service coverageV3Service;

    public ShareablePatientIdsQuery(DataSource dataSource, CoverageV3Service coverageV3Service) {
        this.dataSource = dataSource;
        this.coverageV3Service = coverageV3Service;
    }

    /** Returns the number of IDs passed to {@code consumer}. The aggregated table must exist. */
    public long stream(CoveragePagingRequest request, LongConsumer consumer) {
        String contract = request.getContractNumber();
        long start = System.nanoTime();
        verifyCoveragePeriods(request);
        long verifyMs = millisSince(start);

        String table = MessageFormat.format(GetAggregatedCoverageMembership.AGGREGATED_TABLE_NAME, contract);
        String query = MessageFormat.format(SHAREABLE_PATIENT_IDS, table);

        Connection connection = DataSourceUtils.getConnection(dataSource);
        boolean ownTransaction = false;
        try {
            if (connection.getAutoCommit()) {
                connection.setAutoCommit(false);
                ownTransaction = true;
            }
            long count = 0;
            long optedOut = 0;
            long queryStart = System.nanoTime();
            long firstRowMs = -1;
            try (PreparedStatement statement = connection.prepareStatement(query,
                    ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY)) {
                statement.setFetchSize(FETCH_SIZE);
                try (ResultSet rs = statement.executeQuery()) {
                    // Postgres groups and sorts the whole table before the first row comes back
                    firstRowMs = millisSince(queryStart);
                    log.info("[NEWBE] shareable patient IDs query for contract {} returned first rows after {} ms",
                            contract, firstRowMs);
                    while (rs.next()) {
                        if (!rs.getBoolean(2)) {
                            optedOut++;
                            continue;
                        }
                        consumer.accept(rs.getLong(1));
                        count++;
                    }
                }
            }
            long queryMs = millisSince(queryStart);
            log.info("[NEWBE] shareable patient IDs for contract {}: patients={} shareable={} optedOut={} "
                            + "verifyCoverageMs={} firstRowMs={} queryAndConsumeMs={} fetchSize={}",
                    contract, count + optedOut, count, optedOut, verifyMs, firstRowMs, queryMs, FETCH_SIZE);
            if (ownTransaction) {
                connection.commit();
            }
            return count;
        } catch (SQLException e) {
            rollbackQuietly(connection, ownTransaction);
            throw new UncategorizedSQLException("stream shareable patient IDs", query, e);
        } catch (RuntimeException e) {
            rollbackQuietly(connection, ownTransaction);
            throw e;
        } finally {
            if (ownTransaction) {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException e) {
                    log.warn("Could not restore autocommit after streaming patient IDs", e);
                }
            }
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /** Same check as {@code CoverageV3ServiceImpl.pageCoverage}: no month of coverage may be missing. */
    private void verifyCoveragePeriods(CoveragePagingRequest request) {
        String contract = request.getContractNumber();
        int expected = CoverageServiceRepository.getExpectedCoveragePeriods(request);
        int actual = coverageV3Service.getCoveragePeriodsInAggregatedTable(contract);
        if (actual != expected) {
            String message = "[NEWBE] Expected coverage periods (%d) and actual coverage periods (%d) do not match for contract %s"
                    .formatted(expected, actual, contract);
            log.warn(message);
            if (!contract.startsWith("Z")) {
                throw new IllegalArgumentException(message);
            }
        }
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private static void rollbackQuietly(Connection connection, boolean ownTransaction) {
        if (!ownTransaction) {
            return;
        }
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.warn("Could not roll back after streaming patient IDs failed", e);
        }
    }
}

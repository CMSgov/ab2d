package gov.cms.ab2d.coverage.service.v3;

import datadog.trace.api.Trace;
import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.common.util.DatadogSpans;
import gov.cms.ab2d.coverage.model.YearMonthRecord;
import gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditAction;
import gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditLog;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static gov.cms.ab2d.common.util.PropertyConstants.*;
import static gov.cms.ab2d.coverage.service.v3.CoverageV3ServiceImpl.executeTimedQuery;
import static gov.cms.ab2d.coverage.service.v3.CoverageV3SyncSource.CRON_JOB;
import static gov.cms.ab2d.coverage.service.v3.CoverageV3SyncResult.*;
import static gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditAction.COPY_FROM_STAGING;
import static gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditAction.COPY_TO_HISTORICAL;
import static java.lang.String.format;

@Slf4j
@Component
public class CoverageV3SyncServiceImpl  implements CoverageV3SyncService {

    private final CoverageV3LockWrapper recentCoverageLock;
    private final CoverageV3LockWrapper historicalCoverageLock;
    private final CoverageV3AuditLog audit;
    private final CoverageV3SyncMetrics metrics;
    private final PropertiesService propertiesService;
    private final DataSource dataSource;
    private final TransactionTemplate archiveTransaction;

    private final Set<String> contractsPendingSummaryRebuild = ConcurrentHashMap.newKeySet();

    public CoverageV3SyncServiceImpl(
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            @Qualifier("recentCoverageLock") CoverageV3LockWrapper recentCoverageLock,
            @Qualifier("historicalCoverageLock") CoverageV3LockWrapper historicalCoverageLock,
            CoverageV3AuditLog audit,
            CoverageV3SyncMetrics metrics,
            PropertiesService propertiesService) {
        this.dataSource = dataSource;
        this.archiveTransaction = new TransactionTemplate(transactionManager);
        this.archiveTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.archiveTransaction.setTimeout(ARCHIVE_TRANSACTION_TIMEOUT_SECONDS);
        this.recentCoverageLock = recentCoverageLock;
        this.historicalCoverageLock = historicalCoverageLock;
        this.audit = audit;
        this.metrics = metrics;
        this.propertiesService = propertiesService;
    }


    private static final String HISTORY_SUMMARY_WORK_MEM = "512MB";

    // Upper bound for each archive transaction. The Postgres statement_timeout is disabled inside them because the
    // history summary rebuild for large contracts (e.g. S4802, ~14M rows) can run longer than the server default
    private static final int ARCHIVE_TRANSACTION_TIMEOUT_SECONDS = 10_800;

    private static final String COVERAGE_V3_TABLE_RECENT = "v3.coverage_v3";
    private static final String COVERAGE_V3_TABLE_HISTORICAL = "v3.coverage_v3_historical";
    private static final String COVERAGE_V3_STAGING_TABLE = "v3.coverage_v3_staging";

    private static final String RECORD_COUNT_BY_CONTRACT =
        "SELECT count(*) FROM %s WHERE contract = :contract";

    private static final String DELETE_RECORDS_FOR_CONTRACT_AND_GET_ROWS_DELETED =
    """
    WITH deleted_rows AS (
        DELETE FROM %s WHERE contract = :contract RETURNING *
    )
    SELECT count(*) FROM deleted_rows
    """;

    private static final String DELETE_REPLACEABLE_RECORDS_FOR_CONTRACT_AND_GET_ROWS_DELETED =
    """
    WITH deleted_rows AS (
        DELETE FROM %s recent
        WHERE recent.contract = :contract
          AND (
              EXISTS (
                  SELECT 1 FROM %s staging
                  WHERE staging.contract = recent.contract
                    AND staging.year = recent.year
                    AND staging.month = recent.month
              )
              OR EXISTS (
                  SELECT 1 FROM %s historical
                  WHERE historical.contract = recent.contract
                    AND historical.year = recent.year
                    AND historical.month = recent.month
                    AND historical.patient_id = recent.patient_id
                    AND historical.current_mbi IS NOT DISTINCT FROM recent.current_mbi
              )
          )
        RETURNING *
    )
    SELECT count(*) FROM deleted_rows
    """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_STAGING_TABLE, COVERAGE_V3_TABLE_HISTORICAL);

    private static final String COUNT_UNREPLACEABLE_ROWS_FOR_CONTRACT =
    """
    SELECT count(*)
    FROM %s recent
    WHERE recent.contract = :contract
      AND NOT EXISTS (
          SELECT 1 FROM %s staging
          WHERE staging.contract = recent.contract
            AND staging.year = recent.year
            AND staging.month = recent.month
      )
      AND NOT EXISTS (
          SELECT 1 FROM %s historical
          WHERE historical.contract = recent.contract
            AND historical.year = recent.year
            AND historical.month = recent.month
            AND historical.patient_id = recent.patient_id
            AND historical.current_mbi IS NOT DISTINCT FROM recent.current_mbi
      )
    """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_STAGING_TABLE, COVERAGE_V3_TABLE_HISTORICAL);

    private static final String COPY_FROM_STAGING_TO_COVERAGE_V3 =
    """
    WITH inserted_rows AS (
        INSERT INTO %s SELECT * FROM %s WHERE contract = :contract RETURNING *
    )
    SELECT count(*) FROM inserted_rows;
    """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_STAGING_TABLE);

    private static final String HISTORICAL_SYNC_FOR_CONTRACT =
    """
    WITH inserted_rows AS (
        INSERT INTO %s (patient_id, contract, year, month, current_mbi)
        SELECT coverage.patient_id, coverage.contract, coverage.year, coverage.month, coverage.current_mbi
        FROM %s coverage
        WHERE NOT EXISTS (
            SELECT 1
            FROM %s historical
            WHERE historical.patient_id = coverage.patient_id
              AND historical.contract = coverage.contract
              AND historical.year = coverage.year
              AND historical.month = coverage.month
              AND historical.current_mbi = coverage.current_mbi
        )
        AND contract = :contract
        AND make_date(coverage.year, coverage.month, 1) < (date_trunc('month', CURRENT_DATE) - interval '2 months')::date
        ON CONFLICT (patient_id, contract, year, month, current_mbi)
        DO NOTHING
        RETURNING *
    )
    
    SELECT count(*) FROM inserted_rows;
    """.formatted(COVERAGE_V3_TABLE_HISTORICAL, COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_TABLE_HISTORICAL);

    private static final String DELETE_OLD_MONTHS_SQL_FOR_CONTRACT =
    """
    WITH deleted_rows AS (
        DELETE FROM %s recent
        WHERE recent.contract = :contract
          AND make_date(recent.year, recent.month, 1) < (date_trunc('month', CURRENT_DATE) - interval '2 months')::date
          AND EXISTS (
              SELECT 1 FROM %s historical
              WHERE historical.contract = recent.contract
                AND historical.year = recent.year
                AND historical.month = recent.month
                AND historical.patient_id = recent.patient_id
                AND historical.current_mbi IS NOT DISTINCT FROM recent.current_mbi
          )
        RETURNING *
    )

    SELECT count(*) FROM deleted_rows;
    """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_TABLE_HISTORICAL);

    private static final String COUNT_UNARCHIVED_OLD_ROWS_FOR_CONTRACT =
    """
    SELECT count(*)
    FROM %s recent
    WHERE recent.contract = :contract
      AND make_date(recent.year, recent.month, 1) < (date_trunc('month', CURRENT_DATE) - interval '2 months')::date
      AND NOT EXISTS (
          SELECT 1 FROM %s historical
          WHERE historical.contract = recent.contract
            AND historical.year = recent.year
            AND historical.month = recent.month
            AND historical.patient_id = recent.patient_id
            AND historical.current_mbi IS NOT DISTINCT FROM recent.current_mbi
      )
    """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_TABLE_HISTORICAL);

    private static final String DELETE_HISTORY_SUMMARY_FOR_CONTRACT =
        "DELETE FROM v3.coverage_v3_history_summary WHERE contract = :contract";

    private static final String INSERT_HISTORY_SUMMARY_FOR_CONTRACT =
    """
    INSERT INTO v3.coverage_v3_history_summary
        (contract, patient_id, current_mbi, historical_coverage_summaries)
    SELECT contract, patient_id, current_mbi,
           array_agg(array[year, month] ORDER BY year ASC, month ASC)
    FROM v3.coverage_v3_historical
    WHERE contract = :contract
    GROUP BY contract, patient_id, current_mbi
    """;

    private static final String GET_CONTRACTS_WITH_ACTIVE_V3_JOBS =
        "SELECT DISTINCT contract_number FROM job WHERE status IN ('IN_PROGRESS', 'SUBMITTED') AND fhir_version='R4V3'" ;

    private static final String IS_CONTRACT_ATTESTED =
        "SELECT count(*) FROM contract.contract WHERE contract_number = :contract AND attested_on IS NOT NULL";

    private static final String GET_CONTRACTS_WITH_COVERAGE_IN_STAGING =
        "SELECT DISTINCT contract FROM %s"
        .formatted(COVERAGE_V3_STAGING_TABLE);

    private static final String GET_CONTRACTS_IN_RECENT_COVERAGE_TABLE =
        "SELECT DISTINCT contract FROM %s"
        .formatted(COVERAGE_V3_TABLE_RECENT);

    private static final String GET_INACTIVE_CONTRACTS_IN_HISTORY_SUMMARY =
    """
    SELECT DISTINCT contract FROM v3.coverage_v3_history_summary
    WHERE contract IN (
        SELECT contract_number FROM contract.contract
        WHERE attested_on IS NULL
           OR (hpms_end_date IS NOT NULL AND hpms_end_date < :cutoff)
    )
    """;

    private static final String DELETE_INACTIVE_CONTRACTS_FROM_HISTORY_SUMMARY =
    """
    WITH deleted_rows AS (
        DELETE FROM v3.coverage_v3_history_summary
        WHERE contract IN (
            SELECT contract_number FROM contract.contract
            WHERE attested_on IS NULL
               OR (hpms_end_date IS NOT NULL AND hpms_end_date < :cutoff)
        )
        RETURNING contract
    )
    SELECT contract FROM deleted_rows;
    """;

    private static final String POPULATE_HISTORY_SUMMARY_COVERAGE_PERIODS_FOR_CONTRACT =
    """
    WITH
    coverage_periods_unparsed AS (
        SELECT DISTINCT json_array_elements(to_json(historical_coverage_summaries))::TEXT AS text
        FROM v3.coverage_v3_history_summary
        WHERE contract='%s'
    ),
    coverage_periods_parsed AS (
        SELECT
        '%s' AS contract,
        split_part(translate(text, '[]', ''), ',', 1)::INT AS year,
        split_part(translate(text, '[]', ''), ',', 2)::INT AS month
        FROM coverage_periods_unparsed
        ORDER BY year ASC, month ASC
    )
    
    INSERT INTO v3.coverage_v3_history_summary_coverage_periods
    SELECT * FROM coverage_periods_parsed
    ON CONFLICT (contract, year, month)
    DO NOTHING
    """;

    private static final String QUERY_BFD_COVERAGE_SYNC_IN_PROGRESS =
    """
    SELECT month, year, contract_number FROM ab2d.bene_coverage_period WHERE status='IN_PROGRESS'
    """;

    // Set query timeout of 90 minutes, otherwise large contracts may cause org.springframework.dao.QueryTimeoutException
    @Transactional(timeout=5400)
    @Trace(operationName = "ab2d.coverage.sync_from_staging_v3")
    public CoverageV3SyncResult copyFromStagingTablesToRecent(String contract, CoverageV3SyncSource source) {
        DatadogSpans.setTag("contract", contract);
        DatadogSpans.setTag("component", "coverage");
        DatadogSpans.setTag("sync.source", source.name());
        val action = COPY_FROM_STAGING;
        CoverageV3SyncResult result = null;

        if (isTestContract(contract)) {
            return NO_COVERAGE_FOUND_FOR_CONTRACT;
        } else if (!isContractAttested(contract)) {
            log.info("[V3] Contract {} is not attested; skipping staging copy", contract);
            result = NO_COVERAGE_FOUND_FOR_CONTRACT;
            audit.log(action, result, contract, "Contract is not attested", null);
            return result;
        } else if (source == CRON_JOB && isBfdCoverageSyncInProgress()) {
            log.info("[V3] BFD coverage sync is in progress; Skipping copyFromStagingTablesToRecent() for contract {}", contract);
            result = BFD_COVERAGE_SYNC_IN_PROGRESS;
            audit.log(action, result, contract, null, null);
            return result;
        }
        else if (idrImporterInProgress()) {
            result = IDR_IMPORTER_IN_PROGRESS;
            audit.log(action, result, contract, null, null);
            return result;
        } else if (source == CRON_JOB && contractHasJobInProgress(contract)) {
            result = JOB_IN_PROGRESS_FOR_CONTRACT;
            audit.log(action, result, contract, null, null);
            return result;
        }

        val rowsInStaging = executeTimedQuery(
            format("[V3] getCoveragePeriodCountForCoverageV3Staging contract=%s", contract),
            () -> getCoveragePeriodCountForCoverageV3Staging(contract)
        );
        DatadogSpans.setMetric("coverage.v3.rows_in_staging", rowsInStaging);
        log.info("[V3] Found {} rows in staging table for contract {}", rowsInStaging, contract);

        if (rowsInStaging == 0) {
            result = NO_COVERAGE_FOUND_FOR_CONTRACT;
            audit.log(action, result, contract, null, Map.of("rowsInStaging", 0));
            metrics.recordImport(source, contract, result, 0, null, null);
            return result;
        } else {
            audit.log(action, null, contract, null, Map.of("rowsInStaging", rowsInStaging));
        }

        val lock = recentCoverageLock.getCoverageLock(contract);
        val locked = lock.tryLock();
        try {
            if (locked) {
                return copyFromStagingToRecentCoverageTable(contract, rowsInStaging, source);
            } else {
                result = UNABLE_TO_ACQUIRE_LOCK_FOR_CONTRACT;
                log.info("[V3] Unable to acquire lock for contract {}", contract);
                audit.log(action, result, contract, null, null);
                metrics.recordImport(source, contract, result, rowsInStaging, null, null);
                return result;
            }
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    private CoverageV3SyncResult copyFromStagingToRecentCoverageTable(final String contract, final int rowsInStaging,
            final CoverageV3SyncSource source) {
        val action = COPY_FROM_STAGING;
        CoverageV3SyncResult result = null;

        val rowsInCoverageBeforeCopy = executeTimedQuery(
                format("[V3] getCoveragePeriodCountForCoverageV3 contract=%s", contract),
                () -> getCoveragePeriodCountForCoverageV3(contract)
        );
        log.info("Found {} rows in coverage table for contract {}", rowsInCoverageBeforeCopy, contract);
        audit.log(action, null, contract, null, Map.of("rowsInCoverageBeforeCopy", rowsInCoverageBeforeCopy));

        val rowsPreserved = executeTimedQuery(
                format("[V3] countUnreplaceableRowsForContract contract=%s", contract),
                () -> countUnreplaceableRowsForContract(contract)
        );

        metrics.recordPreservedRows(source, contract, rowsPreserved);
        if (rowsPreserved > 0) {
            log.warn("[V3] Preserving {} rows for contract {} whose coverage months are in neither staging nor "
                    + "historical; the staging copy would previously have destroyed them", rowsPreserved, contract);
            audit.log(action, null, contract, "Preserved unreplaceable coverage months", Map.of("rowsPreserved", rowsPreserved));
        }

        log.info("[V3] Preparing to delete rows in coverage table for contract {}...", contract);
        val rowsInCoverageDeleted = executeTimedQuery(
                format("[V3] deleteReplaceableFromCoverageAndGetRowsDeleted contract=%s", contract),
                () -> deleteReplaceableFromCoverageAndGetRowsDeleted(contract)
        );
        log.info("[V3] Deleted {} rows in coverage table for contract {}", rowsInCoverageDeleted, contract);
        audit.log(action, null, contract, null, Map.of("rowsInCoverageDeleted", rowsInCoverageDeleted));

        log.info("[V3] Preparing to copy rows from staging to coverage for contract {}...", contract);
        try {
            val rowsInserted = executeTimedQuery(
                format("[V3] batchCopyFromStagingToCoverage contract=%s", contract),
                () -> batchCopyFromStagingToCoverage(contract)
            );
            log.info("[V3] Copied {} rows from staging to coverage for contract {}", rowsInserted, contract);
            audit.log(action, null, contract, null, Map.of("rowsInserted", rowsInserted));
        } catch (Exception e) {
            /**
             * If this step fails, there may be incomplete attribution data copied from staging to the recent coverage
             * table. The sync will be re-attempted the next time the cron job fires OR when a job is run, so this
             * will correct itself eventually
             */
            log.error("[V3] Failed to copy rows from staging to coverage for contract {}", contract, e);
            result = SYNC_FAILED_FOR_CONTRACT;
            audit.log(action, result, contract, "batchCopyFromStagingToCoverage failed: " + e.getMessage(),
                    Map.of("exception", e.getClass().getName()));
            metrics.recordImport(source, contract, result, rowsInStaging, rowsInCoverageBeforeCopy, null);
            return result;
        }

        val rowsInCoverageAfterCopy = executeTimedQuery(
                format("[V3] getCoveragePeriodCountForCoverageV3 contract=%s", contract),
                () -> getCoveragePeriodCountForCoverageV3(contract)
        );
        log.info("[V3] Coverage table now contains {} rows for contract {}", rowsInCoverageAfterCopy, contract);
        audit.log(action, null, contract, null, Map.of("rowsInCoverageAfterCopy", rowsInCoverageAfterCopy));

        val expectedRowsAfterCopy = rowsInStaging + rowsPreserved;
        if (expectedRowsAfterCopy != rowsInCoverageAfterCopy) {
            log.error("[V3] Expected row count in coverage ({} staged + {} preserved) != actual ({}) for contract {}",
                    rowsInStaging,
                    rowsPreserved,
                    rowsInCoverageAfterCopy,
                    contract
            );
            result = SYNC_FAILED_FOR_CONTRACT;
            audit.log(action, result, contract, "expectedRowsAfterCopy does not match rowsInCoverageAfterCopy",
                    Map.of("rowsInStaging", rowsInStaging, "rowsPreserved", rowsPreserved, "rowsInCoverageAfterCopy", rowsInCoverageAfterCopy));
            metrics.recordImport(source, contract, result, rowsInStaging, rowsInCoverageBeforeCopy, rowsInCoverageAfterCopy);
            return result;
        }

        log.info("[V3] Preparing to delete rows in staging for contract {}", contract);
        val rowsInStagingDeleted = executeTimedQuery(
                format("[V3] deleteFromStagingAndGetRowsDeleted contract=%s", contract),
                () -> deleteFromStagingAndGetRowsDeleted(contract)
        );
        audit.log(action, result, contract, null, Map.of("rowsInStagingDeleted", rowsInStagingDeleted));

        if (rowsInStagingDeleted != rowsInStaging) {
            log.error("[V3] Row count deleted from staging ({}) != row count staged ({}) for contract {}",
                    rowsInStagingDeleted,
                    rowsInStaging,
                    contract
            );
            result = SYNC_FAILED_FOR_CONTRACT;
            audit.log(action, result, contract, "rowsInStagingDeleted does not match rowsInStaging",
                    Map.of("rowsInStagingDeleted", rowsInStagingDeleted, "rowsInStaging", rowsInStaging));
            metrics.recordImport(source, contract, result, rowsInStaging, rowsInCoverageBeforeCopy, rowsInCoverageAfterCopy);
            return result;
        }

        log.info("[V3] Coverage data successfully copied from staging table for contract {}", contract);
        result = SYNC_SUCCESSFUL_FOR_CONTRACT;
        audit.log(action, result, contract, null, Map.of("rowsInStagingDeleted", rowsInStagingDeleted, "rowsInCoverageAfterCopy", rowsInCoverageAfterCopy));
        metrics.recordImport(source, contract, result, rowsInStaging, rowsInCoverageBeforeCopy, rowsInCoverageAfterCopy);
        return result;
    }

    // Archives a contract in two transactions, each without a Postgres statement_timeout:
    @Trace(operationName = "ab2d.coverage.sync_to_historical_v3")
    public CoverageV3SyncResult moveToHistorical(String contract, CoverageV3SyncSource source) {
        DatadogSpans.setTag("contract", contract);
        DatadogSpans.setTag("component", "coverage");
        DatadogSpans.setTag("sync.source", source.name());
        val action = COPY_TO_HISTORICAL;
        CoverageV3SyncResult result = null;

        if (isTestContract(contract)) {
            result = NO_COVERAGE_FOUND_FOR_CONTRACT;
            return result;
        } else if (source == CRON_JOB && isBfdCoverageSyncInProgress()) {
            log.info("[V3] BFD coverage sync is in progress; Skipping moveToHistorical() for contract {}", contract);
            result = BFD_COVERAGE_SYNC_IN_PROGRESS;
            audit.log(action, result, contract, null, null);
            return result;
        }
        else if (source == CRON_JOB && contractHasJobInProgress(contract)) {
            result = JOB_IN_PROGRESS_FOR_CONTRACT;
            audit.log(action, result, contract, null, null);
            return result;
        }

        val lock = historicalCoverageLock.getCoverageLock(contract);
        val locked = lock.tryLock();
        try {
            if (locked) {
                final int rowsMoved;
                try {
                    rowsMoved = inArchiveTransaction(() -> executeTimedQuery(
                            format("[V3] moveToHistoricalInternal contract=%s", contract),
                            () -> moveToHistoricalInternal(contract)
                    ));
                } catch (RuntimeException e) {
                    log.error("[V3] Failed to move rows to historical coverage table for contract {}", contract, e);
                    result = SYNC_FAILED_FOR_CONTRACT;
                    audit.log(action, result, contract, "moveToHistoricalInternal failed: " + e.getMessage(),
                            Map.of("exception", e.getClass().getName()));
                    metrics.recordHistorical(source, contract, result, null, null);
                    return result;
                }
                DatadogSpans.setMetric("coverage.v3.rows_moved", rowsMoved);
                log.info("[V3] Moved {} rows to historical coverage table for contract {}", rowsMoved, contract);

                if (rowsMoved > 0) {
                    audit.log(action, null, contract, null, Map.of("rowsMoved", rowsMoved));
                    contractsPendingSummaryRebuild.add(contract);
                }

                val rebuildSummary = contractsPendingSummaryRebuild.contains(contract);
                if (rebuildSummary && rowsMoved == 0) {
                    log.info("[V3] Rebuilding history summary for contract {}: rows were moved to historical by an "
                            + "earlier pass whose rebuild failed", contract);
                }

                final int rowsDeleted;
                try {
                    rowsDeleted = inArchiveTransaction(() -> {
                        if (rebuildSummary) {
                            rebuildHistorySummary(contract);
                        }
                        return executeTimedQuery(
                                format("[V3] deleteMonthsOldCoverage contract=%s", contract),
                                () -> deleteMonthsOldCoverage(contract)
                        );
                    });
                } catch (RuntimeException e) {
                    log.error("[V3] Failed to rebuild history summary or delete archived rows for contract {}; "
                            + "rows already moved to historical are kept and the rebuild will be retried",
                            contract, e);
                    result = SYNC_FAILED_FOR_CONTRACT;
                    audit.log(action, result, contract, "History summary rebuild or delete failed: " + e.getMessage(),
                            Map.of("exception", e.getClass().getName(), "rowsMoved", rowsMoved));
                    metrics.recordHistorical(source, contract, result, rowsMoved, null);
                    return result;
                }
                contractsPendingSummaryRebuild.remove(contract);
                if (rebuildSummary) {
                    audit.log(action, null, contract, "Populated history summary table", null);
                    audit.log(action, null, contract, "Populated history summary coverage period table", null);
                }

                DatadogSpans.setMetric("coverage.v3.rows_deleted", rowsDeleted);
                log.info("[V3] Deleted {} rows from recent coverage table for contract {}", rowsDeleted, contract);

                int unarchivedOldRows = countUnarchivedOldRowsForContract(contract);
                DatadogSpans.setMetric("coverage.v3.unarchived_old_rows", unarchivedOldRows);
                metrics.recordUnarchivedOldRows(source, contract, unarchivedOldRows);

                if (unarchivedOldRows > 0) {
                    log.error("[V3] {} rows for contract {} are below the retention cutoff but absent from the "
                            + "historical table; archive is incomplete", unarchivedOldRows, contract);
                    result = SYNC_FAILED_FOR_CONTRACT;
                    audit.log(action, result, contract, "Coverage below retention cutoff is missing from historical",
                            Map.of("unarchivedOldRows", unarchivedOldRows, "rowsMoved", rowsMoved, "rowsDeleted", rowsDeleted));
                    metrics.recordHistorical(source, contract, result, rowsMoved, rowsDeleted);
                    return result;
                }

                if (rowsMoved == 0 && rowsDeleted == 0) {
                    metrics.recordHistorical(source, contract, NO_COVERAGE_FOUND_FOR_CONTRACT, 0, 0);
                    return NO_COVERAGE_FOUND_FOR_CONTRACT;
                }

                result = SYNC_SUCCESSFUL_FOR_CONTRACT;
                audit.log(action, result, contract, null, Map.of("rowsDeleted", rowsDeleted, "rowsMoved", rowsMoved));
                metrics.recordHistorical(source, contract, result, rowsMoved, rowsDeleted);
                return result;
            } else {
                log.info("[V3] Unable to acquire lock for contract {}", contract);
                result = UNABLE_TO_ACQUIRE_LOCK_FOR_CONTRACT;
                audit.log(action, result, contract, null, null);
                metrics.recordHistorical(source, contract, result, null, null);
                return result;
            }
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    @Override
    public List<String> getContractsInRecentCoverageTable() {
        val template = new JdbcTemplate(this.dataSource);
        return template.queryForList(GET_CONTRACTS_IN_RECENT_COVERAGE_TABLE, String.class);
    }

    @Override
    public List<String> getContractsInCoverageStagingTable() {
        val template = new JdbcTemplate(this.dataSource);
        return template.queryForList(GET_CONTRACTS_WITH_COVERAGE_IN_STAGING, String.class);
    }

    @Override
    public List<String> getContractsWithActiveV3Jobs() {
        val template = new JdbcTemplate(this.dataSource);
        return template.queryForList(GET_CONTRACTS_WITH_ACTIVE_V3_JOBS, String.class);
    }

   int getCoveragePeriodCountForCoverageV3(final String contract) {
        val formattedQuery = format(RECORD_COUNT_BY_CONTRACT, COVERAGE_V3_TABLE_RECENT);
        return executeQueryForContract(contract, formattedQuery);
    }

   int getCoveragePeriodCountForCoverageV3Staging(final String contract) {
        val formattedQuery = format(RECORD_COUNT_BY_CONTRACT, COVERAGE_V3_STAGING_TABLE);
        return executeQueryForContract(contract, formattedQuery);
    }

    @Deprecated
    // Replaced by batchCopyFromStagingToCoverage
    int copyFromStagingToCoverage(final String contract) {
        return executeQueryForContract(contract, COPY_FROM_STAGING_TO_COVERAGE_V3);
    }

    // Copy from staging to recent coverage for the given contract one month at a time
    int batchCopyFromStagingToCoverage(final String contract) {
        val template = new NamedParameterJdbcTemplate(this.dataSource);

        val queryPeriodCountByMonth =
        """
        SELECT year, month, count(*)
        FROM %s
        WHERE contract = :contract
        GROUP BY contract, month, year
        """.formatted(COVERAGE_V3_STAGING_TABLE);

        val periodCountByMonth = new HashMap<YearMonthRecord, Long>();
        template.query(queryPeriodCountByMonth, Map.of("contract", contract), rs -> {
            periodCountByMonth.put(
                new YearMonthRecord(rs.getInt(1), rs.getInt(2)),
                rs.getLong(3)
            );
        });

        var rowsInsertedTotal = 0;
        for (Map.Entry<YearMonthRecord, Long> entry : periodCountByMonth.entrySet()) {
            val rowsInsertedForMonth = batchCopyFromStagingToCoverage(template, contract, entry.getKey());
            rowsInsertedTotal += rowsInsertedForMonth;

            val year = entry.getKey().getYear();
            val month = entry.getKey().getMonth();
            val rowCountForMonth = entry.getValue();
            val yearMonthToString = "%s-%s".formatted(year, month);
            if (rowsInsertedForMonth != rowCountForMonth) {
                audit.log(
                    COPY_FROM_STAGING,
                    SYNC_FAILED_FOR_CONTRACT,
                    contract,
                    "rowsInsertedForMonth does not match rowCountForMonth",
                    Map.of(
                        "rowsInsertedForMonth", rowsInsertedForMonth,
                        "rowCountForMonth", rowCountForMonth,
                        "period", yearMonthToString
                    )
                );

                log.error("rowsInsertedForMonth ({}) does not match rowCountForMonth({}) for contract {} and period {}",
                    rowsInsertedForMonth,
                    rowCountForMonth,
                    contract,
                    yearMonthToString
                );
                throw new RuntimeException("batchCopyFromStagingToCoverage failed: rowsInsertedForMonth != rowCountForMonth");
            }
        }

        return rowsInsertedTotal;
    }

    int batchCopyFromStagingToCoverage(NamedParameterJdbcTemplate template, String contract, YearMonthRecord yearMonthPeriod) {
        val year = yearMonthPeriod.getYear();
        val month = yearMonthPeriod.getMonth();

        val insertRowsByMonth = """
        WITH inserted_rows AS (
            INSERT INTO %s SELECT * FROM %s
            WHERE contract = :contract AND year = :year AND month = :month
            RETURNING *
        )
        SELECT count(*) FROM inserted_rows;
        """.formatted(COVERAGE_V3_TABLE_RECENT, COVERAGE_V3_STAGING_TABLE);

        val parameters = Map.of("contract", contract, "year", year, "month", month);
        return DataAccessUtils.intResult(template.queryForList(insertRowsByMonth, parameters, Integer.class));
    }

    int inArchiveTransaction(Supplier<Integer> work) {
        return Objects.requireNonNull(archiveTransaction.execute(status -> {
            new JdbcTemplate(dataSource).execute("SET LOCAL statement_timeout = 0");
            return work.get();
        }));
    }

    void rebuildHistorySummary(String contract) {
        executeTimedQuery(format("[V3] populateHistorySummaryForContract contract=%s", contract), () -> {
            populateHistorySummaryForContract(contract);
            return null;
        });
        executeTimedQuery(format("[V3] populateHistorySummaryCoveragePeriodsForContract contract=%s", contract), () -> {
            populateHistorySummaryCoveragePeriodsForContract(contract);
            return null;
        });
    }

    int moveToHistoricalInternal(final String contract) {
        val formattedQuery = format(HISTORICAL_SYNC_FOR_CONTRACT, contract);
        return executeQueryForContract(contract, formattedQuery);
    }

    int deleteMonthsOldCoverage(final String contract) {
        val formattedQuery = format(DELETE_OLD_MONTHS_SQL_FOR_CONTRACT, contract);
        return executeQueryForContract(contract, formattedQuery);
    }

    int deleteReplaceableFromCoverageAndGetRowsDeleted(String contract) {
        return executeQueryForContract(contract, DELETE_REPLACEABLE_RECORDS_FOR_CONTRACT_AND_GET_ROWS_DELETED);
    }

    int countUnreplaceableRowsForContract(String contract) {
        return executeQueryForContract(contract, COUNT_UNREPLACEABLE_ROWS_FOR_CONTRACT);
    }

    int countUnarchivedOldRowsForContract(String contract) {
        return executeQueryForContract(contract, COUNT_UNARCHIVED_OLD_ROWS_FOR_CONTRACT);
    }

    int deleteFromStagingAndGetRowsDeleted(String contract) {
        val formattedQuery = format(DELETE_RECORDS_FOR_CONTRACT_AND_GET_ROWS_DELETED, COVERAGE_V3_STAGING_TABLE);
        return executeQueryForContract(contract, formattedQuery);
    }

    int executeQueryForContract(final String contract, final String query) {
        val parameters = new MapSqlParameterSource().addValue("contract", contract);
        val template = new NamedParameterJdbcTemplate(this.dataSource);
        return DataAccessUtils.intResult(template.queryForList(query, parameters, Integer.class));
    }

    void populateHistorySummaryForContract(String contract) {
        val parameters = new MapSqlParameterSource().addValue("contract", contract);
        val template = new NamedParameterJdbcTemplate(dataSource);

        template.getJdbcTemplate().execute("SET LOCAL work_mem = '" + HISTORY_SUMMARY_WORK_MEM + "'");

        template.update(DELETE_HISTORY_SUMMARY_FOR_CONTRACT, parameters);
        int rowsInserted = template.update(INSERT_HISTORY_SUMMARY_FOR_CONTRACT, parameters);
        log.info("[V3] Inserted {} rows into coverage_v3_history_summary for contract {}", rowsInserted, contract);
    }

    boolean isTestContract(String contract) {
        return contract.toUpperCase(Locale.ROOT).startsWith("Z");
    }

    boolean contractHasJobInProgress(String contract) {
        return getContractsWithActiveV3Jobs().contains(contract);
    }

    boolean isContractAttested(String contract) {
        val parameters = new MapSqlParameterSource().addValue("contract", contract);
        val template = new NamedParameterJdbcTemplate(this.dataSource);
        Integer count = DataAccessUtils.intResult(template.queryForList(IS_CONTRACT_ATTESTED, parameters, Integer.class));
        return count != null && count > 0;
    }

    @Override
    public boolean idrImporterInProgress() {
        val idrImporterStatus = propertiesService.getProperty(V3_IDR_IMPORTER_STATUS, "");
        return V3_IDR_IMPORTER_STATUS_IN_PROGRESS.equals(idrImporterStatus);
    }

    @Override
    @Transactional
    @Trace(operationName = "ab2d.coverage.delete_inactive_contracts_v3")
    public int deleteInactiveContractsFromHistorySummary() {
        DatadogSpans.setTag("component", "coverage");
        val cutoff = CUT_OFF_DATE_FOR_INACTIVE_CONTRACT.get();
        val parameters = new MapSqlParameterSource().addValue("cutoff", cutoff);
        val template = new NamedParameterJdbcTemplate(this.dataSource);

        List<String> inactiveContracts = template.queryForList(GET_INACTIVE_CONTRACTS_IN_HISTORY_SUMMARY, parameters, String.class);
        log.info("[V3] Inactive contracts to be purged from history summary ({}): {}", inactiveContracts.size(), inactiveContracts);

        List<String> deletedContracts = template.queryForList(DELETE_INACTIVE_CONTRACTS_FROM_HISTORY_SUMMARY, parameters, String.class);
        log.info("[V3] Deleted {} rows from coverage_v3_history_summary for unattested contracts or contracts ended > 2 years ago", deletedContracts.size());
        DatadogSpans.setMetric("coverage.v3.inactive_contracts_deleted", deletedContracts.size());
        audit.log(CoverageV3AuditAction.DELETE_INACTIVE_CONTACTS, null, null, null, Map.of("deletedContracts", deletedContracts));
        return deletedContracts.size();
    }

    @Override
    public boolean isBfdCoverageSyncInProgress() {
        val template = new NamedParameterJdbcTemplate(this.dataSource);

        val coveragePeriodsInProgress = template.query(QUERY_BFD_COVERAGE_SYNC_IN_PROGRESS, (rs, rowNum) -> {
            val month = rs.getInt(1);
            val year = rs.getInt(2);
            val contract = rs.getString(3);
            return "%s-%s-%s".formatted(contract, year, month);
        });

        if (coveragePeriodsInProgress.isEmpty()) {
            return false;
        } else {
            coveragePeriodsInProgress.forEach(period -> log.info("[V3] Detected BFD coverage sync is in progress for {}", period));
            return true;
        }
    }

    void populateHistorySummaryCoveragePeriodsForContract(String contract) {
        val template = new JdbcTemplate(this.dataSource);
        // Note: Using String.format here because MessageFormat.format requires escaping all string literals
        val query = POPULATE_HISTORY_SUMMARY_COVERAGE_PERIODS_FOR_CONTRACT.formatted(contract, contract);
        template.execute(query);
    }

}

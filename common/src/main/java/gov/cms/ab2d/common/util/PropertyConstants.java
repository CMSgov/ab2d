package gov.cms.ab2d.common.util;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class PropertyConstants {

    private PropertyConstants() { }

    // Properties that are allowed to be modified. When adding a new one, add it to a constant, and the Set below
    public static final String PCP_CORE_POOL_SIZE = "pcp.core.pool.size";

    public static final String PCP_MAX_POOL_SIZE = "pcp.max.pool.size";

    public static final String PCP_SCALE_TO_MAX_TIME = "pcp.scaleToMax.time";

    public static final String MAINTENANCE_MODE = "maintenance.mode";

    // Accepted values: engaged, idle
    public static final String WORKER_ENGAGEMENT = "worker.engaged";

    // Control when automatic metadata loading is and isn't enabled
    public static final String COVERAGE_SEARCH_DISCOVERY = "coverage.update.discovery";
    public static final String COVERAGE_SEARCH_QUEUEING = "coverage.update.queueing";

    // How many hours a coverage search can run before it times out
    public static final String COVERAGE_SEARCH_STUCK_HOURS = "coverage.update.stuck.hours";

    // How many months in the past coverage searches of BFD need to be done for. All coverage
    // periods for all active contracts within COVERAGE_SEARCH_UPDATE_MONTHS will have coverage
    // searches queued to update them whenever the coverage period quartz job runs.
    public static final String COVERAGE_SEARCH_UPDATE_MONTHS = "coverage.update.months.past";

    // Force a coverage update to run even when not scheduled
    public static final String COVERAGE_SEARCH_OVERRIDE = "coverage.update.override";

    public static final String OPT_OUT_ON = "OptOutOn";

    public static final String V3_ON = "v3.on";

    public static final String V3_ALLOWLISTED_CONTRACTS = "v3.allowlisted.contracts";

    public static final String V3_ALLOWLIST_ENABLED = "v3.allowlist.enabled";

    public static final String V3_IDR_IMPORTER_STATUS = "v3.idr-importer.status";

    public static final String V3_SINCE_DATE_CHECK_ENABLED = "v3.since-date-check.enabled";

    public static final String V3_IDR_IMPORTER_STATUS_IN_PROGRESS = "import_in_progress";

    // When true, R4V3 EOB processing uses in-place mutation instead of copy-based construction
    public static final String EOB_V3_IN_PLACE = "eob.v3.inplace.enabled";

    public static final String BFD_METRICS_ENABLED = "bfd.metrics.enabled";

    public static final String V3_COVERAGE_PERIOD_CHECK_ENABLED = "v3.coverage-check.enabled";

    public static final String V3_AUDIT_LOGGING_ENABLED = "v3.audit-logging.enabled";

    // pause/resume feature flag
    public static final String PAUSE_RESUME_ENABLED = "pause-resume.enabled";

    // Beneficiaries per file
    public static final String PAUSE_RESUME_PARTITION_SIZE = "pause-resume.partition-size";

    // Beneficiaries per progress save
    public static final String PAUSE_RESUME_CHUNK_SIZE = "pause-resume.chunk-size";

    // Whether hard recovery attempts to repair partitions on resume or just restart them
    public static final String PAUSE_RESUME_COPY_FORWARD_ENABLED =
            "pause-resume.copy-forward-enabled";

    // newbe feature flag
    public static final String NEWBE_ENABLED = "newbe";

}

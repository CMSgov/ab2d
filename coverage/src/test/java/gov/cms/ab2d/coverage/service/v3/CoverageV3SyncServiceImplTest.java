package gov.cms.ab2d.coverage.service.v3;

import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.coverage.CoverageV3PostgresContainer;
import gov.cms.ab2d.coverage.model.YearMonthRecord;
import gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditLog;
import gov.cms.ab2d.coverage.service.v3.audit.CoverageV3AuditLogImpl;
import lombok.val;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.Lock;

import static gov.cms.ab2d.common.util.PropertyConstants.*;
import static gov.cms.ab2d.coverage.service.v3.CoverageV3SyncResult.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class CoverageV3SyncServiceImplTest {

	@Container
	private static final CoverageV3PostgresContainer container = new CoverageV3PostgresContainer();

	CoverageV3SyncServiceImpl service;
	CoverageV3AuditLog audit;

	@Mock
	PropertiesService propertiesService;

	@Mock
	CoverageV3LockWrapper lockWrapper;

	@Mock
	Lock lock;

	@Mock
	CoverageV3SyncMetrics metrics;

	@BeforeEach
	void setup() {

		audit = new CoverageV3AuditLogImpl(container.getDataSource(), propertiesService);

		service = new CoverageV3SyncServiceImpl(
			container.getDataSource(),
			new DataSourceTransactionManager(container.getDataSource()),
			lockWrapper,
			lockWrapper,
			audit,
			metrics,
			propertiesService
		) {
			@Override
			boolean isTestContract(String contract) {
				return false;
			}

			@Override
			boolean isContractAttested(String contract) {
				return true;
			}
		};

		val template = new JdbcTemplate(container.getDataSource());
		template.execute("truncate v3.coverage_v3_audit");
		template.execute("truncate ab2d.bene_coverage_period");
	}

	@Test
	void moveToHistorical_Z0001_testAuditLogs() {
		when(propertiesService.isToggleOn(V3_AUDIT_LOGGING_ENABLED, false)).thenReturn(true);
		service.moveToHistorical("Z0001", CoverageV3SyncSource.CRON_JOB);

		val rows = getAuditLogs();

		assertAuditLogEquals(rows.get(0),
		"""
		{action=COPY_TO_HISTORICAL, result=JOB_IN_PROGRESS_FOR_CONTRACT, contract=Z0001, log=, data={}}
		""");
	}

	@Test
	void moveToHistorical_Z0001_bfdSyncInProgress(CapturedOutput out) {
		assertNotEquals(BFD_COVERAGE_SYNC_IN_PROGRESS, service.moveToHistorical("Z0001", CoverageV3SyncSource.CRON_JOB));

		new JdbcTemplate(container.getDataSource()).execute(
		"""
		INSERT INTO ab2d.bene_coverage_period(month, year, status, contract_number)
		VALUES
			(8, 2026, 'IN_PROGRESS', 'Z0001');
		""");

		assertEquals(BFD_COVERAGE_SYNC_IN_PROGRESS, service.moveToHistorical("Z0001", CoverageV3SyncSource.CRON_JOB));

		assertTrue(out.getOut().contains("[V3] Detected BFD coverage sync is in progress for Z0001-2026-8"));
	}

	@Test
	void moveToHistorical_Z1234_testAuditLogs() {
		when(propertiesService.isToggleOn(V3_AUDIT_LOGGING_ENABLED, false)).thenReturn(true);
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);
		service.moveToHistorical("Z1234", CoverageV3SyncSource.CRON_JOB);

		val rows = getAuditLogs();

		assertAuditLogEquals(rows.get(0),
		"""
		{action=COPY_TO_HISTORICAL, result=, contract=Z1234, log=, data={"rowsMoved": 3}}
		""");

		assertAuditLogEquals(rows.get(1),
		"""
		{action=COPY_TO_HISTORICAL, result=, contract=Z1234, log=Populated history summary table, data={}}
		""");

		assertAuditLogEquals(rows.get(2),
		"""
		{action=COPY_TO_HISTORICAL, result=, contract=Z1234, log=Populated history summary coverage period table, data={}}
		""");

	}

	@Test
	void copyFromStagingTablesToRecent_Z9999_testAuditLogs() {
		when(propertiesService.isToggleOn(V3_AUDIT_LOGGING_ENABLED, false)).thenReturn(true);
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);
		service.copyFromStagingTablesToRecent("Z9999", CoverageV3SyncSource.CRON_JOB);

		val rows = new JdbcTemplate(container.getDataSource()).queryForList("SELECT * FROM v3.coverage_v3_audit");

		assertAuditLogEquals(rows.get(6),
		"""
		{action=COPY_FROM_STAGING, result=SYNC_SUCCESSFUL_FOR_CONTRACT, contract=Z9999, log=, data={"rowsInStagingDeleted": 4, "rowsInCoverageAfterCopy": 4}}
		""");
	}

	@Test
	void copyFromStagingTablesToRecent_Z9999_bfdSyncInProgress(CapturedOutput out) {
		assertNotEquals(BFD_COVERAGE_SYNC_IN_PROGRESS, service.copyFromStagingTablesToRecent("Z9999", CoverageV3SyncSource.CRON_JOB));

		new JdbcTemplate(container.getDataSource()).execute(
		"""
		INSERT INTO ab2d.bene_coverage_period(month, year, status, contract_number)
		VALUES
			(8, 2026, 'IN_PROGRESS', 'Z9999');
		""");

		assertEquals(BFD_COVERAGE_SYNC_IN_PROGRESS, service.copyFromStagingTablesToRecent("Z9999", CoverageV3SyncSource.CRON_JOB));
		assertTrue(out.getOut().contains("[V3] Detected BFD coverage sync is in progress for Z9999-2026-8"));
	}

	@Test
	void copyFromStagingTablesToRecent_TestContract() {
		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		) {
			@Override
			boolean isTestContract(String contract) {
				return true;
			}
		};

		assertEquals(NO_COVERAGE_FOUND_FOR_CONTRACT, service.copyFromStagingTablesToRecent("Z1234", CoverageV3SyncSource.CRON_JOB));
	}

	@Test
	void copyFromStagingTablesToRecent_ContractNotAttested() {
		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		) {
			@Override
			boolean isContractAttested(String contract) {
				return false;
			}
		};

		assertEquals(NO_COVERAGE_FOUND_FOR_CONTRACT, service.copyFromStagingTablesToRecent("Z1234", CoverageV3SyncSource.CRON_JOB));
	}

	@Test
	void copyFromStagingTablesToRecent_ImporterInProgress() {
		when(propertiesService.getProperty(V3_IDR_IMPORTER_STATUS, "")).thenReturn(V3_IDR_IMPORTER_STATUS_IN_PROGRESS);
		assertEquals(IDR_IMPORTER_IN_PROGRESS, service.copyFromStagingTablesToRecent("Z1234", CoverageV3SyncSource.CRON_JOB));
	}

	@Test
	void copyFromStagingTablesToRecent_SourceCronJob() {
		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		) {
			@Override
			boolean contractHasJobInProgress(String contract) {
				return true;
			}

			@Override
			boolean isTestContract(String contract) {
				return false;
			}

			@Override
			boolean isContractAttested(String contract) {
				return true;
			}
		};

		assertEquals(JOB_IN_PROGRESS_FOR_CONTRACT, service.copyFromStagingTablesToRecent("Z1234", CoverageV3SyncSource.CRON_JOB));
	}


	@Test
	void copyFromStagingTablesToRecent_SourceJobHandler() {
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);
		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		) {
			@Override
			boolean contractHasJobInProgress(String contract) {
				return true;
			}

			@Override
			boolean isTestContract(String contract) {
				return false;
			}

			@Override
			boolean isContractAttested(String contract) {
				return true;
			}
		};

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, service.copyFromStagingTablesToRecent("Z0000", CoverageV3SyncSource.JOB_HANDLER));
	}

	@Test
	void copyFromStagingTablesToRecent_UnableToAcquireLock(CapturedOutput out) {
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(false);
		assertEquals(UNABLE_TO_ACQUIRE_LOCK_FOR_CONTRACT, service.copyFromStagingTablesToRecent("Z0000", CoverageV3SyncSource.JOB_HANDLER));
		assertTrue(out.getOut().contains("[V3] Unable to acquire lock for contract Z0000"));
	}

	@Test
	void testGetContractsInCoverageStagingTable() {
		assertTrue(service.getContractsInCoverageStagingTable().contains("Z1234"));
		assertTrue(service.getContractsInCoverageStagingTable().contains("Z7777"));
	}

	@Test
	void testGetContractsInRecentCoverageTable() {
		assertTrue(service.getContractsInRecentCoverageTable().contains("Z1234"));
		assertTrue(service.getContractsInRecentCoverageTable().contains("Z9999"));
		assertTrue(service.getContractsInRecentCoverageTable().contains("Z7777"));
		assertTrue(service.getContractsInRecentCoverageTable().contains("Z0000"));
	}

	@Test
	void testIsContractAttested() {
		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		);

		assertTrue(service.isContractAttested("ATT1"));
		System.out.println();
	}

	@Test
	void testBatchCopy_SimulateSyncFailure(CapturedOutput out) {
		 new JdbcTemplate(container.getDataSource()).execute(
		"""
		INSERT INTO v3.coverage_v3_staging(patient_id, contract, "year", "month", current_mbi)
		VALUES
		    (100, 'Z5555', 2025, 12, 'M100'),
		    (100, 'Z5555', 2026, 1,  'M100'),
		    (100, 'Z5555', 2026, 2,  'M100'),
		    (100, 'Z5555', 2026, 3,  'M100'),
		    (200, 'Z5555', 2025, 12, 'M100'),
		    (200, 'Z5555', 2026, 1,  'M200'),
		    (200, 'Z5555', 2026, 2,  'M200'),
		    (200, 'Z5555', 2026, 3,  'M200')
		""");

		service = new CoverageV3SyncServiceImpl(
				container.getDataSource(),
				new DataSourceTransactionManager(container.getDataSource()),
				lockWrapper,
				lockWrapper,
				audit,
				metrics,
				propertiesService
		) {
			@Override
			boolean isTestContract(String contract) {
				return false;
			}

			@Override
			boolean isContractAttested(String contract) {
				return true;
			}

			@Override
			int batchCopyFromStagingToCoverage(NamedParameterJdbcTemplate template, String contract, YearMonthRecord yearMonthPeriod) {
				if (yearMonthPeriod.getMonth() == 2 && yearMonthPeriod.getYear() == 2026) {
					return 0;
				}
				return super.batchCopyFromStagingToCoverage(template, contract, yearMonthPeriod);
			}
		};

		when(propertiesService.isToggleOn(V3_AUDIT_LOGGING_ENABLED, false)).thenReturn(true);
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		service.copyFromStagingTablesToRecent("Z5555", CoverageV3SyncSource.CRON_JOB);

		assertTrue(out.getOut().contains("rowsInsertedForMonth (0) does not match rowCountForMonth(2) for contract Z5555 and period 2026-2"));

		assertAuditLogEquals(getAuditLogs().get(3),
		"""
		{action=COPY_FROM_STAGING, result=SYNC_FAILED_FOR_CONTRACT, contract=Z5555, log=rowsInsertedForMonth does not match rowCountForMonth, data={"period": "2026-2", "rowCountForMonth": 2, "rowsInsertedForMonth": 0}}
		""");

		assertTrue(out.getOut().contains("[V3] Failed to copy rows from staging to coverage for contract Z5555"));
		assertAuditLogEquals(getAuditLogs().get(4),
		"""
		{action=COPY_FROM_STAGING, result=SYNC_FAILED_FOR_CONTRACT, contract=Z5555, log=batchCopyFromStagingToCoverage failed: batchCopyFromStagingToCoverage failed: rowsInsertedForMonth != rowCountForMonth, data={"exception": "java.lang.RuntimeException"}}
		""");
	}

	@Test
	void copyFromStagingTablesToRecent_preservesMonthThatIsInNeitherStagingNorHistorical(CapturedOutput out) {
		insertCoverage("v3.coverage_v3", "Z6001", 601, 3, "M601");
		insertCoverage("v3.coverage_v3", "Z6001", 601, 2, "M601");
		insertCoverage("v3.coverage_v3", "Z6001", 601, 1, "M601");
		insertCoverage("v3.coverage_v3", "Z6001", 601, 0, "M601");

		insertCoverage("v3.coverage_v3_staging", "Z6001", 601, 2, "M601");
		insertCoverage("v3.coverage_v3_staging", "Z6001", 601, 1, "M601");
		insertCoverage("v3.coverage_v3_staging", "Z6001", 601, 0, "M601");

		when(propertiesService.isToggleOn(V3_AUDIT_LOGGING_ENABLED, false)).thenReturn(true);
		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		val result = service.copyFromStagingTablesToRecent("Z6001", CoverageV3SyncSource.CRON_JOB);

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, result);
		assertTrue(hasCoverageForMonth("v3.coverage_v3", "Z6001", 3),
			"coverage absent from both staging and historical must survive the staging copy");
		assertEquals(4, countCoverage("v3.coverage_v3", "Z6001"));

		assertTrue(out.getOut().contains("[V3] Preserving 1 rows for contract Z6001"));
		verify(metrics).recordPreservedRows(CoverageV3SyncSource.CRON_JOB, "Z6001", 1);

		assertAuditLogEquals(getAuditLogs().get(2),
		"""
		{action=COPY_FROM_STAGING, result=, contract=Z6001, log=Preserved unreplaceable coverage months, data={"rowsPreserved": 1}}
		""");
	}

	@Test
	void moveToHistorical_archivesMonthThatTheStagingCopyPreserved() {
		insertCoverage("v3.coverage_v3", "Z6002", 602, 3, "M602");
		insertCoverage("v3.coverage_v3", "Z6002", 602, 1, "M602");
		insertCoverage("v3.coverage_v3", "Z6002", 602, 0, "M602");

		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		val result = service.moveToHistorical("Z6002", CoverageV3SyncSource.CRON_JOB);

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, result);
		assertTrue(hasCoverageForMonth("v3.coverage_v3_historical", "Z6002", 3),
			"the preserved month must reach the historical table on the next pass");
		assertFalse(hasCoverageForMonth("v3.coverage_v3", "Z6002", 3));
		assertEquals(2, countCoverage("v3.coverage_v3", "Z6002"));
		verify(metrics).recordUnarchivedOldRows(CoverageV3SyncSource.CRON_JOB, "Z6002", 0);
	}

	@Test
	void copyFromStagingTablesToRecent_deletesArchivedMonthEvenWhenStagingNoLongerCarriesIt() {
		insertCoverage("v3.coverage_v3", "Z6003", 603, 3, "M603");
		insertCoverage("v3.coverage_v3_historical", "Z6003", 603, 3, "M603");
		insertCoverage("v3.coverage_v3", "Z6003", 603, 1, "M603");
		insertCoverage("v3.coverage_v3", "Z6003", 603, 0, "M603");

		insertCoverage("v3.coverage_v3_staging", "Z6003", 603, 1, "M603");
		insertCoverage("v3.coverage_v3_staging", "Z6003", 603, 0, "M603");

		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		val result = service.copyFromStagingTablesToRecent("Z6003", CoverageV3SyncSource.CRON_JOB);

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, result);
		assertFalse(hasCoverageForMonth("v3.coverage_v3", "Z6003", 3));
		assertEquals(2, countCoverage("v3.coverage_v3", "Z6003"));
		verify(metrics).recordPreservedRows(CoverageV3SyncSource.CRON_JOB, "Z6003", 0);
	}

	@Test
	void moveToHistorical_succeedsWhenMoreRowsAreDeletedThanMoved() {
		insertCoverage("v3.coverage_v3", "Z6004", 604, 3, "M604");             // not archived -> moved
		insertCoverage("v3.coverage_v3", "Z6004", 605, 4, "M605");             // archived -> deleted only
		insertCoverage("v3.coverage_v3_historical", "Z6004", 605, 4, "M605");

		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		val result = service.moveToHistorical("Z6004", CoverageV3SyncSource.CRON_JOB);

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, result);
		assertEquals(0, countCoverage("v3.coverage_v3", "Z6004"));
		verify(metrics).recordHistorical(CoverageV3SyncSource.CRON_JOB, "Z6004", SYNC_SUCCESSFUL_FOR_CONTRACT, 1, 2);
	}

	@Test
	void moveToHistorical_trimsAlreadyArchivedMonthsWhenNothingIsLeftToMove() {
		insertCoverage("v3.coverage_v3", "Z6006", 607, 3, "M607");
		insertCoverage("v3.coverage_v3_historical", "Z6006", 607, 3, "M607");

		when(lockWrapper.getCoverageLock(any())).thenReturn(lock);
		when(lock.tryLock()).thenReturn(true);

		val result = service.moveToHistorical("Z6006", CoverageV3SyncSource.CRON_JOB);

		assertEquals(SYNC_SUCCESSFUL_FOR_CONTRACT, result);
		assertEquals(0, countCoverage("v3.coverage_v3", "Z6006"));
		verify(metrics).recordHistorical(CoverageV3SyncSource.CRON_JOB, "Z6006", SYNC_SUCCESSFUL_FOR_CONTRACT, 0, 1);
	}

	void insertCoverage(String table, String contract, long patientId, int monthsAgo, String mbi) {
		new JdbcTemplate(container.getDataSource()).update(
		"""
		INSERT INTO %s(patient_id, contract, "year", "month", current_mbi)
		SELECT ?, ?, EXTRACT(YEAR FROM month_start)::int, EXTRACT(MONTH FROM month_start)::int, ?
		FROM (SELECT date_trunc('month', CURRENT_DATE) - make_interval(months => ?) AS month_start) months
		""".formatted(table), patientId, contract, mbi, monthsAgo);
	}

	int countCoverage(String table, String contract) {
		val count = new JdbcTemplate(container.getDataSource()).queryForObject(
			"SELECT count(*) FROM %s WHERE contract = ?".formatted(table), Integer.class, contract);
		return count == null ? 0 : count;
	}

	boolean hasCoverageForMonth(String table, String contract, int monthsAgo) {
		val count = new JdbcTemplate(container.getDataSource()).queryForObject(
		"""
		SELECT count(*) FROM %s
		WHERE contract = ?
		  AND make_date("year", "month", 1)
			  = (date_trunc('month', CURRENT_DATE) - make_interval(months => ?))::date
		""".formatted(table), Integer.class, contract, monthsAgo);
		return count != null && count > 0;
	}

	void assertAuditLogEquals(Map<String, Object> result, String string) {
		// remove id and timestamp to simplify comparisons
		result.remove("timestamp");
		result.remove("id");
		string = string.trim();
		assertEquals(result.toString().trim(), string.trim());
	}

	List<Map<String, Object>>  getAuditLogs() {
		return new JdbcTemplate(container.getDataSource()).queryForList("SELECT * FROM v3.coverage_v3_audit");
	}

}

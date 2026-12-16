package gov.cms.ab2d.worker.processor;

import gov.cms.ab2d.bfd.client.BFDClient;
import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.common.service.ContractServiceStub;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.contracts.model.Contract;
import gov.cms.ab2d.common.model.PdpClient;
import gov.cms.ab2d.common.repository.PdpClientRepository;
import gov.cms.ab2d.common.util.AB2DLocalstackContainer;
import gov.cms.ab2d.common.util.AB2DPostgresqlContainer;
import gov.cms.ab2d.common.util.DataSetup;
import gov.cms.ab2d.coverage.model.ContractForCoverageDTO;
import gov.cms.ab2d.coverage.model.CoveragePagingRequest;
import gov.cms.ab2d.coverage.model.CoveragePagingResult;
import gov.cms.ab2d.coverage.model.CoverageSummary;
import gov.cms.ab2d.coverage.service.v3.CoverageV3Service;
import gov.cms.ab2d.eventclient.clients.SQSEventClient;
import gov.cms.ab2d.eventclient.events.ContractSearchEvent;
import gov.cms.ab2d.eventclient.events.ErrorEvent;
import gov.cms.ab2d.eventclient.events.FileEvent;
import gov.cms.ab2d.eventclient.events.JobStatusChangeEvent;
import gov.cms.ab2d.eventclient.events.LoggableEvent;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.job.model.JobOutput;
import gov.cms.ab2d.job.model.JobStatus;
import gov.cms.ab2d.job.repository.JobOutputRepository;
import gov.cms.ab2d.job.repository.JobRepository;
import gov.cms.ab2d.job.service.JobCleanup;
import gov.cms.ab2d.worker.config.ContractToContractCoverageMapping;
import gov.cms.ab2d.worker.config.RoundRobinBlockingQueue;
import gov.cms.ab2d.worker.config.SearchConfig;
import gov.cms.ab2d.worker.processor.newbe.NewbeJobProcessor;
import gov.cms.ab2d.worker.processor.coverage.CoverageDriver;
import gov.cms.ab2d.worker.service.ContractWorkerClient;
import gov.cms.ab2d.worker.service.FileService;
import gov.cms.ab2d.worker.service.JobChannelService;
import gov.cms.ab2d.worker.util.HealthCheck;
import java.io.File;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;
import org.hl7.fhir.dstu3.model.ExplanationOfBenefit;
import org.hl7.fhir.instance.model.api.IBaseBundle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.integration.test.context.SpringIntegrationTest;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;


import javax.sql.DataSource;

import static gov.cms.ab2d.common.util.Constants.FHIR_NDJSON_CONTENT_TYPE;
import static gov.cms.ab2d.eventclient.events.ErrorEvent.ErrorType.TOO_MANY_SEARCH_ERRORS;
import static gov.cms.ab2d.fhir.FhirVersion.STU3;
import static gov.cms.ab2d.worker.TestUtil.getOpenRange;
import static gov.cms.ab2d.worker.processor.BundleUtils.createIdentifierWithoutMbi;
import static java.lang.Boolean.TRUE;
import static java.util.stream.Collectors.toList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@Testcontainers
@SpringIntegrationTest(noAutoStartup = {"inboundChannelAdapter", "*Source*"})
class JobProcessorIntegrationTest extends JobCleanup {

    private static final String CONTRACT_NAME = "CONTRACT_0000";
    private static final String CONTRACT_NUMBER = "CONTRACT_0000";
    private static final String JOB_UUID = "S0000";
    public static final String COMPLETED_PERCENT = "100%";
    public static final String FINISHED_DIR = "finished";
    public static final String STREAMING_DIR = "streaming";
    public static final int NUMBER_PATIENT_REQUESTS_PER_THREAD = 5;
    public static final int MULTIPLIER = 2;

    private JobProcessor cut;       // class under test

    @Autowired
    private FileService fileService;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobChannelService jobChannelService;

    @Autowired
    private JobProgressService jobProgressService;

    @Autowired
    private JobProgressUpdateService jobProgressUpdateService;

    @Autowired
    private PdpClientRepository pdpClientRepository;

    @Autowired
    private ContractServiceStub contractServiceStub;

    @Autowired
    private ContractWorkerClient contractWorkerClient;

    @Autowired
    private JobOutputRepository jobOutputRepository;

    @Autowired
    private RoundRobinBlockingQueue<PatientClaimsRequest> eobClaimRequestsQueue;

    @Autowired
    private HealthCheck healthCheck;

    @Autowired
    private DataSetup dataSetup;

    @Mock
    private SQSEventClient sqsEventClient;

    @Autowired
    private ContractToContractCoverageMapping mapping;

    @Mock
    private CoverageDriver mockCoverageDriver;

    @Mock
    private BFDClient mockBfdClient;

    @Mock
    CoverageV3Service coverageV3Service;

    @Mock
    DataSource dataSource;

    @Autowired
    private PropertiesService propertiesService;

    @TempDir
    File tmpEfsMountDir;

    @Captor
    private ArgumentCaptor<LoggableEvent> captor;

    private Job job;

    @Container
    private static final PostgreSQLContainer postgreSQLContainer = new AB2DPostgresqlContainer();

    @Container
    private static final AB2DLocalstackContainer localstackContainer = new AB2DLocalstackContainer();

    @DynamicPropertySource
    static void sqsProps(DynamicPropertyRegistry registry) {
        registry.add("AWS_SQS_URL", localstackContainer::getSqsEndpoint);
    }

    private static final ExplanationOfBenefit EOB = (ExplanationOfBenefit) EobTestDataUtil.createEOB();

    private Contract contract;
    private ContractForCoverageDTO contractForCoverageDTO;
    private RuntimeException fail;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        PdpClient pdpClient = createClient();

        contract = createContract();
        contractForCoverageDTO = mapping.map(contract);
        fail = new RuntimeException("TEST EXCEPTION");

        job = createJob(pdpClient);
        job.setContractNumber(contract.getContractNumber());
        job.setStatus(JobStatus.IN_PROGRESS);
        jobRepository.saveAndFlush(job);

        when(mockBfdClient.requestEOBFromServer(eq(STU3), anyLong(), anyString())).thenAnswer((args) -> {
            ExplanationOfBenefit copy = EOB.copy();
            copy.getPatient().setReference("Patient/" + args.getArgument(1));
            return EobTestDataUtil.createBundle(copy);
        });
        when(mockBfdClient.requestEOBFromServer(eq(STU3), anyLong(), any(), any(), any(), anyString())).thenAnswer(args -> {
            ExplanationOfBenefit copy = EOB.copy();
            copy.getPatient().setReference("Patient/" + args.getArgument(1));
            return EobTestDataUtil.createBundle(copy);
        });

        when(mockCoverageDriver.numberOfBeneficiariesToProcess(any(Job.class), any(ContractDTO.class))).thenReturn(100);

        when(mockCoverageDriver.pageCoverage(any(CoveragePagingRequest.class))).thenReturn(
                new CoveragePagingResult(loadFauxMetadata(contractForCoverageDTO, 99), null));

        SearchConfig searchConfig = new SearchConfig(tmpEfsMountDir.getAbsolutePath(),
                STREAMING_DIR, FINISHED_DIR, 0, 0, MULTIPLIER, NUMBER_PATIENT_REQUESTS_PER_THREAD);

        PatientClaimsProcessor patientClaimsProcessor = new PatientClaimsProcessorImpl(mockBfdClient, sqsEventClient, searchConfig, propertiesService, dataSource);
        ReflectionTestUtils.setField(patientClaimsProcessor, "earliestDataDate", "01/01/1900");

        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.initialize();

        ContractProcessor contractProcessor = new ContractProcessorImpl(
                contractWorkerClient,
                jobRepository,
                mockCoverageDriver,
                patientClaimsProcessor,
                sqsEventClient,
                eobClaimRequestsQueue,
                jobChannelService,
                jobProgressService,
                mapping,
                pool,
                searchConfig);

        cut = new JobProcessorImpl(
                fileService,
                jobChannelService,
                jobProgressService,
                jobProgressUpdateService,
                jobRepository,
                jobOutputRepository,
                contractProcessor,
                sqsEventClient,
                coverageV3Service,
                mock(NewbeJobProcessor.class)
        );

        ReflectionTestUtils.setField(cut, "efsMount", tmpEfsMountDir.toString());
        ReflectionTestUtils.setField(cut, "failureThreshold", 10);
    }

    @AfterEach
    void cleanup() {
        jobCleanup();
        dataSetup.cleanup();
        pdpClientRepository.deleteAll();
    }

    @Test
    @DisplayName("When a job is in submitted status, it can be processed")
    void processJob() {
        var processedJob = cut.process(job.getJobUuid());

        verify(sqsEventClient, times(1)).logAndAlert(captor.capture(), any());
        List<LoggableEvent> jobStatusChange = captor.getAllValues();

        assertEquals(1, jobStatusChange.size());
        JobStatusChangeEvent jobEvent = (JobStatusChangeEvent) jobStatusChange.get(0);
        assertEquals(JobStatus.SUCCESSFUL.name(), jobEvent.getNewStatus());
        assertEquals(JobStatus.IN_PROGRESS.name(), jobEvent.getOldStatus());

        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());
        assertEquals(COMPLETED_PERCENT, processedJob.getStatusMessage());
        assertNotNull(processedJob.getExpiresAt());
        assertNotNull(processedJob.getCompletedAt());
    }

    @Test
    @DisplayName("When a job has no service-date, the service-date lower bound defaults to the contract attestation date")
    void whenNoServiceDate_thenServiceDateDefaultsToAttestationDate() {
        // Job created in setUp has no service-date. The worker resolves the contract through ContractWorkerClient,
        // so the attestation date used for the default service-date lower bound is whatever that client returns.
        OffsetDateTime attestedOn = contractWorkerClient.getContractByContractNumber(contract.getContractNumber()).getAttestedOn();
        String expectedServiceDate = "ge" + attestedOn.toLocalDate().format(DateTimeFormatter.ISO_LOCAL_DATE);

        var processedJob = cut.process(job.getJobUuid());
        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());

        ArgumentCaptor<List<String>> serviceDatesCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockBfdClient, atLeastOnce()).requestEOBFromServer(eq(STU3), anyLong(), any(), any(),
                serviceDatesCaptor.capture(), anyString());

        Set<List<String>> distinctServiceDates = new HashSet<>(serviceDatesCaptor.getAllValues());
        assertEquals(Set.of(List.of(expectedServiceDate)), distinctServiceDates,
                "Expected every BFD request to default service-date to the inclusive attestation date " + expectedServiceDate);
    }

    @Test
    @DisplayName("When a job has an explicit service-date, it is passed to BFD unmodified")
    void whenServiceDateProvided_thenServiceDateUsedUnmodified() {
        List<String> providedServiceDates = List.of("gt2021-06-01", "le2021-12-31");
        job.setServiceDates(providedServiceDates);
        jobRepository.saveAndFlush(job);

        var processedJob = cut.process(job.getJobUuid());
        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());

        ArgumentCaptor<List<String>> serviceDatesCaptor = ArgumentCaptor.forClass(List.class);
        verify(mockBfdClient, atLeastOnce()).requestEOBFromServer(eq(STU3), anyLong(), any(), any(),
                serviceDatesCaptor.capture(), anyString());

        assertTrue(serviceDatesCaptor.getAllValues().stream()
                        .allMatch(serviceDates -> providedServiceDates.equals(serviceDates)),
                "Expected every BFD request to use the provided service-date filter unmodified");
    }

    @Test
    @DisplayName("When a job has no benes, still generate a contract search event")
    void whenJobHasNoBenes_stillGenerateContractSearchEvent() {
        var processedJob = cut.process(job.getJobUuid());

        final List<JobOutput> jobOutputs = processedJob.getJobOutputs();
        assertFalse(jobOutputs.isEmpty());

        verify(sqsEventClient, times(1)).logAndAlert(captor.capture(), any());
        List<LoggableEvent> events = captor.getAllValues();
        assertNotSame(events.get(0).getClass(), ContractSearchEvent.class);
    }

    @Test
    @DisplayName("When a job is in submitted by the parent client, it process the contracts for the children")
    void whenJobSubmittedByParentClient_ProcessAllContractsForChildrenSponsors() {
        var processedJob = cut.process(job.getJobUuid());

        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());
        assertEquals(COMPLETED_PERCENT, processedJob.getStatusMessage());
        assertNotNull(processedJob.getExpiresAt());
        assertNotNull(processedJob.getCompletedAt());

        final List<JobOutput> jobOutputs = processedJob.getJobOutputs();
        assertFalse(jobOutputs.isEmpty());

        // Always generate a contract search event
        verify(sqsEventClient, times(1)).logAndAlert(captor.capture(), any());
        List<LoggableEvent> events = captor.getAllValues();
        assertNotSame(events.get(0).getClass(), ContractSearchEvent.class);
    }

    @Test
    @DisplayName("When bene has no eobs then do not count bene toward statistic")
    void when_beneHasNoEobs_notCounted() {
        reset(mockBfdClient);
        OngoingStubbing<IBaseBundle> stubbing = when(mockBfdClient.requestEOBFromServer(eq(STU3), anyLong(), any(), any(), any(), anyString()));
        stubbing = andThenAnswerEobs(stubbing, 0, 95);
        stubbing.thenReturn(BundleUtils.createBundle())
                .thenReturn(BundleUtils.createBundle())
                .thenReturn(BundleUtils.createBundle())
                .thenReturn(BundleUtils.createBundle())
                .thenReturn(BundleUtils.createBundle());

        var processedJob = cut.process(job.getJobUuid());

        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());
        assertEquals(COMPLETED_PERCENT, processedJob.getStatusMessage());
        assertNotNull(processedJob.getExpiresAt());
        assertNotNull(processedJob.getCompletedAt());

        verify(sqsEventClient, atLeastOnce()).sendLogs(captor.capture());
        List<LoggableEvent> beneSearchEvents = captor.getAllValues().stream().filter(e->e.getClass() == ContractSearchEvent.class).toList();

        assertEquals(1, beneSearchEvents.size());
        ContractSearchEvent event = (ContractSearchEvent) beneSearchEvents.get(0);
        assertEquals(JOB_UUID, event.getJobId());
        assertEquals(100, event.getBenesExpected());
        assertEquals(100, event.getBenesSearched());
        assertEquals(CONTRACT_NAME, event.getContractNumber());
        assertEquals(95, event.getBenesWithEobs());

        final List<JobOutput> jobOutputs = processedJob.getJobOutputs();
        assertFalse(jobOutputs.isEmpty());
    }

    @Test
    @DisplayName("When the error count is below threshold, job does not fail")
    void when_errorCount_is_below_threshold_do_not_fail_job() {
        reset(mockBfdClient);
        OngoingStubbing<IBaseBundle> stubbing = when(mockBfdClient.requestEOBFromServer(eq(STU3), anyLong(), any(), any(), any(), anyString()));
        stubbing = andThenAnswerEobs(stubbing, 0, 95);
        stubbing.thenThrow(fail, fail, fail, fail, fail);

        var processedJob = cut.process(job.getJobUuid());

        assertEquals(JobStatus.SUCCESSFUL, processedJob.getStatus());
        assertEquals(COMPLETED_PERCENT, processedJob.getStatusMessage());
        assertNotNull(processedJob.getExpiresAt());
        assertNotNull(processedJob.getCompletedAt());

        verify(sqsEventClient, atLeastOnce()).sendLogs(captor.capture());
        List<LoggableEvent> beneSearchEvents = captor.getAllValues().stream().filter(e->e.getClass() == ContractSearchEvent.class).toList();
        assertEquals(1, beneSearchEvents.size());
        ContractSearchEvent event = (ContractSearchEvent) beneSearchEvents.get(0);
        assertEquals(JOB_UUID, event.getJobId());
        assertEquals(100, event.getBenesExpected());
        assertEquals(100, event.getBenesSearched());
        assertEquals(CONTRACT_NAME, event.getContractNumber());
        assertEquals(95, event.getBenesWithEobs());

        final List<JobOutput> jobOutputs = processedJob.getJobOutputs();
        assertFalse(jobOutputs.isEmpty());
    }

    @Test
    void testHealth() {
        assertTrue(healthCheck.healthy());
    }

    @Test
    @DisplayName("When the error count is greater than or equal to threshold, job should fail")
    void when_errorCount_is_not_below_threshold_fail_job() {

        reset(mockCoverageDriver);
        when(mockCoverageDriver.numberOfBeneficiariesToProcess(any(Job.class), any(ContractDTO.class))).thenReturn(40);
        andThenAnswerPatients(mockCoverageDriver, contractForCoverageDTO, 10, 40);

        OngoingStubbing<IBaseBundle> stubbing = when(mockBfdClient.requestEOBFromServer(eq(STU3), anyLong(), any(), any(), any(), anyString()));
        stubbing = andThenAnswerEobs(stubbing, 0, 20);
        stubbing = stubbing.thenThrow(fail, fail, fail, fail, fail, fail, fail, fail, fail, fail);
        andThenAnswerEobs(stubbing, 30, 10);

        var processedJob = cut.process(job.getJobUuid());

        verify(sqsEventClient, atLeastOnce()).sendLogs(captor.capture());
        List<LoggableEvent> events = captor.getAllValues();
        List<LoggableEvent> errorEvents = events.stream().filter(e->e.getClass() == ErrorEvent.class).toList();

        List<LoggableEvent> contractSearchEvents = captor.getAllValues().stream().filter(e->e.getClass() == ContractSearchEvent.class).toList();

        assertEquals(1, errorEvents.size());
        ErrorEvent errorEvent = (ErrorEvent) errorEvents.get(0);
        assertEquals(TOO_MANY_SEARCH_ERRORS, errorEvent.getErrorType());

        verify(sqsEventClient, atLeastOnce()).logAndAlert(captor.capture(), any());
        events = captor.getAllValues();

        List<LoggableEvent> jobEvents = events.stream().filter(e->e.getClass() == JobStatusChangeEvent.class).toList();
        assertEquals(1, jobEvents.size());
        JobStatusChangeEvent jobEvent = (JobStatusChangeEvent) jobEvents.get(0);
        assertEquals("IN_PROGRESS", jobEvent.getOldStatus());
        assertEquals("FAILED", jobEvent.getNewStatus());

        List<LoggableEvent> fileEvents = events.stream().filter(e->e.getClass() == FileEvent.class).toList();
        // Since the max size of the file is not set here (so it's 0), every second write creates a new file since
        // the file is no longer empty after the first write. This means, there were 20 files created so 40 events
        assertEquals(0, fileEvents.size() % 2);
        assertEquals(fileEvents.size() / 2, fileEvents.stream().filter(e -> ((FileEvent) e).getStatus() == FileEvent.FileStatus.OPEN).count());
        assertEquals(fileEvents.size() / 2, fileEvents.stream().filter(e -> ((FileEvent) e).getStatus() == FileEvent.FileStatus.CLOSE).count());
        assertEquals(fileEvents.size() / 2, fileEvents.stream().filter(e -> ((FileEvent) e).getFileHash().length() > 0).count());

        // Even though a job has failed, expect an event to be generated with the progress

        assertEquals(JobStatus.FAILED, processedJob.getStatus());
        assertEquals("Too many patient records in the job had failures", processedJob.getStatusMessage());
        assertNull(processedJob.getExpiresAt());
        assertNotNull(processedJob.getCompletedAt());

        assertEquals(1, contractSearchEvents.size());
    }

    private PdpClient createClient() {
        PdpClient pdpClient = new PdpClient();
        pdpClient.setClientId("Harry_Potter");
        pdpClient.setOrganization("Harry_Potter");
        pdpClient.setEnabled(TRUE);
        pdpClient =  pdpClientRepository.saveAndFlush(pdpClient);
        dataSetup.queueForCleanup(pdpClient);
        return pdpClient;
    }

    private Contract createContract() {
        Contract newContract = new Contract();
        newContract.setContractName(CONTRACT_NAME);
        newContract.setContractNumber(CONTRACT_NUMBER);
        newContract.setAttestedOn(OffsetDateTime.now().minusDays(10));

        contractServiceStub.updateContract(newContract);
        dataSetup.queueForCleanup(newContract);
        return newContract;
    }

    private Job createJob(PdpClient pdpClient) {
        Job newJob = new Job();
        newJob.setJobUuid(JOB_UUID);
        newJob.setStatus(JobStatus.SUBMITTED);
        newJob.setStatusMessage("0%");
        newJob.setOrganization(pdpClient.getOrganization());
        newJob.setOutputFormat(FHIR_NDJSON_CONTENT_TYPE);
        newJob.setCreatedAt(OffsetDateTime.now());
        newJob.setFhirVersion(STU3);
        newJob.setContractNumber(contract.getContractNumber());

        newJob = jobRepository.saveAndFlush(newJob);
        addJobForCleanup(newJob);
        return newJob;
    }

    private static List<CoverageSummary> loadFauxMetadata(ContractForCoverageDTO contract, int rowsToRetrieve) {

        List<Long> patientIdRows = LongStream.range(0, rowsToRetrieve).boxed().collect(toList());

        // Add the one id that actually has an eob mapped to it
        patientIdRows.add(-199900000022040L);

        return patientIdRows.stream().map(patientId -> new CoverageSummary(
                createIdentifierWithoutMbi(patientId),
                contract, List.of(getOpenRange())
        )).toList();
    }

    private static OngoingStubbing<IBaseBundle> andThenAnswerEobs(OngoingStubbing<IBaseBundle> stubbing, int startId, int number) {

        for (int id = startId; id < startId + number; id++) {
            stubbing = stubbing.thenAnswer((args) -> {
                ExplanationOfBenefit copy = EOB.copy();
                copy.getPatient().setReference("Patient/" + args.getArgument(1));
                return EobTestDataUtil.createBundle(copy);
            });
        }

        return stubbing;
    }

    private static OngoingStubbing<CoveragePagingResult> andThenAnswerPatients(CoverageDriver coverageDriver, ContractForCoverageDTO contract, int pageSize, int total) {

        OngoingStubbing<CoveragePagingResult> stubbing = when(coverageDriver.pageCoverage(any(CoveragePagingRequest.class)));

        List<CoverageSummary> fauxBeneficiaries = loadFauxMetadata(contract, total);
        for (int id = 0; id <= total - pageSize; id += pageSize) {
            stubbing = stubbing.thenReturn(new CoveragePagingResult(
                    fauxBeneficiaries.subList(id, id + pageSize),
                    new CoveragePagingRequest(pageSize, (long) id + pageSize, contract, OffsetDateTime.now())
            ));
        }

        return stubbing.thenReturn(new CoveragePagingResult(fauxBeneficiaries.subList(total - pageSize, total), null));
    }
}

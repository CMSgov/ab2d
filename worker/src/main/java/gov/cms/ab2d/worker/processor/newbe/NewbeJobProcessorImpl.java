package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.fhir.FhirVersion;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.worker.service.ContractWorkerClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import static gov.cms.ab2d.common.util.PropertyConstants.NEWBE_ENABLED;

@Slf4j
@Service
@ConditionalOnProperty(prefix = "ab2d.newbe", name = "enabled", havingValue = "true")
public class NewbeJobProcessorImpl implements NewbeJobProcessor {

    private final ContractWorkerClient contractWorkerClient;
    private final PatientIdsFileWriter patientIdsFileWriter;
    private final PropertiesService propertiesService;

    public NewbeJobProcessorImpl(ContractWorkerClient contractWorkerClient,
                                 PatientIdsFileWriter patientIdsFileWriter,
                                 PropertiesService propertiesService) {
        this.contractWorkerClient = contractWorkerClient;
        this.patientIdsFileWriter = patientIdsFileWriter;
        this.propertiesService = propertiesService;
    }

    @Override
    public boolean isEnabled() {
        return propertiesService.isToggleOn(NEWBE_ENABLED, false) && patientIdsFileWriter.isConfigured();
    }

    @Override
    public void prepareBeneficiaryList(Job job) {
        if (job.getFhirVersion() != FhirVersion.R4V3) {
            throw new IllegalArgumentException("Job " + job.getJobUuid() + " is not a V3 job");
        }
        String contractNumber = job.getContractNumber();
        ContractDTO contract = contractWorkerClient.getContractByContractNumber(contractNumber);
        if (contract == null) {
            throw new IllegalArgumentException("Contract " + contractNumber + " was not found");
        }

        patientIdsFileWriter.write(job, contract);
    }

    @Override
    public void submitSharedExport(Job job) {
        log.info("[NEWBE] submit $shared-export for job {} is not implemented yet", job.getJobUuid());
    }

    @Override
    public void checkJobStatus(Job job) {
        log.info("[NEWBE] check job status for job {} is not implemented yet", job.getJobUuid());
    }

    @Override
    public void updateJobRecords(Job job) {
        log.info("[NEWBE] update job records for job {} is not implemented yet", job.getJobUuid());
    }
}

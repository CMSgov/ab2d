package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.fhir.FhirVersion;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.worker.service.ContractWorkerClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import static gov.cms.ab2d.common.util.PropertyConstants.NEWBE_ENABLED;

@Slf4j
@Service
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
    public PatientIdsFile uploadBeneficiaryList(Job job) {
        if (job.getFhirVersion() != FhirVersion.R4V3) {
            throw new IllegalArgumentException("Job " + job.getJobUuid() + " is not a V3 job");
        }
        String contractNumber = job.getContractNumber();
        ContractDTO contract = contractWorkerClient.getContractByContractNumber(contractNumber);
        if (contract == null) {
            throw new IllegalArgumentException("Contract " + contractNumber + " was not found");
        }

        PatientIdsFile file = patientIdsFileWriter.write(job, contract);
        log.info("[NEWBE] job {} beneficiary list: {} patient IDs at {}", job.getJobUuid(), file.count(), file.uri());
        return file;
    }
}

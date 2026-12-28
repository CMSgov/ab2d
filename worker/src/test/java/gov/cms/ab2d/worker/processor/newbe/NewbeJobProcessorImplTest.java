package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.common.properties.PropertiesService;
import gov.cms.ab2d.contracts.model.Contract;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.fhir.FhirVersion;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.worker.service.ContractWorkerClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.OffsetDateTime;

import static gov.cms.ab2d.common.util.PropertyConstants.NEWBE_ENABLED;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NewbeJobProcessorImplTest {

    private static final String CONTRACT = "Z0001";

    @Mock
    private ContractWorkerClient contractWorkerClient;
    @Mock
    private PatientIdsFileWriter patientIdsFileWriter;
    @Mock
    private PropertiesService propertiesService;

    private NewbeJobProcessorImpl processor;
    private Job job;

    @BeforeEach
    void setUp() {
        processor = new NewbeJobProcessorImpl(contractWorkerClient, patientIdsFileWriter, propertiesService);
        job = new Job();
        job.setJobUuid("11111111-2222-3333-4444-555555555555");
        job.setContractNumber(CONTRACT);
        job.setFhirVersion(FhirVersion.R4V3);
    }

    @Test
    void whenFlagOnAndBucketConfigured_thenEnabled() {
        when(propertiesService.isToggleOn(NEWBE_ENABLED, false)).thenReturn(true);
        when(patientIdsFileWriter.isConfigured()).thenReturn(true);
        assertTrue(processor.isEnabled());

        when(patientIdsFileWriter.isConfigured()).thenReturn(false);
        assertFalse(processor.isEnabled());

        when(propertiesService.isToggleOn(NEWBE_ENABLED, false)).thenReturn(false);
        assertFalse(processor.isEnabled());
    }

    @Test
    void whenV3Job_thenListIsWritten() {
        ContractDTO contract = new ContractDTO(1L, CONTRACT, CONTRACT, OffsetDateTime.now().minusYears(1),
                Contract.ContractType.NORMAL, 0, 0);
        when(contractWorkerClient.getContractByContractNumber(CONTRACT)).thenReturn(contract);

        processor.prepareBeneficiaryList(job);

        verify(patientIdsFileWriter).write(job, contract);
    }

    @Test
    void whenNotV3Job_thenNothingIsWritten() {
        job.setFhirVersion(FhirVersion.R4);

        assertThrows(IllegalArgumentException.class, () -> processor.prepareBeneficiaryList(job));
        verify(patientIdsFileWriter, never()).write(any(), any());
    }

    @Test
    void whenContractMissing_thenNothingIsWritten() {
        when(contractWorkerClient.getContractByContractNumber(CONTRACT)).thenReturn(null);

        assertThrows(IllegalArgumentException.class, () -> processor.prepareBeneficiaryList(job));
        verify(patientIdsFileWriter, never()).write(any(), any());
    }
}

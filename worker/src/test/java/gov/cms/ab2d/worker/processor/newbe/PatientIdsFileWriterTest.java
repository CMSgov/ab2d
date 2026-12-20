package gov.cms.ab2d.worker.processor.newbe;

import gov.cms.ab2d.contracts.model.Contract;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.coverage.model.ContractForCoverageDTO;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.worker.config.ContractToContractCoverageMapping;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.function.LongConsumer;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PatientIdsFileWriterTest {

    private static final String BUCKET = "shared-export-bucket";
    private static final String JOB_UUID = "11111111-2222-3333-4444-555555555555";

    @Mock
    private ShareablePatientIdsQuery shareablePatientIds;
    @Mock
    private ContractToContractCoverageMapping mapping;
    @Mock
    private S3Client s3;

    private PatientIdsFileWriter writer;
    private Job job;
    private ContractDTO contract;

    @BeforeEach
    void setUp() {
        writer = new PatientIdsFileWriter(shareablePatientIds, mapping, s3, BUCKET, "ab2d");
        job = new Job();
        job.setJobUuid(JOB_UUID);
        job.setCreatedAt(OffsetDateTime.now());
        contract = new ContractDTO(1L, "Z0001", "Z0001", OffsetDateTime.now().minusYears(1),
                Contract.ContractType.NORMAL, 0, 0);
    }

    @Test
    void whenBucketIsBlank_thenNotConfigured() {
        assertTrue(writer.isConfigured());
        assertFalse(new PatientIdsFileWriter(shareablePatientIds, mapping, s3, "", "ab2d").isConfigured());
    }

    @Test
    void whenIdsAreStreamed_thenGzippedFileIsUploaded() throws IOException {
        stubUploadStart();
        when(shareablePatientIds.stream(any(), any())).thenAnswer(invocation -> {
            LongConsumer consumer = invocation.getArgument(1);
            consumer.accept(100L);
            consumer.accept(200L);
            return 2L;
        });
        when(s3.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("etag").build());

        assertEquals(2, writer.write(job, contract));

        ArgumentCaptor<CreateMultipartUploadRequest> create = ArgumentCaptor.forClass(CreateMultipartUploadRequest.class);
        verify(s3).createMultipartUpload(create.capture());
        assertEquals("ab2d/" + JOB_UUID + "/ids.csv.gz", create.getValue().key());

        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3).uploadPart(any(UploadPartRequest.class), body.capture());
        assertEquals("100\n200\n", gunzip(body.getValue()));
        verify(s3).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    }

    @Test
    void whenQueryFails_thenUploadIsAborted() {
        stubUploadStart();
        when(shareablePatientIds.stream(any(), any())).thenThrow(new IllegalArgumentException("missing coverage"));

        PatientIdsFileWriter.PatientIdsFileException e =
                assertThrows(PatientIdsFileWriter.PatientIdsFileException.class, () -> writer.write(job, contract));
        assertTrue(e.getMessage().endsWith("bytes in 0 parts"), e.getMessage());
        verify(s3).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
        verify(s3, never()).completeMultipartUpload(any(CompleteMultipartUploadRequest.class));
    }

    private void stubUploadStart() {
        when(mapping.map(contract)).thenReturn(new ContractForCoverageDTO());
        when(s3.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-1").build());
    }

    private static String gunzip(RequestBody body) throws IOException {
        try (InputStream in = new GZIPInputStream(body.contentStreamProvider().newStream())) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}

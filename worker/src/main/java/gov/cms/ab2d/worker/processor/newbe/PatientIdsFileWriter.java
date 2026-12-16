package gov.cms.ab2d.worker.processor.newbe;

import datadog.trace.api.Trace;
import gov.cms.ab2d.common.util.DatadogSpans;
import gov.cms.ab2d.contracts.model.ContractDTO;
import gov.cms.ab2d.coverage.model.CoveragePagingRequest;
import gov.cms.ab2d.job.model.Job;
import gov.cms.ab2d.worker.config.ContractToContractCoverageMapping;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

/**
 * Writes a job's beneficiary list to {@code s3://<bucket>/<prefix>/<job uuid>/ids.csv.gz}:
 * gzipped, one BENE_SK per line, no header.
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "ab2d.newbe", name = "enabled", havingValue = "true")
public class PatientIdsFileWriter {

    static final String FILE_NAME = "ids.csv.gz";
    static final String CONTENT_TYPE = "application/gzip";

    private final ShareablePatientIdsQuery shareablePatientIds;
    private final ContractToContractCoverageMapping mapping;
    private final S3Client s3;
    private final String bucket;
    private final String prefix;

    public PatientIdsFileWriter(ShareablePatientIdsQuery shareablePatientIds,
                                ContractToContractCoverageMapping mapping,
                                @Qualifier("newbeS3Client") S3Client s3,
                                @Value("${newbe.patient-ids.bucket:}") String bucket,
                                @Value("${newbe.patient-ids.prefix:ab2d}") String prefix) {
        this.shareablePatientIds = shareablePatientIds;
        this.mapping = mapping;
        this.s3 = s3;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    public boolean isConfigured() {
        return bucket != null && !bucket.isBlank();
    }

    /** Returns the number of IDs written. The job's aggregated table must exist. */
    @Trace(operationName = "ab2d.newbe.write_patient_ids")
    @SuppressWarnings("java:S2095") // closed on success, aborted on failure
    public long write(Job job, ContractDTO contract) {
        String key = keyFor(job.getJobUuid());
        DatadogSpans.setTag("component", "newbe");
        DatadogSpans.setTag("s3.bucket", bucket);
        DatadogSpans.setTag("s3.key", key);
        log.info("[NEWBE] writing patient IDs for job {} contract {} to s3://{}/{}",
                job.getJobUuid(), contract.getContractNumber(), bucket, key);

        S3MultipartOutputStream upload = new S3MultipartOutputStream(s3, bucket, key, CONTENT_TYPE);
        long count;
        try {
            Writer writer = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(upload), StandardCharsets.UTF_8));
            count = shareablePatientIds.stream(
                    CoveragePagingRequest.ofV3(0, null, mapping.map(contract), job.getCreatedAt()),
                    patientId -> writeLine(writer, patientId));
            writer.close();
        } catch (IOException | RuntimeException e) {
            upload.abort();
            DatadogSpans.markError(e);
            throw new PatientIdsFileException("Failed to write patient IDs to s3://" + bucket + "/" + key, e);
        }

        DatadogSpans.setMetric("newbe.patient_ids.count", count);
        log.info("[NEWBE] wrote {} patient IDs for job {} to s3://{}/{}", count, job.getJobUuid(), bucket, key);
        return count;
    }

    String keyFor(String jobUuid) {
        return prefix + "/" + jobUuid + "/" + FILE_NAME;
    }

    private static void writeLine(Writer writer, long patientId) {
        try {
            writer.write(Long.toString(patientId));
            writer.write('\n');
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static class PatientIdsFileException extends RuntimeException {
        public PatientIdsFileException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

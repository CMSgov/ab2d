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
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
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
    static final long PROGRESS_INTERVAL = 1_000_000;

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
        WriteStats stats = new WriteStats(job.getJobUuid(), upload);
        long count;
        try {
            Writer writer = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(upload), StandardCharsets.UTF_8));
            count = shareablePatientIds.stream(
                    CoveragePagingRequest.ofV3(0, null, mapping.map(contract), job.getCreatedAt()),
                    patientId -> stats.add(writeLine(writer, patientId)));
            stats.streamDone();
            writer.close();
        } catch (IOException | RuntimeException e) {
            upload.abort();
            DatadogSpans.markError(e);
            log.error("[NEWBE] failed writing patient IDs for job {} after {} IDs, {} ms, {} bytes uploaded",
                    job.getJobUuid(), stats.ids, stats.elapsedMillis(), upload.getBytesUploaded());
            throw new PatientIdsFileException("Failed to write patient IDs to s3://" + bucket + "/" + key, e);
        }

        DatadogSpans.setMetric("newbe.patient_ids.count", count);
        stats.report(contract.getContractNumber(), bucket, key);
        return count;
    }

    String keyFor(String jobUuid) {
        return prefix + "/" + jobUuid + "/" + FILE_NAME;
    }

    /** Returns the number of bytes written before compression. */
    private static int writeLine(Writer writer, long patientId) {
        try {
            String line = Long.toString(patientId);
            writer.write(line);
            writer.write('\n');
            return line.length() + 1;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Sizes, times and heap use of one write, logged for load tests. Heap is sampled at each progress line,
     * so a flat heap across 1M, 5M and 14M IDs shows memory does not grow with the contract size.
     */
    private static final class WriteStats {
        private static final MemoryMXBean MEMORY = ManagementFactory.getMemoryMXBean();

        private final String jobUuid;
        private final S3MultipartOutputStream upload;
        private final long start = System.nanoTime();
        private final long heapStart = heapUsed();
        private long heapMax = heapStart;
        private long ids;
        private long rawBytes;
        private long streamNanos;

        WriteStats(String jobUuid, S3MultipartOutputStream upload) {
            this.jobUuid = jobUuid;
            this.upload = upload;
        }

        void add(int bytes) {
            ids++;
            rawBytes += bytes;
            if (ids % PROGRESS_INTERVAL == 0) {
                long heap = heapUsed();
                heapMax = Math.max(heapMax, heap);
                long ms = elapsedMillis();
                log.info("[NEWBE] progress job={} ids={} rawBytes={} gzBytesUploaded={} parts={} elapsedMs={} idsPerSec={} heapUsedMb={}",
                        jobUuid, ids, rawBytes, upload.getBytesUploaded(), upload.getPartCount(), ms,
                        perSecond(ids, ms), mb(heap));
            }
        }

        void streamDone() {
            streamNanos = System.nanoTime() - start;
        }

        long elapsedMillis() {
            return (System.nanoTime() - start) / 1_000_000;
        }

        void report(String contract, String bucket, String key) {
            long totalMs = elapsedMillis();
            long streamMs = streamNanos / 1_000_000;
            long gzBytes = upload.getBytesUploaded();
            long heapEnd = heapUsed();
            heapMax = Math.max(heapMax, heapEnd);
            double ratio = gzBytes == 0 ? 0 : (double) rawBytes / gzBytes;

            // One line with every number the load test ticket asks for
            log.info("[NEWBE] patient IDs summary job={} contract={} file=s3://{}/{} ids={} rawBytes={} gzBytes={} "
                            + "compressionRatio={} parts={} totalMs={} streamMs={} partUploadMs={} maxPartUploadMs={} "
                            + "completeMs={} idsPerSec={} heapStartMb={} heapMaxSampledMb={} heapEndMb={} heapLimitMb={}",
                    jobUuid, contract, bucket, key, ids, rawBytes, gzBytes,
                    String.format("%.2f", ratio), upload.getPartCount(), totalMs, streamMs,
                    upload.getPartUploadMillis(), upload.getMaxPartUploadMillis(), upload.getCompleteMillis(),
                    perSecond(ids, totalMs), mb(heapStart), mb(heapMax), mb(heapEnd), mb(MEMORY.getHeapMemoryUsage().getMax()));

        }

        private static long heapUsed() {
            return MEMORY.getHeapMemoryUsage().getUsed();
        }

        private static long mb(long bytes) {
            return bytes / (1024 * 1024);
        }

        private static long perSecond(long count, long millis) {
            return millis == 0 ? count : count * 1000 / millis;
        }
    }

    public static class PatientIdsFileException extends RuntimeException {
        public PatientIdsFileException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

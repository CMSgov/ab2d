package gov.cms.ab2d.worker.processor.newbe;

import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes to one S3 object in parts, so a large file is never held in memory.
 * {@link #close()} finishes the upload. On error call {@link #abort()} so no partial file is left.
 */
@Slf4j
class S3MultipartOutputStream extends OutputStream {

    // S3 needs every part except the last to be at least 5 MB
    static final int PART_BYTES = 8 * 1024 * 1024;

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final String uploadId;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(PART_BYTES);
    private final List<CompletedPart> parts = new ArrayList<>();

    private boolean closed;

    // Metrics for load testing
    private long bytesUploaded;
    private long partUploadNanos;
    private long maxPartUploadNanos;
    private long completeNanos;

    S3MultipartOutputStream(S3Client s3, String bucket, String key, String contentType) {
        this.s3 = s3;
        this.bucket = bucket;
        this.key = key;
        this.uploadId = s3.createMultipartUpload(CreateMultipartUploadRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType(contentType)
                .build()).uploadId();
    }

    @Override
    public void write(int b) throws IOException {
        ensureOpen();
        buffer.write(b);
        uploadIfFull();
    }

    @Override
    public void write(byte[] bytes, int off, int len) throws IOException {
        ensureOpen();
        buffer.write(bytes, off, len);
        uploadIfFull();
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            // S3 needs at least one part
            if (buffer.size() > 0 || parts.isEmpty()) {
                uploadPart();
            }
            long start = System.nanoTime();
            s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                    .build());
            completeNanos = System.nanoTime() - start;
            log.info("[NEWBE] completed multipart upload s3://{}/{} parts={} bytes={} completeMs={}",
                    bucket, key, parts.size(), bytesUploaded, completeNanos / 1_000_000);
        } catch (RuntimeException e) {
            abortUpload();
            throw new IOException("Failed to complete upload of s3://" + bucket + "/" + key, e);
        }
    }

    void abort() {
        if (closed) {
            return;
        }
        closed = true;
        buffer.reset();
        abortUpload();
    }

    private void uploadIfFull() {
        if (buffer.size() >= PART_BYTES) {
            uploadPart();
        }
    }

    private void uploadPart() {
        int partNumber = parts.size() + 1;
        byte[] bytes = buffer.toByteArray();
        long start = System.nanoTime();
        UploadPartResponse response = s3.uploadPart(UploadPartRequest.builder()
                        .bucket(bucket)
                        .key(key)
                        .uploadId(uploadId)
                        .partNumber(partNumber)
                        .contentLength((long) bytes.length)
                        .build(),
                RequestBody.fromBytes(bytes));
        long elapsed = System.nanoTime() - start;
        partUploadNanos += elapsed;
        maxPartUploadNanos = Math.max(maxPartUploadNanos, elapsed);
        bytesUploaded += bytes.length;
        parts.add(CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build());
        buffer.reset();
        log.debug("[NEWBE] uploaded part {} of s3://{}/{} bytes={} ms={}",
                partNumber, bucket, key, bytes.length, elapsed / 1_000_000);
    }

    /** Bytes sent to S3 so far, not counting what is still buffered. */
    long getBytesUploaded() {
        return bytesUploaded;
    }

    int getPartCount() {
        return parts.size();
    }

    long getPartUploadMillis() {
        return partUploadNanos / 1_000_000;
    }

    long getMaxPartUploadMillis() {
        return maxPartUploadNanos / 1_000_000;
    }

    long getCompleteMillis() {
        return completeNanos / 1_000_000;
    }

    private void abortUpload() {
        try {
            s3.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .uploadId(uploadId)
                    .build());
        } catch (RuntimeException e) {
            log.warn("Failed to abort multipart upload {} for s3://{}/{}", uploadId, bucket, key, e);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Stream to s3://" + bucket + "/" + key + " is closed");
        }
    }
}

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
    static final int PART_BYTES = 16 * 1024 * 1024;

    private final S3Client s3;
    private final String bucket;
    private final String key;
    private final String uploadId;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(PART_BYTES);
    private final List<CompletedPart> parts = new ArrayList<>();

    private boolean closed;
    private long bytesWritten;
    private long uploadNanos;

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
        bytesWritten++;
        uploadIfFull();
    }

    @Override
    public void write(byte[] bytes, int off, int len) throws IOException {
        ensureOpen();
        buffer.write(bytes, off, len);
        bytesWritten += len;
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
            s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(parts).build())
                    .build());
        } catch (RuntimeException e) {
            abortUpload();
            throw new IOException("Failed to complete upload of s3://" + bucket + "/" + key, e);
        }
    }

    long bytesWritten() {
        return bytesWritten;
    }

    int partCount() {
        return parts.size();
    }

    /** Time spent sending parts to S3, in milliseconds. */
    long uploadMillis() {
        return uploadNanos / 1_000_000;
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
        uploadNanos += System.nanoTime() - start;
        parts.add(CompletedPart.builder().partNumber(partNumber).eTag(response.eTag()).build());
        buffer.reset();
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

package gov.cms.ab2d.worker.processor.newbe;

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
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class S3MultipartOutputStreamTest {

    @Mock
    private S3Client s3;

    private S3MultipartOutputStream out;

    @BeforeEach
    void setUp() {
        when(s3.createMultipartUpload(any(CreateMultipartUploadRequest.class)))
                .thenReturn(CreateMultipartUploadResponse.builder().uploadId("upload-1").build());
        when(s3.uploadPart(any(UploadPartRequest.class), any(RequestBody.class)))
                .thenReturn(UploadPartResponse.builder().eTag("etag").build());
        out = new S3MultipartOutputStream(s3, "bucket", "key", "text/plain");
    }

    @Test
    void whenDataIsLargerThanPart_thenItIsUploadedInParts() throws IOException {
        // GZIP writes in small chunks
        byte[] chunk = new byte[1024];
        for (int i = 0; i < 2 * S3MultipartOutputStream.PART_BYTES / chunk.length; i++) {
            out.write(chunk);
        }
        out.write(new byte[10]);
        out.close();

        ArgumentCaptor<UploadPartRequest> requests = ArgumentCaptor.forClass(UploadPartRequest.class);
        verify(s3, times(3)).uploadPart(requests.capture(), any(RequestBody.class));
        assertEquals(List.of((long) S3MultipartOutputStream.PART_BYTES, (long) S3MultipartOutputStream.PART_BYTES, 10L),
                requests.getAllValues().stream().map(UploadPartRequest::contentLength).toList());

        ArgumentCaptor<CompleteMultipartUploadRequest> complete = ArgumentCaptor.forClass(CompleteMultipartUploadRequest.class);
        verify(s3).completeMultipartUpload(complete.capture());
        assertEquals(3, complete.getValue().multipartUpload().parts().size());

        assertEquals(2L * S3MultipartOutputStream.PART_BYTES + 10, out.bytesWritten());
        assertEquals(3, out.partCount());
    }

    @Test
    void whenSingleBytesAreWritten_thenTheyAreCounted() throws IOException {
        out.write('1');
        out.write('\n');
        out.close();

        assertEquals(2, out.bytesWritten());
        assertEquals(1, out.partCount());
    }

    @Test
    void whenCompleteFails_thenUploadIsAborted() {
        when(s3.completeMultipartUpload(any(CompleteMultipartUploadRequest.class)))
                .thenThrow(S3Exception.builder().message("access denied").build());

        assertThrows(IOException.class, out::close);
        verify(s3).abortMultipartUpload(any(AbortMultipartUploadRequest.class));
    }
}

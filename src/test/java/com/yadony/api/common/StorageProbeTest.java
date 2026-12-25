package com.yadony.api.common;

import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class StorageProbeTest {

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void listsAtMostOneObject() {
        S3Client s3 = mock(S3Client.class);
        StorageProbe probe = new StorageProbe(s3, "bucket");
        probe.check();

        ArgumentCaptor<Consumer<ListObjectsV2Request.Builder>> request = ArgumentCaptor.forClass((Class) Consumer.class);
        verify(s3).listObjectsV2(request.capture());
        ListObjectsV2Request built = ListObjectsV2Request.builder().applyMutation(request.getValue()).build();
        assertThat(built.bucket()).isEqualTo("bucket");
        assertThat(built.maxKeys()).isEqualTo(1);
        assertThat(probe.service()).isEqualTo(ObservedService.STORAGE);
    }
}

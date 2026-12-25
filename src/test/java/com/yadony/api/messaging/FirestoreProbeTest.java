package com.yadony.api.messaging;

import com.google.api.core.ApiFutures;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.Firestore;
import com.yadony.api.common.supervision.ObservedService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.concurrent.ExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FirestoreProbeTest {

    @Test
    void readsOneDocument() {
        Firestore firestore = mock(Firestore.class, Mockito.RETURNS_DEEP_STUBS);
        when(firestore.collection("supervision").document("probe").get())
                .thenReturn(ApiFutures.immediateFuture(mock(DocumentSnapshot.class)))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("down")));
        FirestoreProbe probe = new FirestoreProbe(firestore);

        assertThatCode(probe::check).doesNotThrowAnyException();
        assertThatThrownBy(probe::check).isInstanceOf(ExecutionException.class);
        assertThat(probe.service()).isEqualTo(ObservedService.MESSAGING);
        assertThat(probe.enabled()).isTrue();
        assertThat(new FirestoreProbe(null).enabled()).isFalse();
    }
}

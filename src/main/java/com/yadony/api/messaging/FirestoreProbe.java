package com.yadony.api.messaging;

import com.google.cloud.firestore.Firestore;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/** Lecture d'un document qui n'existe pas : une lecture facturée, aucune donnée. */
@Component
class FirestoreProbe implements ServiceProbe {

    private static final int TIMEOUT_SECONDS = 8;

    private final Firestore firestore;

    FirestoreProbe(@Nullable Firestore firestore) {
        this.firestore = firestore;
    }

    @Override
    public ObservedService service() {
        return ObservedService.MESSAGING;
    }

    @Override
    public boolean enabled() {
        return firestore != null;
    }

    @Override
    public void check() throws Exception {
        firestore.collection("supervision").document("probe").get().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
}

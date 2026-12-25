package com.yadony.api.common;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceProbe;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;

/** Liste vide sur un préfixe inutilisé : même droit que la purge des photos, aucune lecture d'objet. */
@Component
class StorageProbe implements ServiceProbe {

    private final S3Client s3Client;
    private final String bucket;

    StorageProbe(S3Client s3Client, @Value("${aws.s3.bucket}") String bucket) {
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

    @Override
    public ObservedService service() {
        return ObservedService.STORAGE;
    }

    @Override
    public void check() {
        s3Client.listObjectsV2(r -> r.bucket(bucket).prefix("supervision/").maxKeys(1));
    }
}

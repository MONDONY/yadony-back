package com.yadony.api.externalparcels;

import com.yadony.api.common.media.MediaKeyReferenceSource;
import com.yadony.api.common.media.MediaKeys;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Photos des colis hors Yadony pour le rapprochement R2 ↔ base ({@code common/media/PhotoReconciliationService}) :
 * {@code external_parcels.photo_key}, colis supprimés logiquement compris. Une photo envoyée par
 * {@code POST /external-parcels/photos} pour un colis jamais créé n'est revendiquée par personne : elle est supprimée
 * après l'âge minimal commun à tous les préfixes (24 h). Une photo encore portée par un colis, quel que soit son état,
 * est toujours revendiquée ; celle d'un colis anonymisé a déjà été supprimée par {@link ExternalParcelRetentionJob},
 * qui ne met la clé à nul qu'après la suppression de l'objet (un échec de stockage laisse la clé, donc la photo).
 */
@Component
public class ExternalParcelPhotoReferenceSource implements MediaKeyReferenceSource {

    private final ExternalParcelRepository parcels;

    public ExternalParcelPhotoReferenceSource(ExternalParcelRepository parcels) {
        this.parcels = parcels;
    }

    @Override
    public Set<String> prefixes() {
        return Set.of(ExternalParcelService.PHOTO_PREFIX);
    }

    @Override
    public Set<String> referencedKeys(String prefix) {
        return MediaKeys.keysUnder(prefix, parcels.findPhotoKeysMatchingIncludingDeleted(prefix));
    }
}

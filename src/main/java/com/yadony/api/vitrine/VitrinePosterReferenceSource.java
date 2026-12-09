package com.yadony.api.vitrine;

import com.yadony.api.common.media.MediaKeyReferenceSource;
import com.yadony.api.common.media.MediaKeys;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Affiches de vitrine pour le rapprochement R2 ↔ base : {@code traveler_posters.storage_key}, lignes supprimées en
 * douceur comprises. Une image stockée dont l'enregistrement a échoué n'est revendiquée par personne : elle est
 * supprimée après l'âge minimal commun (24 h).
 */
@Component
public class VitrinePosterReferenceSource implements MediaKeyReferenceSource {

    private final VitrinePosterRepository posters;

    public VitrinePosterReferenceSource(VitrinePosterRepository posters) {
        this.posters = posters;
    }

    @Override
    public Set<String> prefixes() {
        return Set.of(VitrineService.POSTER_PREFIX);
    }

    @Override
    public Set<String> referencedKeys(String prefix) {
        return MediaKeys.keysUnder(prefix, posters.findStorageKeysMatchingIncludingDeleted(prefix));
    }
}

package com.yadony.api.common.tracking;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Attribue un numéro de suivi libre dans tout l'espace {@code DON-} : il tire au hasard jusqu'à ce qu'aucun
 * {@link TrackingNumberRegistry} ne le déclare pris.
 */
@Component
public class TrackingNumberAllocator {

    static final int MAX_ATTEMPTS = 5;

    private final List<TrackingNumberRegistry> registries;

    public TrackingNumberAllocator(List<TrackingNumberRegistry> registries) {
        this.registries = registries;
    }

    public String allocate() {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String candidate = TrackingNumbers.random();
            if (registries.stream().noneMatch(registry -> registry.isTaken(candidate))) {
                return candidate;
            }
        }
        throw new IllegalStateException(
                "Aucun numéro de suivi libre trouvé après " + MAX_ATTEMPTS + " tirages");
    }
}

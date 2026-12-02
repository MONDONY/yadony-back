package com.yadony.api.tracking.declaration;

import com.yadony.api.matching.BidDeclarationsPort;
import com.yadony.api.matching.dto.BidDeclarationResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Réponse de {@code tracking/declaration/} à {@link BidDeclarationsPort} : déclarations de la fiche du colis.
 *
 * <p>Servies : les déclarations en cours ({@code ASKED}, {@code PENDING}, {@code DENIED}) et contestées (litige pas
 * encore tranché), quel que soit leur âge ; les autres (confirmées, retirées, remplacées) seulement si leur dernière
 * modification date de moins de {@link #RECENT}. Plus récentes d'abord (date de création). Interrupteur éteint : liste
 * vide, jamais d'erreur, la fiche du colis ne dépend pas des déclarations.
 */
@Component
public class BidDeclarationsAdapter implements BidDeclarationsPort {

    /** Une déclaration close reste visible sur la fiche pendant 7 jours. */
    static final Duration RECENT = Duration.ofDays(7);

    private final HandoverDeclarationRepository declarations;
    private final DeclarationProperties properties;
    private final Clock clock;

    @Autowired
    public BidDeclarationsAdapter(HandoverDeclarationRepository declarations, DeclarationProperties properties) {
        this(declarations, properties, Clock.systemUTC());
    }

    BidDeclarationsAdapter(HandoverDeclarationRepository declarations, DeclarationProperties properties,
                           Clock clock) {
        this.declarations = declarations;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public List<BidDeclarationResponse> declarationsOf(UUID bidId) {
        if (!properties.enabled() || bidId == null) {
            return List.of();
        }
        LocalDateTime since = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).minus(RECENT);
        return declarations.findByBidIdOrderByCreatedAtDesc(bidId).stream()
                .filter(d -> shown(d, since))
                .map(d -> new BidDeclarationResponse(d.getId(), d.getStage().name(), d.getStatus().name(),
                        d.getDeclaredBy().name(), d.getAutoConfirmAt()))
                .toList();
    }

    private static boolean shown(HandoverDeclarationEntity d, LocalDateTime since) {
        if (DeclarationStatus.OPEN.contains(d.getStatus()) || d.getStatus() == DeclarationStatus.CONTESTED) {
            return true;
        }
        LocalDateTime lastChange = d.getUpdatedAt() != null ? d.getUpdatedAt() : d.getCreatedAt();
        return lastChange != null && !lastChange.isBefore(since);
    }
}

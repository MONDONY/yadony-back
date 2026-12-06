package com.yadony.api.externalparcels;

import com.yadony.api.common.AuditService;
import com.yadony.api.externalparcels.port.PhonePort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Rattache les colis hors Yadony à un compte, sur son numéro de confiance ({@link PhonePort#trustedPhoneOf} : SMS
 * Firebase, sinon numéro déclaré validé par Yadony, jamais un simple déclaré), par comparaison de clés
 * ({@code digitsKey}, empreintes HMAC des numéros) sans déchiffrer aucun numéro.
 *
 * <p>Règles : un côté déjà rattaché (à n'importe quel compte, même le même) n'est jamais réécrit ; un compte peut
 * porter les deux côtés seulement si les deux numéros sont les siens ; le rattrapage automatique ne touche que les
 * colis ouverts (ni {@code DELIVERED}, {@code RETURNED} ni {@code CANCELLED}) créés depuis 30 jours. Le rattachement
 * explicite par numéro de suivi ({@link MyExternalParcelsService#claim}) a sa propre fenêtre (plus large, et un colis
 * clos reste ajoutable un temps : on retrouve un colis livré dans l'historique).
 */
@Component
public class ExternalParcelLinker {

    /** Âge maximal d'un colis rattaché automatiquement. */
    static final Duration CATCH_UP_WINDOW = Duration.ofDays(30);
    /** États clos : le rattrapage automatique les ignore. */
    static final Set<ExternalParcelStatus> CLOSED = EnumSet.of(ExternalParcelStatus.DELIVERED,
            ExternalParcelStatus.RETURNED, ExternalParcelStatus.CANCELLED);

    private final ExternalParcelRepository parcels;
    private final PhonePort phones;
    private final AuditService audit;
    private final ExternalParcelsProperties properties;
    private final Clock clock;

    public ExternalParcelLinker(ExternalParcelRepository parcels, PhonePort phones, AuditService audit,
                                ExternalParcelsProperties properties, Clock clock) {
        this.parcels = parcels;
        this.phones = phones;
        this.audit = audit;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Rattrapage d'un compte (inscription, ajout d'un numéro vérifié). Transaction propre : un échec ici ne défait
     * rien chez l'appelant. Sans numéro de confiance, ou fonction éteinte ({@link ExternalParcelsProperties}) : rien.
     *
     * @return nombre de côtés rattachés
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int catchUp(UUID userId) {
        if (!properties.enabled()) {
            return 0;
        }
        Optional<String> trusted = phones.trustedPhoneOf(userId);
        if (trusted.isEmpty()) {
            return 0;
        }
        String key = phones.digitsKey(trusted.get());
        if (key == null || key.isBlank()) {
            return 0;
        }
        LocalDateTime since = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).minus(CATCH_UP_WINDOW);
        // Identifiants des deux côtés fusionnés et triés, chaque colis verrouillé une seule fois : deux comptes qui
        // se rattrapent en même temps prennent leurs verrous dans le même ordre, sans interblocage possible.
        Set<UUID> ids = new TreeSet<>(parcels.findLinkableAsSender(key, CLOSED, since));
        ids.addAll(parcels.findLinkableAsRecipient(key, CLOSED, since));
        int linked = 0;
        for (UUID id : ids) {
            ExternalParcelEntity parcel = parcels.findByIdForUpdate(id).orElse(null);
            // Relu sous verrou : un autre rattachement ou une clôture a pu passer entre la recherche et le verrou.
            if (parcel == null || parcel.getAnonymizedAt() != null || CLOSED.contains(parcel.getStatus())) {
                continue;
            }
            linked += linkFreeSides(parcel, userId, key, "CATCH_UP");
        }
        return linked;
    }

    /**
     * Rattache au compte les côtés libres du colis dont la clé est {@code key} (colis déjà verrouillé par l'appelant).
     *
     * @return nombre de côtés qui viennent d'être rattachés (0, 1 ou 2)
     */
    int linkFreeSides(ExternalParcelEntity parcel, UUID userId, String key, String trigger) {
        int linked = 0;
        if (parcel.getSenderUserId() == null && key.equals(parcel.getSenderPhoneKey())) {
            parcel.setSenderUserId(userId);
            auditLink(parcel, userId, "SENDER", trigger);
            linked++;
        }
        if (parcel.getRecipientUserId() == null && key.equals(parcel.getRecipientPhoneKey())) {
            parcel.setRecipientUserId(userId);
            auditLink(parcel, userId, "RECIPIENT", trigger);
            linked++;
        }
        if (linked > 0) {
            parcels.save(parcel);
        }
        return linked;
    }

    /** Audit sans nom ni téléphone : le colis, le côté et le déclencheur. */
    private void auditLink(ExternalParcelEntity parcel, UUID userId, String side, String trigger) {
        audit.log(ExternalParcelService.ENTITY, parcel.getId(), "LINKED", userId,
                Map.of("trackingNumber", parcel.getTrackingNumber(), "side", side, "trigger", trigger));
    }
}

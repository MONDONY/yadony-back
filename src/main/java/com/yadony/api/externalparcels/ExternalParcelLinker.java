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
import java.util.UUID;

/**
 * Rattache les colis hors Yadony à un compte, sur son numéro de confiance ({@link PhonePort#trustedPhoneOf} : SMS
 * Firebase, sinon numéro déclaré validé par Yadony, jamais un simple déclaré), par comparaison de clés
 * ({@code digitsKey}) sans déchiffrer aucun numéro.
 *
 * <p>Règles : un côté déjà rattaché (à n'importe quel compte, même le même) n'est jamais réécrit ; un compte peut
 * porter les deux côtés seulement si les deux numéros sont les siens ; le rattrapage automatique ne touche que les
 * colis ouverts (ni {@code DELIVERED}, {@code RETURNED} ni {@code CANCELLED}) créés depuis 30 jours. Le rattachement
 * explicite par numéro de suivi ({@link MyExternalParcelsService#claim}) n'a pas cette borne d'âge ni d'état : il sert
 * aussi à retrouver un colis livré, dans l'historique.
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
        int linked = 0;
        for (UUID id : parcels.findLinkableAsSender(key, CLOSED, since)) {
            linked += linkSenderLocked(id, userId, key) ? 1 : 0;
        }
        for (UUID id : parcels.findLinkableAsRecipient(key, CLOSED, since)) {
            linked += linkRecipientLocked(id, userId, key) ? 1 : 0;
        }
        return linked;
    }

    private boolean linkSenderLocked(UUID parcelId, UUID userId, String key) {
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(parcelId).orElse(null);
        // Relu sous verrou : un autre rattachement a pu passer entre la recherche et le verrou.
        if (parcel == null || parcel.getSenderUserId() != null || !key.equals(parcel.getSenderPhoneKey())
                || CLOSED.contains(parcel.getStatus())) {
            return false;
        }
        parcel.setSenderUserId(userId);
        parcels.save(parcel);
        auditLink(parcel, userId, "SENDER", "CATCH_UP");
        return true;
    }

    private boolean linkRecipientLocked(UUID parcelId, UUID userId, String key) {
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(parcelId).orElse(null);
        if (parcel == null || parcel.getRecipientUserId() != null || !key.equals(parcel.getRecipientPhoneKey())
                || CLOSED.contains(parcel.getStatus())) {
            return false;
        }
        parcel.setRecipientUserId(userId);
        parcels.save(parcel);
        auditLink(parcel, userId, "RECIPIENT", "CATCH_UP");
        return true;
    }

    /**
     * Rattache au compte les côtés libres du colis dont la clé est {@code key} (colis déjà verrouillé par l'appelant).
     *
     * @return vrai si au moins un côté vient d'être rattaché
     */
    boolean linkFreeSides(ExternalParcelEntity parcel, UUID userId, String key, String trigger) {
        boolean changed = false;
        if (parcel.getSenderUserId() == null && key.equals(parcel.getSenderPhoneKey())) {
            parcel.setSenderUserId(userId);
            auditLink(parcel, userId, "SENDER", trigger);
            changed = true;
        }
        if (parcel.getRecipientUserId() == null && key.equals(parcel.getRecipientPhoneKey())) {
            parcel.setRecipientUserId(userId);
            auditLink(parcel, userId, "RECIPIENT", trigger);
            changed = true;
        }
        if (changed) {
            parcels.save(parcel);
        }
        return changed;
    }

    /** Audit sans nom ni téléphone : le colis, le côté et le déclencheur. */
    private void auditLink(ExternalParcelEntity parcel, UUID userId, String side, String trigger) {
        audit.log(ExternalParcelService.ENTITY, parcel.getId(), "LINKED", userId,
                Map.of("trackingNumber", parcel.getTrackingNumber(), "side", side, "trigger", trigger));
    }
}

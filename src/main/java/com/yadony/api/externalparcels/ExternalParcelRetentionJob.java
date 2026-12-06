package com.yadony.api.externalparcels;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Anonymisation quotidienne des colis hors Yadony : un colis livré, rendu ou annulé depuis plus de
 * {@code yadony.external-parcels.retention} (12 mois) perd ses noms, téléphones et clés de rattachement, ses comptes
 * rattachés, son jeton public chiffré et sa photo (l'objet est supprimé du stockage), et reçoit {@code anonymized_at}.
 * Restent le numéro de suivi, le poids, la catégorie, les étapes et l'audit ({@code ANONYMIZED}, sans donnée
 * personnelle). La page {@code /c/{jeton}} répond alors 410, et le colis n'est plus listé ni rattachable.
 *
 * <p>Colis jamais clos (arrivé sans réponse, trajet annulé ou retiré…) : anonymisé, quel que soit son statut, une fois
 * créé depuis plus de {@code retention + open-retention-grace} (13 mois), sinon ses données resteraient pour toujours.
 * Un colis encore « en cours » au bout de 13 mois perd donc ses données.
 *
 * <p>Instant de clôture : {@link ExternalParcelClosing}, le même que la fenêtre de « Ajouter à mes colis ».
 *
 * <p>Idempotent et sans pagination perdue : les colis sont lus par identifiant croissant, chacun relu sous le verrou de
 * sa ligne dans sa propre transaction ({@code REQUIRES_NEW}, pas de {@code @Transactional} ici) ; une erreur sur l'un
 * (stockage indisponible, par exemple) l'abandonne en entier, sans effacement partiel, et il est repris au passage
 * suivant sans arrêter les autres. L'objet de la photo est supprimé avant l'écriture : un échec du stockage laisse le
 * colis intact ; un échec de l'écriture après la suppression est repris le lendemain (supprimer un objet absent ne
 * coûte rien).
 *
 * <p>Tourne même drapeau éteint ({@code yadony.external-parcels.enabled}) : des données personnelles déjà écrites
 * restent soumises au délai de conservation si la fonction est éteinte ensuite. Cron : {@code
 * yadony.external-parcels.retention-cron} (3 h 30 UTC par défaut), {@code "-"} en profil test.
 */
@Component
public class ExternalParcelRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(ExternalParcelRetentionJob.class);

    /** Colis lus par page ; la lecture reprend après le dernier identifiant, jusqu'à épuisement. */
    static final int BATCH_SIZE = 200;
    private static final UUID FIRST_ID = new UUID(0L, 0L);

    private final ExternalParcelRepository parcels;
    private final ExternalParcelClosing closing;
    private final ExternalParcelsProperties properties;
    private final StorageService storage;
    private final AuditService audit;
    private final TransactionTemplate newTransaction;

    public ExternalParcelRetentionJob(ExternalParcelRepository parcels, ExternalParcelClosing closing,
                                      ExternalParcelsProperties properties, StorageService storage,
                                      AuditService audit, PlatformTransactionManager transactionManager) {
        this.parcels = parcels;
        this.closing = closing;
        this.properties = properties;
        this.storage = storage;
        this.audit = audit;
        this.newTransaction = new TransactionTemplate(transactionManager);
        this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(cron = "${yadony.external-parcels.retention-cron:0 30 3 * * *}", zone = "UTC")
    public void run() {
        runAt(Instant.now());
    }

    /**
     * Un passage, à l'instant {@code now} : testable sans dépendre de l'horloge.
     *
     * @return nombre de colis anonymisés
     */
    int runAt(Instant now) {
        LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        LocalDateTime cutoff = at.minus(properties.retention());
        LocalDateTime openCutoff = cutoff.minus(properties.openRetentionGrace());
        int anonymized = 0;
        UUID after = FIRST_ID;
        while (true) {
            List<UUID> page;
            try {
                page = parcels.findRetentionCandidates(ExternalParcelLinker.CLOSED, cutoff, openCutoff, after,
                        PageRequest.of(0, BATCH_SIZE));
            } catch (RuntimeException e) {
                log.error("Anonymisation des colis hors Yadony, lecture des candidats échouée : {}", e.toString());
                return anonymized;
            }
            for (UUID id : page) {
                try {
                    if (Boolean.TRUE.equals(newTransaction.execute(status -> anonymize(id, cutoff, openCutoff, at)))) {
                        anonymized++;
                    }
                } catch (RuntimeException e) {
                    log.error("Anonymisation du colis hors Yadony {} échouée : {}", id, e.toString());
                }
            }
            if (page.size() < BATCH_SIZE) {
                break;
            }
            after = page.get(page.size() - 1);
        }
        if (anonymized > 0) {
            log.info("Colis hors Yadony anonymisés : {}", anonymized);
        }
        return anonymized;
    }

    /** Sous le verrou du colis : relit l'état (un autre passage a pu passer), supprime la photo, efface, audite. */
    private boolean anonymize(UUID parcelId, LocalDateTime cutoff, LocalDateTime openCutoff, LocalDateTime at) {
        ExternalParcelEntity parcel = parcels.findByIdForUpdate(parcelId).orElse(null);
        if (parcel == null || parcel.getAnonymizedAt() != null || !due(parcel, cutoff, openCutoff)) {
            return false;
        }
        String photoKey = parcel.getPhotoKey();
        boolean photo = photoKey != null && !photoKey.isBlank();
        if (photo) {
            storage.deleteFile(photoKey);
        }
        parcel.anonymize(at);
        parcels.save(parcel);
        audit.log(ExternalParcelService.ENTITY, parcel.getId(), "ANONYMIZED", null,
                Map.of("trackingNumber", parcel.getTrackingNumber(), "status", parcel.getStatus().name(),
                        "photoDeleted", photo));
        return true;
    }

    /** Clos avant {@code cutoff}, ou créé avant {@code openCutoff} quel que soit son statut (colis jamais clos). */
    private boolean due(ExternalParcelEntity parcel, LocalDateTime cutoff, LocalDateTime openCutoff) {
        if (parcel.getCreatedAt() != null && parcel.getCreatedAt().isBefore(openCutoff)) {
            return true;
        }
        return ExternalParcelLinker.CLOSED.contains(parcel.getStatus()) && closing.closedAt(parcel).isBefore(cutoff);
    }
}

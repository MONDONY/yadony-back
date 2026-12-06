package com.yadony.api.tracking.declaration;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Les questions « Avez-vous livré le colis de X ? » des colis hors Yadony, vues depuis la liste « à confirmer »
 * ({@link PendingConfirmationsService}). Implémenté dans {@code externalparcels/} : la liste ne connaît aucun service
 * de ce paquet.
 */
public interface PendingExternalQuestions {

    /** Drapeau des colis hors Yadony ({@code yadony.external-parcels.enabled}) ; éteint, aucune question n'est servie. */
    boolean enabled();

    /**
     * Questions dues ({@code ARRIVED}, échéance passée) du créateur du trajet et de son porteur, la plus ancienne
     * d'abord. Le magasinier n'est jamais interrogé. Vide si le drapeau est éteint.
     */
    List<Question> pendingFor(UUID userId, LocalDateTime now);

    /**
     * Une question due. Les noms sont ceux saisis par l'équipe du trajet, que l'appelant voit déjà sur la fiche du
     * colis ; l'écran n'en montre que la forme courte.
     */
    record Question(UUID parcelId, UUID announcementId, String trackingNumber, String senderName,
                    String recipientName, String contentCategory, BigDecimal weightKg, LocalDateTime dueAt) {
    }
}

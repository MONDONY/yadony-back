package com.yadony.api.externalparcels.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Un colis hors Yadony vu par le compte qui y est rattaché (expéditeur ou destinataire). Jamais un téléphone, un nom
 * complet ni un montant : seulement le prénom de l'autre partie et celui du voyageur.
 *
 * @param role                 {@code SENDER} ou {@code RECIPIENT} (si les deux côtés sont au même compte : {@code SENDER})
 * @param counterpartFirstName prénom de l'autre partie (le destinataire pour l'expéditeur, l'expéditeur sinon)
 * @param travelerFirstName    prénom du créateur du trajet
 * @param trackingUrl          lien public de suivi
 * @param steps                historique, de la plus ancienne étape à la plus récente
 */
public record MyExternalParcelResponse(UUID id, String trackingNumber, String role, String status,
                                       String departureCity, String arrivalCity, LocalDateTime departureAt,
                                       BigDecimal weightKg, String contentCategory, String photoUrl,
                                       String counterpartFirstName, String travelerFirstName, String trackingUrl,
                                       List<StepDto> steps) {

    /** Une étape : type ({@code CREATED}, {@code ARRIVED}, …), libellé dans la langue de la requête, instant UTC. */
    public record StepDto(String type, String label, LocalDateTime occurredAt) {}
}

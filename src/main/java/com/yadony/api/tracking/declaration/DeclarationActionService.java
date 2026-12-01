package com.yadony.api.tracking.declaration;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.UUID;

/**
 * Aiguillage des actions des points d'accès vers {@link HandoverDeclarationService}, seul endroit où vit la règle
 * métier. Ici, uniquement : lire l'action demandée, la rapprocher de l'étape de la déclaration, appeler la bonne
 * méthode. Volontairement sans transaction : chaque méthode du service ouvre la sienne, et l'étape est lue en
 * projection scalaire pour ne rien mettre dans le cache de premier niveau avant le verrou du colis.
 */
@Service
public class DeclarationActionService {

    /** Ce que dit l'appelant d'un colis ({@code POST /tracking/{bidId}/declarations}). */
    public enum DeclareAction { HANDED_OVER, DELIVERED, RECEIVED }

    /** Réponse à une déclaration ou à une question ({@code POST /tracking/declarations/{id}/respond}). */
    public enum RespondAction { NOT_YET, CONFIRM, DENY, CONTEST, WITHDRAW, CORRECT_TO_RECEIVED, ACKNOWLEDGE }

    private final HandoverDeclarationService service;
    private final HandoverDeclarationRepository declarations;
    private final DeclarationProperties properties;

    public DeclarationActionService(HandoverDeclarationService service, HandoverDeclarationRepository declarations,
                                    DeclarationProperties properties) {
        this.service = service;
        this.declarations = declarations;
        this.properties = properties;
    }

    /** Déclare une étape du colis : remise (expéditeur), livraison (voyageur) ou « bien reçu » (expéditeur). */
    public HandoverDeclarationEntity declare(UUID bidId, String action, String photoKey, String firebaseUid) {
        properties.requireEnabled();
        return switch (parse(DeclareAction.class, action)) {
            case HANDED_OVER -> service.declareHandedOver(bidId, firebaseUid);
            case DELIVERED -> service.declareDelivered(bidId, firebaseUid, photoKey);
            case RECEIVED -> service.senderReceived(bidId, firebaseUid);
        };
    }

    /**
     * Répond à une déclaration. L'action est lue avec l'étape : {@code CONFIRM} confirme une remise (voyageur) ou
     * une livraison (expéditeur). Une action qui n'existe pas pour l'étape de la déclaration donne 409
     * {@code declaration-not-open}, comme toute réponse qui n'a plus lieu d'être.
     */
    public HandoverDeclarationEntity respond(UUID declarationId, String action, String photoKey, String firebaseUid) {
        properties.requireEnabled();
        RespondAction respond = parse(RespondAction.class, action);
        DeclarationStage stage = declarations.findStageById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
        boolean handover = stage == DeclarationStage.HANDOVER;

        switch (respond) {
            case NOT_YET -> {
                if (handover) {
                    service.answerNotYet(declarationId, firebaseUid);
                } else {
                    service.answerDeliveryNotYet(declarationId, firebaseUid);
                }
            }
            case CONFIRM -> {
                if (handover) {
                    return service.confirmHandover(declarationId, firebaseUid, photoKey);
                }
                return service.confirmDelivery(declarationId, firebaseUid);
            }
            case DENY -> {
                if (handover) {
                    return service.denyHandover(declarationId, firebaseUid);
                }
                service.denyDelivery(declarationId, firebaseUid);
            }
            case WITHDRAW -> {
                if (handover) {
                    service.withdrawHandover(declarationId, firebaseUid);
                } else {
                    service.withdrawDelivery(declarationId, firebaseUid);
                }
            }
            case CONTEST -> {
                requireStage(handover, false);
                service.contestDeliveryDenial(declarationId, firebaseUid);
            }
            case CORRECT_TO_RECEIVED -> {
                requireStage(handover, true);
                service.correctToReceived(declarationId, firebaseUid, photoKey);
            }
            case ACKNOWLEDGE -> {
                requireStage(handover, true);
                service.acknowledgeNotice(declarationId, firebaseUid);
            }
        }
        return declarations.findById(declarationId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "declaration-not-found",
                        "problem.declaration-not-found"));
    }

    private static void requireStage(boolean handover, boolean expectHandover) {
        if (handover != expectHandover) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "declaration-not-open",
                    "problem.declaration-not-open");
        }
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String raw) {
        try {
            return Enum.valueOf(type, raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-declaration-action",
                    "problem.invalid-declaration-action");
        }
    }
}

package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.dto.CreateExternalParcelRequest;
import com.yadony.api.externalparcels.dto.DeliveryAnswerRequest;
import com.yadony.api.externalparcels.dto.ExternalParcelPhotoResponse;
import com.yadony.api.externalparcels.dto.ExternalParcelResponse;
import com.yadony.api.externalparcels.dto.ShareLinksResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * Colis hors Yadony, côté transport (créateur, porteur, magasiniers du trajet). Drapeau
 * {@code yadony.external-parcels.enabled} éteint : tous les points d'accès répondent 404 {@code feature-disabled}.
 * Le contrôle réel des droits est dans le service ({@code TripPort.assertCanAct}).
 *
 * <p>Le téléversement de la photo est ici et non dans {@code common/StorageController} : {@code common/} n'a pas à
 * connaître les droits d'un autre paquet, et c'est {@code externalparcels/} qui sait qui peut agir sur le trajet.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class ExternalParcelController {

    private final ExternalParcelService service;
    private final ExternalParcelsProperties properties;

    public ExternalParcelController(ExternalParcelService service, ExternalParcelsProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @PostMapping("/announcements/{announcementId}/external-parcels")
    @ResponseStatus(HttpStatus.CREATED)
    public ExternalParcelResponse create(@AuthenticationPrincipal String firebaseUid,
                                         @PathVariable UUID announcementId,
                                         @Valid @RequestBody CreateExternalParcelRequest request) {
        properties.requireEnabled();
        return service.create(announcementId, service.callerId(firebaseUid), request);
    }

    @GetMapping("/announcements/{announcementId}/external-parcels")
    public List<ExternalParcelResponse> list(@AuthenticationPrincipal String firebaseUid,
                                             @PathVariable UUID announcementId) {
        properties.requireEnabled();
        return service.list(announcementId, service.callerId(firebaseUid));
    }

    @GetMapping("/external-parcels/{parcelId}/share")
    public ShareLinksResponse share(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.share(parcelId, service.callerId(firebaseUid));
    }

    /** Remis au voyageur (côté départ). Transition refusée : 409 {@code external-parcel-invalid-transition}. */
    @PostMapping("/external-parcels/{parcelId}/handover")
    public ExternalParcelResponse handOver(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.handOver(parcelId, service.callerId(firebaseUid));
    }

    /** Arrivé (côté arrivée) ; la question de livraison est posée {@code deliveryQuestionDelay} plus tard. */
    @PostMapping("/external-parcels/{parcelId}/arrive")
    public ExternalParcelResponse arrive(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.arrive(parcelId, service.callerId(firebaseUid));
    }

    /** « J'ai livré » (côté arrivée), depuis un colis arrivé seulement. */
    @PostMapping("/external-parcels/{parcelId}/deliver")
    public ExternalParcelResponse deliver(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.deliver(parcelId, service.callerId(firebaseUid));
    }

    /** Rendu à l'expéditeur (côté arrivée) ; avant l'arrivée, les kilos reviennent au trajet. */
    @PostMapping("/external-parcels/{parcelId}/return")
    public ExternalParcelResponse returnToSender(@AuthenticationPrincipal String firebaseUid,
                                                 @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.returnToSender(parcelId, service.callerId(firebaseUid));
    }

    /**
     * Réponse à la question « Avez-vous livré le colis de X ? » (créateur du trajet ou porteur) : livré, pas encore
     * (la question revient 24 h plus tard) ou rendu à l'expéditeur. Colis pas arrivé : 409.
     */
    @PostMapping("/external-parcels/{parcelId}/delivery-answer")
    public ExternalParcelResponse answerDelivery(@AuthenticationPrincipal String firebaseUid,
                                                 @PathVariable UUID parcelId,
                                                 @Valid @RequestBody DeliveryAnswerRequest request) {
        properties.requireEnabled();
        return service.answerDeliveryQuestion(parcelId, service.callerId(firebaseUid), request.answer());
    }

    /** Annulé avant le départ du trajet (côté départ) ; les kilos reviennent au trajet. */
    @PostMapping("/external-parcels/{parcelId}/cancel")
    public ExternalParcelResponse cancel(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID parcelId) {
        properties.requireEnabled();
        return service.cancel(parcelId, service.callerId(firebaseUid));
    }

    @PostMapping(value = "/external-parcels/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ExternalParcelPhotoResponse uploadPhoto(@AuthenticationPrincipal String firebaseUid,
                                                   @RequestParam("announcementId") UUID announcementId,
                                                   @RequestParam("file") MultipartFile file) {
        properties.requireEnabled();
        return service.uploadPhoto(announcementId, service.callerId(firebaseUid), file);
    }
}

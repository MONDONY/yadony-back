package com.yadony.api.externalparcels;

import com.yadony.api.externalparcels.dto.ClaimExternalParcelRequest;
import com.yadony.api.externalparcels.dto.MyExternalParcelResponse;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * « Mes colis » hors Yadony, côté expéditeur et destinataire : la liste des colis rattachés au compte et « Ajouter à
 * mes colis » par numéro de suivi. Drapeau {@code yadony.external-parcels.enabled} éteint : 404
 * {@code feature-disabled}. Le droit se joue dans le service : seuls les colis dont le compte est l'expéditeur ou le
 * destinataire sortent.
 */
@RestController
@RequestMapping("/me/external-parcels")
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class MyExternalParcelsController {

    private final MyExternalParcelsService service;
    private final ExternalParcelsProperties properties;

    public MyExternalParcelsController(MyExternalParcelsService service, ExternalParcelsProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @GetMapping
    public List<MyExternalParcelResponse> mine(@AuthenticationPrincipal String firebaseUid) {
        properties.requireEnabled();
        return service.list(service.callerId(firebaseUid));
    }

    /**
     * 200 avec le colis, ou 403 {@code external-parcel-not-yours} (même réponse pour un numéro ou un jeton inconnu).
     * Le corps porte {@code trackingNumber} ou {@code token}, exactement un des deux (422 sinon).
     */
    @PostMapping("/claim")
    public MyExternalParcelResponse claim(@AuthenticationPrincipal String firebaseUid,
                                          @Valid @RequestBody ClaimExternalParcelRequest request) {
        properties.requireEnabled();
        return service.claim(service.callerId(firebaseUid), request.trackingNumber(), request.token());
    }
}

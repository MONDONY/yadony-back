package com.yadony.api.shopping;

import com.yadony.api.shopping.dto.ReceptionConsentRequest;
import com.yadony.api.shopping.dto.ReceptionConsentResponse;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Points d'accès du voyageur sur un colis achat en ligne. Drapeau {@code yadony.shopping.enabled} éteint : 404
 * {@code feature-disabled}. Le contrôle des droits (voyageur du trajet) est dans le service.
 */
@RestController
@PreAuthorize("hasRole('TRAVELER')")
public class ShoppingController {

    private final ShoppingService service;
    private final ShoppingProperties properties;

    public ShoppingController(ShoppingService service, ShoppingProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    /** Accord de réception (adresse, nom sur le colis, case cochée), modifiable tant que le colis n'est pas accepté. */
    @PutMapping("/bids/{bidId}/shopping/reception-consent")
    public ReceptionConsentResponse receptionConsent(@AuthenticationPrincipal String firebaseUid,
                                                     @PathVariable UUID bidId,
                                                     @Valid @RequestBody ReceptionConsentRequest request) {
        properties.requireEnabled();
        return service.recordConsent(bidId, firebaseUid, request);
    }
}

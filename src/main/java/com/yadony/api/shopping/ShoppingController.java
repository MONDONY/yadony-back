package com.yadony.api.shopping;

import com.yadony.api.matching.BidService;
import com.yadony.api.matching.dto.BidResponse;
import com.yadony.api.shopping.dto.ReceptionConsentRequest;
import com.yadony.api.shopping.dto.ReceptionConsentResponse;
import com.yadony.api.shopping.dto.ReceptionRequest;
import com.yadony.api.shopping.dto.ShoppingNextTripRequest;
import com.yadony.api.shopping.dto.ShoppingNextTripsResponse;
import com.yadony.api.shopping.dto.ShoppingOrderRequest;
import com.yadony.api.shopping.dto.StrayArrivalRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Points d'accès d'un colis achat en ligne : l'accord de réception du voyageur, sa réception de l'achat, sa déclaration
 * d'un carton arrivé après l'annulation, les commandes de l'expéditeur.
 * Toutes agissent sur un colis qui existe déjà : elles répondent quel que soit le drapeau {@code yadony.shopping.enabled},
 * qui ne ferme que la création ({@code ShoppingGate#validateCreation}). Éteindre le drapeau ne fige donc jamais un achat
 * accepté (scan, déclarations et absences lui sont refusés : sans ces routes, il ne pourrait plus être reçu). Un colis
 * ordinaire ou inconnu reçoit sa réponse normale (404, 409). Le contrôle des droits sur le colis (voyageur du trajet,
 * expéditeur de l'offre) est dans le service.
 *
 * <p>Les routes de commande et de réception répondent le colis à jour ({@link BidResponse}, comme {@code GET /bids/{id}}), lu après
 * la mutation par {@link BidService#getBidAfterOwnMutation} : {@code shopping/} dépend de {@code matching/}, jamais
 * l'inverse (le port {@code ShoppingGate} reste le seul pont dans l'autre sens).
 */
@RestController
public class ShoppingController {

    private final ShoppingService service;
    private final ShoppingNextTripService nextTripService;
    private final BidService bidService;

    public ShoppingController(ShoppingService service, ShoppingNextTripService nextTripService, BidService bidService) {
        this.service = service;
        this.nextTripService = nextTripService;
        this.bidService = bidService;
    }

    /** Accord de réception (adresse, nom sur le colis, case cochée), modifiable tant que le colis n'est pas accepté. */
    @PutMapping("/bids/{bidId}/shopping/reception-consent")
    @PreAuthorize("hasRole('TRAVELER')")
    public ReceptionConsentResponse receptionConsent(@AuthenticationPrincipal String firebaseUid,
                                                     @PathVariable UUID bidId,
                                                     @Valid @RequestBody ReceptionConsentRequest request) {
        return service.recordConsent(bidId, firebaseUid, request);
    }

    /**
     * Le voyageur a reçu l'achat chez lui : photos, poids réel, conformité. Conforme, la réception remplace le scan
     * DEPART (colis remis, code de retrait) ; non conforme, un problème est signalé et le colis reste accepté.
     */
    @PostMapping("/bids/{bidId}/shopping/reception")
    @PreAuthorize("hasRole('TRAVELER')")
    public ResponseEntity<BidResponse> confirmReception(@AuthenticationPrincipal String firebaseUid,
                                                        @PathVariable UUID bidId,
                                                        @Valid @RequestBody ReceptionRequest request) {
        service.confirmReception(bidId, firebaseUid, request);
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /**
     * Le voyageur déclare qu'un carton est arrivé chez lui alors que le colis est annulé ou refusé : photos (0 à 4) et
     * commentaire facultatifs. L'expéditeur est prévenu, le support alerté.
     */
    @PostMapping("/bids/{bidId}/shopping/stray-arrival")
    @PreAuthorize("hasRole('TRAVELER')")
    public ResponseEntity<BidResponse> declareStrayArrival(@AuthenticationPrincipal String firebaseUid,
                                                           @PathVariable UUID bidId,
                                                           @Valid @RequestBody StrayArrivalRequest request) {
        service.declareStrayArrival(bidId, firebaseUid, request);
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /** Achat resté à quai : l'expéditeur choisit d'attendre le prochain voyage du même voyageur (lot 5). */
    @PostMapping("/bids/{bidId}/shopping/wait-next-trip")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<BidResponse> waitForNextTrip(@AuthenticationPrincipal String firebaseUid,
                                                       @PathVariable UUID bidId) {
        nextTripService.waitForNextTrip(bidId, firebaseUid);
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /** Achat resté à quai : trajets à venir où le voyageur peut l'emporter, le plus proche d'abord. */
    @GetMapping("/bids/{bidId}/shopping/next-trips")
    @PreAuthorize("hasRole('TRAVELER')")
    public ShoppingNextTripsResponse nextTrips(@AuthenticationPrincipal String firebaseUid,
                                               @PathVariable UUID bidId) {
        return nextTripService.possibleTrips(bidId, firebaseUid);
    }

    /** Achat resté à quai : le voyageur l'emporte à l'un de ses trajets à venir, au même prix. */
    @PostMapping("/bids/{bidId}/shopping/next-trip")
    @PreAuthorize("hasRole('TRAVELER')")
    public ResponseEntity<BidResponse> moveToNextTrip(@AuthenticationPrincipal String firebaseUid,
                                                      @PathVariable UUID bidId,
                                                      @Valid @RequestBody ShoppingNextTripRequest request) {
        nextTripService.moveToNextTrip(bidId, firebaseUid, request.announcementId());
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /** L'expéditeur enregistre une commande passée chez le marchand (colis accepté, pas encore reçu). */
    @PostMapping("/bids/{bidId}/shopping/orders")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<BidResponse> addOrder(@AuthenticationPrincipal String firebaseUid,
                                                @PathVariable UUID bidId,
                                                @Valid @RequestBody ShoppingOrderRequest request) {
        service.addOrder(bidId, firebaseUid, request);
        return ResponseEntity.status(HttpStatus.CREATED).body(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /** L'expéditeur corrige une commande. */
    @PutMapping("/bids/{bidId}/shopping/orders/{orderId}")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<BidResponse> updateOrder(@AuthenticationPrincipal String firebaseUid,
                                                   @PathVariable UUID bidId, @PathVariable UUID orderId,
                                                   @Valid @RequestBody ShoppingOrderRequest request) {
        service.updateOrder(bidId, orderId, firebaseUid, request);
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }

    /** L'expéditeur retire une commande (suppression logique). */
    @DeleteMapping("/bids/{bidId}/shopping/orders/{orderId}")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<BidResponse> deleteOrder(@AuthenticationPrincipal String firebaseUid,
                                                   @PathVariable UUID bidId, @PathVariable UUID orderId) {
        service.deleteOrder(bidId, orderId, firebaseUid);
        return ResponseEntity.ok(bidService.getBidAfterOwnMutation(bidId, firebaseUid));
    }
}

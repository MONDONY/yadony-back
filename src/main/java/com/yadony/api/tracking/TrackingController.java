package com.yadony.api.tracking;

import com.yadony.api.tracking.dto.ConfirmCodeResponse;
import com.yadony.api.tracking.dto.ConfirmDeliveryRequest;
import com.yadony.api.tracking.dto.HandoverBatchRequest;
import com.yadony.api.tracking.dto.HandoverBatchResponse;
import com.yadony.api.tracking.dto.PickupCodeRequestResponse;
import com.yadony.api.tracking.dto.QrCodeResponse;
import com.yadony.api.tracking.dto.QrScanRequest;
import com.yadony.api.tracking.dto.TrackingEventResponse;
import com.yadony.api.tracking.dto.TrackingSearchResponse;
import com.yadony.api.tracking.dto.TripScanHistoryEntryDto;
import jakarta.validation.Valid;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/tracking")
public class TrackingController {

    static final String DUPLICATE_DEPART_CONSTRAINT = "uq_tracking_one_depart_per_bid";

    private final TrackingService trackingService;
    private final PickupCodeRequestService pickupCodeRequestService;
    private final HandoverBatchService handoverBatchService;

    public TrackingController(TrackingService trackingService,
                              PickupCodeRequestService pickupCodeRequestService,
                              HandoverBatchService handoverBatchService) {
        this.trackingService = trackingService;
        this.pickupCodeRequestService = pickupCodeRequestService;
        this.handoverBatchService = handoverBatchService;
    }

    @GetMapping("/{bidId}/qr-code")
    public ResponseEntity<QrCodeResponse> getQrCode(
            @PathVariable UUID bidId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.getQrCode(bidId, firebaseUid));
    }

    @GetMapping("/search")
    public ResponseEntity<TrackingSearchResponse> search(
            @RequestParam String number,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.searchByTrackingNumber(number, firebaseUid));
    }

    @PostMapping("/events")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<TrackingEventResponse> scan(
            @Valid @RequestBody QrScanRequest request,
            @AuthenticationPrincipal String firebaseUid) {
        try {
            TrackingService.ScanOutcome outcome = trackingService.recordScan(request, firebaseUid);
            // 201 pour une étape créée, 200 pour un scan déjà enregistré (rejeu idempotent).
            return ResponseEntity.status(outcome.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .body(outcome.event());
        } catch (DataIntegrityViolationException e) {
            // Filet de la course que le verrou du colis empêche déjà : l'insert concurrent a
            // perdu sur uq_tracking_one_depart_per_bid. Sa transaction est annulée, l'étape
            // gagnante est relue dans une transaction neuve et renvoyée comme un rejeu.
            if (!isDuplicateDepart(e)) {
                throw e;
            }
            return ResponseEntity.ok(trackingService.findRecordedDepart(request.bidId(), firebaseUid));
        }
    }

    static boolean isDuplicateDepart(Throwable e) {
        for (Throwable current = e; current != null; current = current.getCause()) {
            if (current.getMessage() != null
                    && current.getMessage().contains(DUPLICATE_DEPART_CONSTRAINT)) {
                return true;
            }
        }
        return false;
    }

    @GetMapping("/{bidId}/events")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<List<TrackingEventResponse>> getEvents(
            @PathVariable UUID bidId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.getEvents(bidId, firebaseUid));
    }

    @GetMapping("/announcements/{announcementId}/events")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<List<TripScanHistoryEntryDto>> getTripScanHistory(
            @PathVariable UUID announcementId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.getTripScanHistory(announcementId, firebaseUid));
    }

    /**
     * Passage 2 en lot (spec §6) : remet au voyageur tous les colis du trajet reçus au départ, un TRANSIT par colis.
     * Magasinier du magasin de départ (« Remettre les N colis »), porteur (« J'ai pris les colis ») ou créateur. Corps
     * facultatif ({@code offlineTimestamp}). Rejouable : les colis déjà en route comptent dans {@code alreadyDone}.
     */
    @PostMapping("/announcements/{announcementId}/handover-to-carrier")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<HandoverBatchResponse> handOverToCarrier(
            @PathVariable UUID announcementId,
            @RequestBody(required = false) HandoverBatchRequest request,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(handoverBatchService.handOver(announcementId,
                request != null ? request.offlineTimestamp() : null, firebaseUid));
    }

    @GetMapping("/{bidId}/confirmation-code")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<ConfirmCodeResponse> getConfirmationCode(
            @PathVariable UUID bidId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.getConfirmationCode(bidId, firebaseUid));
    }

    @PostMapping("/{bidId}/refresh-code")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<ConfirmCodeResponse> refreshCode(
            @PathVariable UUID bidId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.refreshConfirmationCode(bidId, firebaseUid));
    }

    /**
     * Le voyageur demande à l'expéditeur un nouveau code de retrait, bloqué ou expiré
     * (FLUTTER-G2). Une demande par quart d'heure et par colis (429
     * {@code code-request-too-soon}, avec {@code nextRequestAllowedAt}).
     */
    @PostMapping("/{bidId}/request-code")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<PickupCodeRequestResponse> requestNewCode(
            @PathVariable UUID bidId,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(pickupCodeRequestService.requestNewCode(bidId, firebaseUid));
    }

    @PostMapping("/{bidId}/confirmation-code/public")
    @PreAuthorize("hasRole('SENDER')")
    public ResponseEntity<ConfirmCodeResponse> setConfirmationCodePublicVisible(
            @PathVariable UUID bidId,
            @RequestParam(defaultValue = "true") boolean visible,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(
                trackingService.setConfirmationCodePublicVisible(bidId, firebaseUid, visible));
    }

    @PostMapping("/{bidId}/confirm-delivery")
    @PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
    public ResponseEntity<TrackingEventResponse> confirmDelivery(
            @PathVariable UUID bidId,
            @Valid @RequestBody ConfirmDeliveryRequest request,
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(trackingService.confirmDelivery(bidId, request, firebaseUid));
    }
}

package com.yadony.api.tracking.declaration;

import com.yadony.api.tracking.declaration.dto.AttachPhotoRequest;
import com.yadony.api.tracking.declaration.dto.ConfirmAllRequest;
import com.yadony.api.tracking.declaration.dto.DeclarationResponse;
import com.yadony.api.tracking.declaration.dto.DeclareRequest;
import com.yadony.api.tracking.declaration.dto.PendingConfirmationDto;
import com.yadony.api.tracking.declaration.dto.RespondRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Points d'accès des déclarations de remise et de livraison. Fin : lit la requête, appelle un service, renvoie le
 * résultat. Les règles (propriété, état du colis, interrupteur) sont celles de {@link HandoverDeclarationService}.
 * Les chemins s'ajoutent au contexte {@code /api/v1}.
 */
@RestController
@PreAuthorize("isAuthenticated()")
public class HandoverDeclarationController {

    private final DeclarationActionService actions;
    private final HandoverDeclarationService declarationService;
    private final PendingConfirmationsService pendingConfirmations;

    public HandoverDeclarationController(DeclarationActionService actions,
                                         HandoverDeclarationService declarationService,
                                         PendingConfirmationsService pendingConfirmations) {
        this.actions = actions;
        this.declarationService = declarationService;
        this.pendingConfirmations = pendingConfirmations;
    }

    /** Ce qui attend l'appelant (écrans bloquants) ; marque la liste comme consultée. */
    @GetMapping("/me/pending-confirmations")
    public ResponseEntity<List<PendingConfirmationDto>> pendingConfirmations(
            @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(pendingConfirmations.listAndMarkSeen(firebaseUid));
    }

    @PostMapping("/tracking/{bidId}/declarations")
    public ResponseEntity<DeclarationResponse> declare(@PathVariable UUID bidId,
                                                       @Valid @RequestBody DeclareRequest request,
                                                       @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(DeclarationResponse.from(
                actions.declare(bidId, request.action(), request.photoKey(), firebaseUid)));
    }

    @PostMapping("/tracking/declarations/{id}/respond")
    public ResponseEntity<DeclarationResponse> respond(@PathVariable UUID id,
                                                       @Valid @RequestBody RespondRequest request,
                                                       @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(DeclarationResponse.from(
                actions.respond(id, request.action(), request.photoKey(), firebaseUid)));
    }

    @PostMapping("/tracking/announcements/{announcementId}/declarations/confirm-all")
    public ResponseEntity<List<DeclarationResponse>> confirmAll(@PathVariable UUID announcementId,
                                                                @Valid @RequestBody ConfirmAllRequest request,
                                                                @AuthenticationPrincipal String firebaseUid) {
        return ResponseEntity.ok(declarationService
                .confirmAll(announcementId, request.declarationIds(), firebaseUid).stream()
                .map(DeclarationResponse::from).toList());
    }

    @PostMapping("/tracking/declarations/{id}/photo")
    public ResponseEntity<Void> attachPhoto(@PathVariable UUID id,
                                            @Valid @RequestBody AttachPhotoRequest request,
                                            @AuthenticationPrincipal String firebaseUid) {
        declarationService.attachPhoto(id, request.photoKey(), firebaseUid);
        return ResponseEntity.noContent().build();
    }
}

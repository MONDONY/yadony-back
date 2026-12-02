package com.yadony.api.company;

import com.yadony.api.company.dto.ActiveInviteLinkResponse;
import com.yadony.api.company.dto.InviteLinkPreview;
import com.yadony.api.company.dto.InviteLinkRequest;
import com.yadony.api.company.dto.InviteLinkResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Liens d'invitation WhatsApp (spec §3). Côté société : créer, lister les liens actifs, révoquer. Côté personne
 * invitée (connectée) : aperçu, acceptation et refus par le jeton. L'inscription donne SENDER et TRAVELER à tout compte ;
 * {@code hasAnyRole} garde la porte ouverte à un compte qui n'aurait que l'un des deux (un magasinier n'a pas besoin
 * d'être voyageur). Le contrôle réel est dans le service (société, lien valide, KYC).
 * Drapeau {@code yadony.company.stores.enabled} éteint : les six endpoints répondent 404, avant toute lecture du
 * corps ou du jeton.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class InviteLinkController {

    private final InviteLinkService service;
    private final CompanyCaller caller;

    public InviteLinkController(InviteLinkService service, CompanyCaller caller) {
        this.service = service;
        this.caller = caller;
    }

    @PostMapping("/company/invite-links")
    @ResponseStatus(HttpStatus.CREATED)
    public InviteLinkResponse create(@AuthenticationPrincipal String firebaseUid,
                                     @RequestBody(required = false) InviteLinkRequest request) {
        caller.requireStoresEnabled();
        InviteLinkRequest body = request == null ? new InviteLinkRequest(null, null) : request;
        return service.create(caller.currentId(firebaseUid), body.role(), body.storeId());
    }

    @GetMapping("/company/invite-links")
    public List<ActiveInviteLinkResponse> list(@AuthenticationPrincipal String firebaseUid) {
        caller.requireStoresEnabled();
        return service.listActive(caller.currentId(firebaseUid));
    }

    @PostMapping("/company/invite-links/{linkId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        caller.requireStoresEnabled();
        service.revoke(caller.currentId(firebaseUid), linkId);
    }

    @GetMapping("/company/invite-links/by-token/{token}")
    public InviteLinkPreview preview(@AuthenticationPrincipal String firebaseUid, @PathVariable String token) {
        caller.requireStoresEnabled();
        caller.currentId(firebaseUid);
        return service.preview(token);
    }

    @PostMapping("/company/invite-links/by-token/{token}/accept")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void accept(@AuthenticationPrincipal String firebaseUid, @PathVariable String token) {
        caller.requireStoresEnabled();
        service.accept(caller.currentId(firebaseUid), token);
    }

    /**
     * Refus d'un lien par la personne invitée (connectée) : le lien, à usage unique, est révoqué. Idempotent, toujours
     * 204 (lien inconnu, mal formé, expiré, utilisé ou déjà révoqué compris : rien n'en est dit).
     */
    @PostMapping("/company/invite-links/by-token/{token}/refuse")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void refuse(@AuthenticationPrincipal String firebaseUid, @PathVariable String token) {
        caller.requireStoresEnabled();
        service.refuse(caller.currentId(firebaseUid), token);
    }
}

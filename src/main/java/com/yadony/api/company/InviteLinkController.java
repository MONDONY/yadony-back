package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyNotFoundException;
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
 * invitée (connectée) : aperçu et acceptation par le jeton. L'inscription donne SENDER et TRAVELER à tout compte ;
 * {@code hasAnyRole} garde la porte ouverte à un compte qui n'aurait que l'un des deux (un magasinier n'a pas besoin
 * d'être voyageur). Le contrôle réel est dans le service (société, lien valide, KYC).
 * Drapeau {@code yadony.company.stores.enabled} éteint : les cinq endpoints répondent 404, avant toute lecture du
 * corps ou du jeton.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class InviteLinkController {

    private final InviteLinkService service;
    private final UserRepository users;
    private final CompanyProperties properties;

    public InviteLinkController(InviteLinkService service, UserRepository users, CompanyProperties properties) {
        this.service = service;
        this.users = users;
        this.properties = properties;
    }

    @PostMapping("/company/invite-links")
    @ResponseStatus(HttpStatus.CREATED)
    public InviteLinkResponse create(@AuthenticationPrincipal String firebaseUid,
                                     @RequestBody(required = false) InviteLinkRequest request) {
        requireEnabled();
        InviteLinkRequest body = request == null ? new InviteLinkRequest(null, null) : request;
        return service.create(currentId(firebaseUid), body.role(), body.storeId());
    }

    @GetMapping("/company/invite-links")
    public List<ActiveInviteLinkResponse> list(@AuthenticationPrincipal String firebaseUid) {
        requireEnabled();
        return service.listActive(currentId(firebaseUid));
    }

    @PostMapping("/company/invite-links/{linkId}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        requireEnabled();
        service.revoke(currentId(firebaseUid), linkId);
    }

    @GetMapping("/company/invite-links/by-token/{token}")
    public InviteLinkPreview preview(@AuthenticationPrincipal String firebaseUid, @PathVariable String token) {
        requireEnabled();
        currentId(firebaseUid);
        return service.preview(token);
    }

    @PostMapping("/company/invite-links/by-token/{token}/accept")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void accept(@AuthenticationPrincipal String firebaseUid, @PathVariable String token) {
        requireEnabled();
        service.accept(currentId(firebaseUid), token);
    }

    private void requireEnabled() {
        if (!properties.storesEnabled()) {
            throw StoreRules.storeNotFound();
        }
    }

    private UUID currentId(String firebaseUid) {
        return users.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyNotFoundException.localized("problem.kyc.user-not-found")).getId();
    }
}

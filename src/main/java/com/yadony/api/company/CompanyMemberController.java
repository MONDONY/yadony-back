package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.company.dto.ChangeStoreRequest;
import com.yadony.api.company.dto.CompanyMemberResponse;
import com.yadony.api.company.dto.InvitationResponse;
import com.yadony.api.company.dto.InviteRequest;
import com.yadony.api.company.dto.MemberActivityResponse;
import com.yadony.api.company.dto.MembershipResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * Équipe d'une société : côté société (/company/members) et côté membre (invitations, départ, appartenances).
 * L'inscription donne SENDER et TRAVELER à tout compte ; {@code hasAnyRole} garde la porte ouverte à un compte qui
 * n'aurait que l'un des deux (un magasinier n'a pas besoin d'être voyageur). Le contrôle réel est le lien d'équipe.
 * Drapeau {@code yadony.company.stores.enabled} éteint : inviter un magasinier et changer le magasin d'un lien
 * répondent 404, comme un magasin introuvable.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class CompanyMemberController {

    private final CompanyMemberService service;
    private final UserRepository users;
    private final CompanyProperties properties;
    private final MemberActivityQuery activity;

    public CompanyMemberController(CompanyMemberService service, UserRepository users,
                                   CompanyProperties properties, MemberActivityQuery activity) {
        this.service = service;
        this.users = users;
        this.properties = properties;
        this.activity = activity;
    }

    @GetMapping("/company/members")
    public List<CompanyMemberResponse> members(@AuthenticationPrincipal String firebaseUid) {
        return service.listForCompany(currentId(firebaseUid));
    }

    @PostMapping("/company/members")
    @ResponseStatus(HttpStatus.CREATED)
    public CompanyMemberResponse invite(@AuthenticationPrincipal String firebaseUid,
                                        @Valid @RequestBody InviteRequest request) {
        if (request.role() == CompanyMemberRole.STOREKEEPER) {
            requireStoresEnabled();
        }
        return service.invite(currentId(firebaseUid), request.username(), request.role(), request.storeId());
    }

    @PutMapping("/company/members/{linkId}/store")
    public CompanyMemberResponse changeStore(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId,
                                             @RequestBody ChangeStoreRequest request) {
        requireStoresEnabled();
        return service.changeStore(currentId(firebaseUid), linkId, request.storeId());
    }

    /**
     * Activités d'un membre (écran 11) : ses étapes du suivi sur les trajets de la société, les plus récentes
     * d'abord, 100 par page au plus. Lien d'une autre société ou inconnu : 404 ; lien de magasinier drapeau éteint :
     * 404.
     */
    @GetMapping("/company/members/{linkId}/activity")
    public PageResponse<MemberActivityResponse> activity(@AuthenticationPrincipal String firebaseUid,
                                                         @PathVariable UUID linkId,
                                                         @RequestParam(defaultValue = "0") int page,
                                                         @RequestParam(defaultValue = "50") int size) {
        return activity.activity(currentId(firebaseUid), linkId, page, size);
    }

    @PostMapping("/company/members/{linkId}/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.confirm(currentId(firebaseUid), linkId);
    }

    @PostMapping("/company/members/{linkId}/reject")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reject(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.reject(currentId(firebaseUid), linkId);
    }

    @GetMapping("/me/memberships")
    public List<MembershipResponse> memberships(@AuthenticationPrincipal String firebaseUid) {
        return service.membershipsOf(currentId(firebaseUid));
    }

    @DeleteMapping("/company/members/{linkId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.remove(currentId(firebaseUid), linkId);
    }

    @GetMapping("/company/invitations")
    public List<InvitationResponse> invitations(@AuthenticationPrincipal String firebaseUid) {
        return service.invitationsFor(currentId(firebaseUid));
    }

    @PostMapping("/company/invitations/{linkId}/accept")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void accept(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.respond(currentId(firebaseUid), linkId, true);
    }

    @PostMapping("/company/invitations/{linkId}/refuse")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void refuse(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.respond(currentId(firebaseUid), linkId, false);
    }

    @PostMapping("/company/memberships/{linkId}/leave")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID linkId) {
        service.leave(currentId(firebaseUid), linkId);
    }

    private void requireStoresEnabled() {
        if (!properties.storesEnabled()) {
            throw StoreRules.storeNotFound();
        }
    }

    private UUID currentId(String firebaseUid) {
        return users.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyNotFoundException.localized("problem.kyc.user-not-found")).getId();
    }
}

package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.company.dto.CompanyMemberResponse;
import com.yadony.api.company.dto.InvitationResponse;
import com.yadony.api.company.dto.InviteRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** Équipe « Mes voyageurs » : côté société (/company/members) et côté voyageur (invitations, départ). */
@RestController
@PreAuthorize("hasRole('TRAVELER')")
public class CompanyMemberController {

    private final CompanyMemberService service;
    private final UserRepository users;

    public CompanyMemberController(CompanyMemberService service, UserRepository users) {
        this.service = service;
        this.users = users;
    }

    @GetMapping("/company/members")
    public List<CompanyMemberResponse> members(@AuthenticationPrincipal String firebaseUid) {
        return service.listForCompany(currentId(firebaseUid));
    }

    @PostMapping("/company/members")
    @ResponseStatus(HttpStatus.CREATED)
    public CompanyMemberResponse invite(@AuthenticationPrincipal String firebaseUid,
                                        @Valid @RequestBody InviteRequest request) {
        return service.invite(currentId(firebaseUid), request.username());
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

    private UUID currentId(String firebaseUid) {
        return users.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyNotFoundException.localized("problem.kyc.user-not-found")).getId();
    }
}

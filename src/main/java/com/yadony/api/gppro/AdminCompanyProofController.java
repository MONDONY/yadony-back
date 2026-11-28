package com.yadony.api.gppro;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.gppro.dto.AdminCompanyProofRow;
import com.yadony.api.gppro.dto.CompanyProofDecisionRequest;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Revue des justificatifs de société, dans le poste de revue GP Pro (permission existante {@code GP_PRO_REVIEW}).
 * Chaque méthode re-déclare {@code hasRole('ADMIN')} : une {@code @PreAuthorize} de méthode remplace celle de la
 * classe, elle ne s'y ajoute pas.
 */
@RestController
@RequestMapping("/admin/gp-pro/company-proofs")
@PreAuthorize("hasRole('ADMIN')")
public class AdminCompanyProofController {

    private final CompanyProofService service;

    public AdminCompanyProofController(CompanyProofService service) {
        this.service = service;
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @GetMapping
    public Page<AdminCompanyProofRow> list(
            @RequestParam(defaultValue = "PENDING") CompanyProofStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.list(status, page, size);
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @PostMapping("/{id}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void decide(@PathVariable UUID id, @RequestBody @Valid CompanyProofDecisionRequest request,
                       Authentication authentication) {
        UUID adminId = AdminPrincipal.requireAdminId(authentication);
        if (Boolean.TRUE.equals(request.accept())) {
            service.accept(id, adminId);
        } else {
            service.refuse(id, adminId, request.reason());
        }
    }

    /** Rappel immédiat à la société depuis sa fiche (même texte que la relance hebdomadaire). */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @PostMapping("/remind/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remind(@PathVariable UUID userId, Authentication authentication) {
        service.remindNow(userId, AdminPrincipal.requireAdminId(authentication));
    }
}

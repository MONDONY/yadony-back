package com.yadony.api.vitrine;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.vitrine.dto.AdminVitrinePosterRow;
import com.yadony.api.vitrine.dto.PosterRejectRequest;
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
 * File « Affiches à vérifier ». Même garde que la file GP Pro ; chaque méthode re-déclare la garde : une
 * {@code @PreAuthorize} de méthode remplace celle de la classe, elle ne s'y ajoute pas.
 */
@RestController
@RequestMapping("/admin/vitrine")
@PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
public class AdminVitrineController {

    private final VitrineAdminService service;

    public AdminVitrineController(VitrineAdminService service) {
        this.service = service;
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @GetMapping("/posters")
    public Page<AdminVitrinePosterRow> list(
            @RequestParam(defaultValue = "PENDING") VitrinePosterStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.list(status, page, size);
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @PostMapping("/posters/{id}/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void approve(@PathVariable UUID id, Authentication authentication) {
        service.approve(id, AdminPrincipal.requireAdminId(authentication));
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('GP_PRO_REVIEW')")
    @PostMapping("/posters/{id}/reject")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void reject(@PathVariable UUID id, @RequestBody @Valid PosterRejectRequest request,
                       Authentication authentication) {
        service.reject(id, AdminPrincipal.requireAdminId(authentication), request.reason());
    }
}

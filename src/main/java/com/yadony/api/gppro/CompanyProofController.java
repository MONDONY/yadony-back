package com.yadony.api.gppro;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.gppro.dto.CompanyProofRequest;
import com.yadony.api.gppro.dto.GpProStatusResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Dépôt du justificatif de société par la société (un voyageur GP Pro). */
@RestController
@RequestMapping("/gp-pro/company-proof")
@PreAuthorize("hasRole('TRAVELER')")
public class CompanyProofController {

    private final CompanyProofService service;

    public CompanyProofController(CompanyProofService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public GpProStatusResponse submit(@AuthenticationPrincipal String firebaseUid,
                                      @Valid @RequestBody CompanyProofRequest request) {
        if (firebaseUid == null || firebaseUid.isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized", "problem.auth.token-required");
        }
        return service.submit(firebaseUid, request);
    }
}

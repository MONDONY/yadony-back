package com.yadony.api.gppro;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.gppro.dto.GpProApplyRequest;
import com.yadony.api.gppro.dto.GpProAttachDocumentsRequest;
import com.yadony.api.gppro.dto.GpProStatusResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/gp-pro")
public class GpProController {

    private final GpProApplicationService service;
    private final CompanyProofService companyProofs;

    public GpProController(GpProApplicationService service, CompanyProofService companyProofs) {
        this.service = service;
        this.companyProofs = companyProofs;
    }

    /** Statut GP Pro, avec l'état du justificatif de société exigé avant le premier versement. */
    @GetMapping("/me")
    public GpProStatusResponse me(@AuthenticationPrincipal String firebaseUid) {
        String uid = requireUid(firebaseUid);
        return companyProofs.withCompanyProofState(uid, service.status(uid));
    }

    @PostMapping("/applications")
    @ResponseStatus(HttpStatus.CREATED)
    public GpProStatusResponse apply(@AuthenticationPrincipal String firebaseUid,
                                     @Valid @RequestBody GpProApplyRequest request) {
        return service.apply(requireUid(firebaseUid), request);
    }

    @PostMapping("/applications/current/documents")
    public GpProStatusResponse attachDocuments(@AuthenticationPrincipal String firebaseUid,
                                               @Valid @RequestBody GpProAttachDocumentsRequest request) {
        return service.attachDocuments(requireUid(firebaseUid), request);
    }

    /** Sortie en un clic : le voyageur quitte le statut GP Pro (retire le badge et la demande ouverte). */
    @PostMapping("/resign")
    public GpProStatusResponse resign(@AuthenticationPrincipal String firebaseUid) {
        return service.resign(requireUid(firebaseUid));
    }

    @DeleteMapping("/applications/current")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@AuthenticationPrincipal String firebaseUid) {
        service.cancel(requireUid(firebaseUid));
    }

    private static String requireUid(String firebaseUid) {
        if (firebaseUid == null || firebaseUid.isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized", "problem.auth.token-required");
        }
        return firebaseUid;
    }
}

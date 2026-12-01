package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.company.dto.StoreRequest;
import com.yadony.api.company.dto.StoreResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Magasins d'une société ({@code /company/stores}). L'inscription donne SENDER et TRAVELER à tout compte ;
 * {@code hasAnyRole} garde la porte ouverte à un compte qui n'aurait que l'un des deux. Le contrôle réel est
 * « être une société », dans le service.
 * Drapeau {@code yadony.company.stores.enabled} éteint : les quatre endpoints répondent 404, comme un introuvable.
 *
 * <p>Le corps est validé à la main APRÈS le contrôle du drapeau : avec {@code @Valid}, Spring valide le corps avant
 * d'entrer dans la méthode, et un corps incomplet répondrait 422 au lieu de 404 quand le drapeau est éteint.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class StoreController {

    private final StoreService service;
    private final UserRepository users;
    private final CompanyProperties properties;
    private final Validator validator;

    public StoreController(StoreService service, UserRepository users, CompanyProperties properties,
                           Validator validator) {
        this.service = service;
        this.users = users;
        this.properties = properties;
        this.validator = validator;
    }

    @GetMapping("/company/stores")
    public List<StoreResponse> list(@AuthenticationPrincipal String firebaseUid) {
        requireEnabled();
        return service.listForCompany(currentId(firebaseUid));
    }

    @PostMapping("/company/stores")
    @ResponseStatus(HttpStatus.CREATED)
    public StoreResponse create(@AuthenticationPrincipal String firebaseUid, @RequestBody StoreRequest request) {
        requireEnabled();
        validate(request);
        return service.create(currentId(firebaseUid), request);
    }

    @PutMapping("/company/stores/{id}")
    public StoreResponse update(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID id,
                                @RequestBody StoreRequest request) {
        requireEnabled();
        validate(request);
        return service.update(currentId(firebaseUid), id, request);
    }

    @PostMapping("/company/stores/{id}/archive")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void archive(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID id) {
        requireEnabled();
        service.archive(currentId(firebaseUid), id);
    }

    private void requireEnabled() {
        if (!properties.storesEnabled()) {
            throw StoreRules.storeNotFound();
        }
    }

    private void validate(StoreRequest request) {
        Set<ConstraintViolation<StoreRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }
    }

    private UUID currentId(String firebaseUid) {
        return users.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyNotFoundException.localized("problem.kyc.user-not-found")).getId();
    }
}

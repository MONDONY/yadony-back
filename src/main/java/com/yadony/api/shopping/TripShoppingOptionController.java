package com.yadony.api.shopping;

import com.yadony.api.shopping.dto.TripShoppingOptionRequest;
import com.yadony.api.shopping.dto.TripShoppingOptionResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** « Je reçois des achats en ligne » sur un trajet, lue et réglée par son seul voyageur. */
@RestController
@RequestMapping("/announcements")
@PreAuthorize("hasRole('TRAVELER')")
public class TripShoppingOptionController {

    private final TripShoppingOptionService service;

    public TripShoppingOptionController(TripShoppingOptionService service) {
        this.service = service;
    }

    @GetMapping("/{id}/shopping-option")
    public TripShoppingOptionResponse get(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID id) {
        return service.get(id, firebaseUid);
    }

    @PutMapping("/{id}/shopping-option")
    public TripShoppingOptionResponse save(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID id,
                                           @Valid @RequestBody TripShoppingOptionRequest request) {
        return service.save(id, firebaseUid, request);
    }

    /** Dernier réglage, proposé à la publication du trajet suivant ; 204 si le voyageur n'a jamais réglé l'option. */
    @GetMapping("/shopping-option/last")
    public ResponseEntity<TripShoppingOptionResponse> last(@AuthenticationPrincipal String firebaseUid) {
        return service.last(firebaseUid).map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }
}

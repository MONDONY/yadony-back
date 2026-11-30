package com.yadony.api.company;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.PageResponse;
import com.yadony.api.common.YadonyNotFoundException;
import com.yadony.api.company.dto.StoreParcelResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * « Colis du magasin » ({@code GET /company/stores/{storeId}/parcels?tab=TO_RECEIVE|TO_DELIVER&q=&page=&size=}),
 * pour le magasinier du magasin ou la société. Un magasinier n'a pas le rôle TRAVELER (point tranché 4) :
 * {@code hasAnyRole('SENDER','TRAVELER')}, le contrôle réel est dans {@link StoreParcelQuery}. Pages de 100 colis
 * au plus. Drapeau {@code yadony.company.stores.enabled} éteint : 404.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class StoreParcelController {

    private final StoreParcelQuery query;
    private final UserRepository users;

    public StoreParcelController(StoreParcelQuery query, UserRepository users) {
        this.query = query;
        this.users = users;
    }

    @GetMapping("/company/stores/{storeId}/parcels")
    public PageResponse<StoreParcelResponse> parcels(@AuthenticationPrincipal String firebaseUid,
                                                     @PathVariable UUID storeId,
                                                     @RequestParam StoreParcelTab tab,
                                                     @RequestParam(required = false) String q,
                                                     @RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "50") int size) {
        UUID callerId = users.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyNotFoundException.localized("problem.kyc.user-not-found")).getId();
        return query.list(callerId, storeId, tab, q, page, size);
    }
}

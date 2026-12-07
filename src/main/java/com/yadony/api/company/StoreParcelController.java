package com.yadony.api.company;

import com.yadony.api.common.PageResponse;
import com.yadony.api.company.dto.StoreJournalEntry;
import com.yadony.api.company.dto.StoreLookupRequest;
import com.yadony.api.company.dto.StoreLookupResponse;
import com.yadony.api.company.dto.StoreParcelResponse;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * « Colis du magasin » ({@code GET /company/stores/{storeId}/parcels?tab=TO_RECEIVE|TO_DELIVER&q=&page=&size=}), recherche
 * unique ({@code POST .../lookup}) et journal du jour ({@code .../journal?date=}) du guichet,
 * pour le magasinier du magasin ou la société. Un magasinier n'a pas le rôle TRAVELER (point tranché 4) :
 * {@code hasAnyRole('SENDER','TRAVELER')}, le contrôle réel est dans {@link StoreParcelQuery}. Pages de 100 colis
 * au plus. Drapeau {@code yadony.company.stores.enabled} éteint : 404.
 */
@RestController
@PreAuthorize("hasAnyRole('SENDER','TRAVELER')")
public class StoreParcelController {

    private final StoreParcelQuery query;
    private final StoreLookupService lookupService;
    private final StoreJournalService journalService;
    private final CompanyCaller caller;

    public StoreParcelController(StoreParcelQuery query, StoreLookupService lookupService,
                                 StoreJournalService journalService, CompanyCaller caller) {
        this.query = query;
        this.lookupService = lookupService;
        this.journalService = journalService;
        this.caller = caller;
    }

    @GetMapping("/company/stores/{storeId}/parcels")
    public PageResponse<StoreParcelResponse> parcels(@AuthenticationPrincipal String firebaseUid,
                                                     @PathVariable UUID storeId,
                                                     @RequestParam StoreParcelTab tab,
                                                     @RequestParam(required = false) String q,
                                                     @RequestParam(defaultValue = "false") boolean includeExternal,
                                                     @RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "50") int size) {
        return query.list(caller.currentId(firebaseUid), storeId, tab, q, includeExternal, page, size);
    }

    /**
     * Recherche unique du guichet : n'importe quelle saisie (numéro DON, URL du QR d'un colis Yadony, URL {@code /c/...}
     * d'un colis hors Yadony) rend {@code FOUND}, {@code OTHER_STORE} ou {@code NOT_FOUND} (200 dans les trois cas, jamais
     * 404 pour un colis inconnu). POST avec le corps {@code {"q": "..."}} (2048 caractères au plus, 422 au-delà) : l'URL
     * d'un colis hors Yadony porte un jeton secret qui ne doit pas finir dans les journaux d'accès. 403
     * {@code wrong-store}, 404 {@code store-not-found} drapeau éteint, 429 au-delà de {@code RateLimitRule#STORE_LOOKUP}.
     */
    @PostMapping("/company/stores/{storeId}/lookup")
    public StoreLookupResponse lookup(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID storeId,
                                      @Valid @RequestBody StoreLookupRequest request) {
        return lookupService.lookup(caller.currentId(firebaseUid), storeId, request.q());
    }

    /**
     * Journal du jour du magasin : les gestes faits à ce magasin (colis Yadony et hors Yadony), du plus récent au plus
     * ancien, 500 au plus. {@code date} (YYYY-MM-DD, facultative) : le jour du fuseau du magasin, aujourd'hui par
     * défaut ; une date mal écrite : 400. 403 {@code wrong-store}, 404 {@code store-not-found} drapeau éteint.
     */
    @GetMapping("/company/stores/{storeId}/journal")
    public List<StoreJournalEntry> journal(@AuthenticationPrincipal String firebaseUid, @PathVariable UUID storeId,
                                           @RequestParam(required = false)
                                           @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return journalService.journal(caller.currentId(firebaseUid), storeId, date);
    }

    /**
     * Lien {@code wa.me} « Prévenir par WhatsApp » d'un colis arrivé (spec §6, écran 18), tracé dans {@code audit_log}.
     * 403 {@code wrong-store}, 422 {@code recipient-not-notifiable}, 404 drapeau éteint.
     */
    @GetMapping("/company/stores/{storeId}/parcels/{bidId}/notify-link")
    public StoreParcelQuery.NotifyLink notifyLink(@AuthenticationPrincipal String firebaseUid,
                                                  @PathVariable UUID storeId, @PathVariable UUID bidId) {
        return query.notifyLink(caller.currentId(firebaseUid), storeId, bidId);
    }
}

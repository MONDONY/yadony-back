package com.yadony.api.requests.controller;

import com.yadony.api.requests.dto.PackageRequestAuthorSearchResponse;
import com.yadony.api.requests.service.PackageRequestAuthorSearchService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Recherche des auteurs de demandes d'envoi par leur nom ({@code GET /package-requests/authors/search?q=}), pour le
 * mode « Je voyage » de la recherche.
 *
 * <p>Mêmes rôles que la recherche de colis ({@code GET /package-requests}) : voyageur ou invité. Chemin listé dans la
 * liste blanche des invités de {@code SecurityConfig}. Débit borné par compte
 * ({@code RateLimitRule.NAME_SEARCH}) en plus de la limite par IP de nginx.
 */
@RestController
@RequestMapping("/package-requests/authors")
public class PackageRequestAuthorSearchController {

    private final PackageRequestAuthorSearchService searchService;

    public PackageRequestAuthorSearchController(PackageRequestAuthorSearchService searchService) {
        this.searchService = searchService;
    }

    @PreAuthorize("hasAnyRole('TRAVELER', 'GUEST')")
    @GetMapping("/search")
    public ResponseEntity<PackageRequestAuthorSearchResponse> search(
            @RequestParam(name = "q", required = false) String q, Authentication authentication) {
        return ResponseEntity.ok(searchService.search(authentication.getName(), q));
    }
}

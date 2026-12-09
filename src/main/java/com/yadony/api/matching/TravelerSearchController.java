package com.yadony.api.matching;

import com.yadony.api.matching.dto.TravelerSearchResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Recherche de voyageurs par leur nom ({@code GET /travelers/search?q=}), pour le champ unique de l'écran de
 * recherche de l'app (mode « J'envoie »).
 *
 * <p>Ouverte aux invités comme la recherche de trajets et les suggestions de villes : chemin listé dans la liste
 * blanche des invités de {@code SecurityConfig}, rôle {@code GUEST} ajouté ici. Débit borné par compte
 * ({@code RateLimitRule.NAME_SEARCH}) en plus de la limite par IP de nginx.
 */
@RestController
@RequestMapping("/travelers")
public class TravelerSearchController {

    private final TravelerSearchService searchService;

    public TravelerSearchController(TravelerSearchService searchService) {
        this.searchService = searchService;
    }

    @PreAuthorize("hasAnyRole('GUEST', 'SENDER', 'TRAVELER')")
    @GetMapping("/search")
    public ResponseEntity<TravelerSearchResponse> search(@RequestParam(name = "q", required = false) String q,
                                                         Authentication authentication) {
        return ResponseEntity.ok(searchService.search(authentication.getName(), q));
    }
}

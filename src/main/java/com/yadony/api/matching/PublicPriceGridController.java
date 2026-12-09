package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.matching.dto.PublicPriceGridResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Prix par article d'un GP Pro, lus sur son profil (onglet Prix). Le chemin
 * {@code /travelers/me/price-grid}, plus précis, reste celui du voyageur qui édite sa grille.
 */
@RestController
public class PublicPriceGridController {

    private final PublicPriceGridService publicPriceGridService;
    private final UserRepository userRepository;

    public PublicPriceGridController(PublicPriceGridService publicPriceGridService, UserRepository userRepository) {
        this.publicPriceGridService = publicPriceGridService;
        this.userRepository = userRepository;
    }

    @GetMapping("/travelers/{travelerId}/price-grid")
    @PreAuthorize("hasAnyRole('SENDER', 'TRAVELER')")
    public ResponseEntity<PublicPriceGridResponse> publicGrid(@PathVariable UUID travelerId) {
        return ResponseEntity.ok(publicPriceGridService.getPublicGrid(travelerId, viewerUserIdOrNull()));
    }

    /** Même résolution tolérante que {@code ProfilePublicController} : un viewer inconnu n'a bloqué personne. */
    private UUID viewerUserIdOrNull() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof String uid)
                || "anonymousUser".equals(uid)) {
            return null;
        }
        return userRepository.findByFirebaseUid(uid).map(UserEntity::getId).orElse(null);
    }
}

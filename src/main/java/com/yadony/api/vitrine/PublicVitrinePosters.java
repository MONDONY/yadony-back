package com.yadony.api.vitrine;

import com.yadony.api.auth.PublicPosterPort;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.StorageService;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/** Seule l'affiche {@code APPROVED} d'un GP Pro sort sur son profil public : jamais une affiche en attente. */
@Component
public class PublicVitrinePosters implements PublicPosterPort {

    private final VitrinePosterRepository posters;
    private final UserRepository users;
    private final StorageService storage;

    public PublicVitrinePosters(VitrinePosterRepository posters, UserRepository users, StorageService storage) {
        this.posters = posters;
        this.users = users;
        this.storage = storage;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PublicPoster> approvedPoster(UUID userId) {
        if (!users.findById(userId).map(UserEntity::isGpPro).orElse(false)) {
            return Optional.empty();
        }
        return posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)
                .map(p -> new PublicPoster(storage.avatarUrl(p.getStorageKey()), p.getFocalY().doubleValue()));
    }
}

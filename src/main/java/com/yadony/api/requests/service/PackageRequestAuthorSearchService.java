package com.yadony.api.requests.service;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.PersonNameSearch;
import com.yadony.api.common.StorageService;
import com.yadony.api.requests.dto.PackageRequestAuthorSearchResponse;
import com.yadony.api.requests.dto.PackageRequestAuthorSearchResponse.OpenRequest;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.repository.PackageRequestAuthorSearchReadModel;
import com.yadony.api.requests.repository.PackageRequestRepository;
import com.yadony.api.requests.specification.PackageRequestSpecifications;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Recherche des auteurs de demandes d'envoi par leur nom, pour le champ de recherche de l'app (mode « Je voyage »).
 *
 * <p>Mêmes règles que la recherche de voyageurs ({@link PersonNameSearch}) : saisie trop courte, liste vide sans
 * lecture en base ; seulement les auteurs d'au moins une demande en ligne, au sens exact de la recherche de colis
 * ({@link PackageRequestSpecifications#openOnly()}) ; comptes actifs seulement, jamais l'appelant ni un compte bloqué
 * dans un sens ou dans l'autre ({@link BlockVisibility}) ; {@value PersonNameSearch#MAX_RESULTS} auteurs au plus,
 * chacun avec ses {@value PackageRequestAuthorSearchResponse#MAX_OPEN_REQUESTS} demandes ouvertes, par date souhaitée.
 */
@Service
public class PackageRequestAuthorSearchService {

    /** Par date souhaitée, une demande sans date (flexible) en dernier, puis par identifiant pour un ordre stable. */
    static final Comparator<PackageRequestEntity> BY_DESIRED_DATE = Comparator
            .comparing(PackageRequestEntity::getDesiredDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(PackageRequestEntity::getId);

    private final PackageRequestAuthorSearchReadModel readModel;
    private final PackageRequestRepository packageRequestRepository;
    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final StorageService storageService;

    public PackageRequestAuthorSearchService(PackageRequestAuthorSearchReadModel readModel,
                                             PackageRequestRepository packageRequestRepository,
                                             UserRepository userRepository, BlockVisibility blockVisibility,
                                             StorageService storageService) {
        this.readModel = readModel;
        this.packageRequestRepository = packageRequestRepository;
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.storageService = storageService;
    }

    @Transactional(readOnly = true)
    public PackageRequestAuthorSearchResponse search(String firebaseUid, String rawQuery) {
        String query = PersonNameSearch.normalize(rawQuery);
        if (PersonNameSearch.tooShort(query)) {
            return PackageRequestAuthorSearchResponse.empty();
        }
        UUID viewerId = firebaseUid == null ? null
                : userRepository.findByFirebaseUid(firebaseUid).map(UserEntity::getId).orElse(null);
        Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(viewerId);

        List<PackageRequestAuthorSearchReadModel.Candidate> candidates =
                readModel.findAuthors(query, viewerId, hidden, PersonNameSearch.MAX_RESULTS);
        if (candidates.isEmpty()) {
            return PackageRequestAuthorSearchResponse.empty();
        }
        List<UUID> ids = candidates.stream().map(PackageRequestAuthorSearchReadModel.Candidate::userId).toList();
        Map<UUID, UserEntity> users = userRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));
        // La Specification de la recherche de colis fait foi : un auteur sans demande qu'elle retienne est écarté.
        Map<UUID, List<PackageRequestEntity>> requests = new LinkedHashMap<>();
        packageRequestRepository.findAll(PackageRequestSpecifications.openOnly()
                        .and(PackageRequestSpecifications.senderIdIn(ids))).stream()
                .sorted(BY_DESIRED_DATE)
                .forEach(r -> requests.computeIfAbsent(r.getSenderId(), k -> new ArrayList<>()).add(r));

        List<PackageRequestAuthorSearchResponse.Result> results = new ArrayList<>(candidates.size());
        for (UUID id : ids) {
            UserEntity user = users.get(id);
            List<PackageRequestEntity> open = requests.get(id);
            if (user != null && open != null) {
                results.add(toResult(user, open));
            }
        }
        return new PackageRequestAuthorSearchResponse(results);
    }

    private PackageRequestAuthorSearchResponse.Result toResult(UserEntity user, List<PackageRequestEntity> open) {
        List<OpenRequest> openRequests = open.stream()
                .limit(PackageRequestAuthorSearchResponse.MAX_OPEN_REQUESTS)
                .map(r -> new OpenRequest(r.getId(), r.getDepartureCity(), r.getArrivalCity(), r.getDesiredDate()))
                .toList();
        return new PackageRequestAuthorSearchResponse.Result(
                user.getId(),
                user.publicDisplayName(),
                user.getUsername(),
                storageService.avatarUrl(user.getAvatarUrl()),
                user.getAverageRating(),
                user.getRatingCount(),
                user.getKycStatus() == KycStatus.VERIFIED,
                open.size(),
                openRequests);
    }
}

package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.PersonNameSearch;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.dto.TravelerSearchResponse;
import com.yadony.api.matching.dto.TravelerSearchResponse.NextRoute;
import com.yadony.api.matching.dto.TravelerSearchResponse.OpenTrip;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Recherche de voyageurs par leur nom, pour le champ de recherche de l'app (mode « J'envoie »).
 *
 * <p>Règles (voir aussi {@link PersonNameSearch}) :
 * <ul>
 *   <li>saisie de moins de {@value PersonNameSearch#MIN_QUERY_LENGTH} caractères après nettoyage : liste vide sans
 *       aucune lecture en base ;</li>
 *   <li>seulement des voyageurs qui ont au moins un trajet ouvert, au sens exact de la recherche de trajets
 *       ({@link AnnouncementSpecification#openInSearch}) : un compte sans trajet en ligne, GP Pro compris, n'apparaît
 *       jamais ;</li>
 *   <li>comptes actifs seulement ; jamais l'appelant, jamais un compte bloqué dans un sens ou dans l'autre
 *       ({@link BlockVisibility}) ;</li>
 *   <li>{@value PersonNameSearch#MAX_RESULTS} voyageurs au plus, chacun avec ses
 *       {@value TravelerSearchResponse#MAX_OPEN_TRIPS} trajets ouverts les plus proches ; rien de plus qu'une carte
 *       de trajet.</li>
 * </ul>
 */
@Service
public class TravelerSearchService {

    private static final Sort BY_DEPARTURE = Sort.by(Sort.Order.asc("departureDate"), Sort.Order.asc("id"));

    private final TravelerSearchReadModel readModel;
    private final AnnouncementRepository announcementRepository;
    private final UserRepository userRepository;
    private final BlockVisibility blockVisibility;
    private final StorageService storageService;
    private final Clock clock;

    public TravelerSearchService(TravelerSearchReadModel readModel, AnnouncementRepository announcementRepository,
                                 UserRepository userRepository, BlockVisibility blockVisibility,
                                 StorageService storageService, Clock clock) {
        this.readModel = readModel;
        this.announcementRepository = announcementRepository;
        this.userRepository = userRepository;
        this.blockVisibility = blockVisibility;
        this.storageService = storageService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public TravelerSearchResponse search(String firebaseUid, String rawQuery) {
        String query = PersonNameSearch.normalize(rawQuery);
        if (PersonNameSearch.tooShort(query)) {
            return TravelerSearchResponse.empty();
        }
        UUID viewerId = firebaseUid == null ? null
                : userRepository.findByFirebaseUid(firebaseUid).map(UserEntity::getId).orElse(null);
        Set<UUID> hidden = blockVisibility.hiddenUserIdsFor(viewerId);
        LocalDate today = LocalDate.now(clock);
        LocalDateTime now = LocalDateTime.now(clock);

        List<TravelerSearchReadModel.Candidate> candidates =
                readModel.findTravelers(query, viewerId, hidden, today, now, PersonNameSearch.MAX_RESULTS);
        if (candidates.isEmpty()) {
            return TravelerSearchResponse.empty();
        }
        List<UUID> ids = candidates.stream().map(TravelerSearchReadModel.Candidate::travelerId).toList();
        Map<UUID, UserEntity> users = userRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));
        // La Specification de la recherche de trajets fait foi : un voyageur sans trajet qu'elle retienne est écarté.
        Map<UUID, List<AnnouncementEntity>> trips = new LinkedHashMap<>();
        for (AnnouncementEntity trip : announcementRepository.findAll(
                AnnouncementSpecification.openInSearch(today, now)
                        .and(AnnouncementSpecification.travelerIdIn(ids)), BY_DEPARTURE)) {
            trips.computeIfAbsent(trip.getTravelerId(), k -> new ArrayList<>()).add(trip);
        }

        List<TravelerSearchResponse.Result> results = new ArrayList<>(candidates.size());
        for (UUID id : ids) {
            UserEntity user = users.get(id);
            List<AnnouncementEntity> open = trips.get(id);
            if (user != null && open != null) {
                results.add(toResult(user, open));
            }
        }
        return new TravelerSearchResponse(results);
    }

    private TravelerSearchResponse.Result toResult(UserEntity user, List<AnnouncementEntity> open) {
        AnnouncementEntity next = open.get(0);
        List<OpenTrip> openTrips = open.stream()
                .limit(TravelerSearchResponse.MAX_OPEN_TRIPS)
                .map(a -> new OpenTrip(a.getId(), a.getDepartureCity(), a.getArrivalCity(), a.getDepartureDate()))
                .toList();
        return new TravelerSearchResponse.Result(
                user.getId(),
                user.publicDisplayName(),
                user.getUsername(),
                storageService.avatarUrl(user.getAvatarUrl()),
                user.getAverageRating(),
                user.getRatingCount(),
                open.size(),
                user.isGpPro(),
                user.getKycStatus() == KycStatus.VERIFIED,
                new NextRoute(next.getDepartureCity(), next.getArrivalCity(), next.getDepartureDate()),
                openTrips);
    }
}

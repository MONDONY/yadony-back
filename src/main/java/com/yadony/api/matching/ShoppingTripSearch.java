package com.yadony.api.matching;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingTripsResponse;
import com.yadony.api.matching.dto.TripSearchPageResponse;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/**
 * Trajets compatibles avec une commande en ligne ({@code GET /announcements/shopping-trips}, lot 3 shopping) : ceux
 * sur lesquels la proposition de l'expéditeur réussira, et seulement eux.
 *
 * <p>La date de livraison chez le voyageur vient du port {@link ShoppingGate} (fenêtre des boutiques, plancher, date
 * figée d'une boutique lente) ; le premier départ accepté est cette date + la marge de la création
 * ({@link ShoppingGate#minDaysBeforeDeparture()}) : un trajet qui part avant n'est jamais listé. Filtres : ouvert dans
 * la recherche (réservable, visible, remise non close, pas encore parti), avion, sans magasin de départ, places
 * restantes, parti du pays de livraison de la boutique la plus lente, arrivé dans le pays demandé (sinon celui du
 * lecteur, sinon aucun filtre), payable par carte ou mobile money (jamais espèces seules), ni bloqué ni le sien.
 */
@Service
public class ShoppingTripSearch {

    /** Boutiques d'une même commande : au plus. */
    static final int MAX_MERCHANTS = 10;
    /** Taille de page maximale. */
    static final int MAX_PAGE_SIZE = 50;

    private final ShoppingGate shoppingGate;
    private final AnnouncementRepository announcementRepository;
    private final AnnouncementService announcementService;
    private final UserRepository userRepository;
    private Clock clock = Clock.systemUTC();

    public ShoppingTripSearch(ShoppingGate shoppingGate, AnnouncementRepository announcementRepository,
                              AnnouncementService announcementService, UserRepository userRepository) {
        this.shoppingGate = shoppingGate;
        this.announcementRepository = announcementRepository;
        this.announcementService = announcementService;
        this.userRepository = userRepository;
    }

    /** Horloge des tests ({@code today} figé). */
    void setClock(Clock clock) {
        this.clock = clock;
    }

    /** Lecteur identifié par son compte Firebase : son id et son pays (destination par défaut). */
    @Transactional(readOnly = true)
    public ShoppingTripsResponse search(String viewerFirebaseUid, List<String> merchantCodes, LocalDate deliveryDate,
                                        String arrivalCountry, int page, int size) {
        UserEntity viewer = viewerFirebaseUid == null ? null
                : userRepository.findByFirebaseUid(viewerFirebaseUid).orElse(null);
        return search(viewer == null ? null : viewer.getId(), viewer == null ? null : viewer.getCountry(),
                merchantCodes, deliveryDate, arrivalCountry,
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE)));
    }

    @Transactional(readOnly = true)
    public ShoppingTripsResponse search(UUID viewerId, String viewerCountry, List<String> merchantCodes,
                                        LocalDate requested, String arrivalCountry, Pageable pageable) {
        shoppingGate.requireEnabled();
        List<String> codes = merchantCodes == null ? List.of() : merchantCodes;
        if (codes.size() > MAX_MERCHANTS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-request",
                    "problem.shopping-too-many-merchants", MAX_MERCHANTS);
        }
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
        ShoppingDeliveryWindow window = shoppingGate.deliveryWindow(codes, today);
        LocalDate date = shoppingGate.checkDeliveryDate(window, requested);
        LocalDate earliestDeparture = date.plusDays(shoppingGate.minDaysBeforeDeparture());
        String destination = blankToNull(arrivalCountry) != null ? arrivalCountry : viewerCountry;

        Specification<AnnouncementEntity> spec = AnnouncementSpecification
                .openInSearch(today, LocalDateTime.now(clock.withZone(ZoneOffset.UTC)))
                .and(AnnouncementSpecification.hasTransportMode(TransportMode.PLANE))
                .and(AnnouncementSpecification.withoutDepartureStore())
                .and(AnnouncementSpecification.hasKgLeft())
                .and(AnnouncementSpecification.hasDepartureCountry(window.deliveryCountry()))
                .and(AnnouncementSpecification.hasArrivalCountry(destination))
                .and(AnnouncementSpecification.departureDateFrom(earliestDeparture))
                .and(AnnouncementSpecification.offersAnyPaymentMethod(
                        EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.MOBILE_MONEY)))
                .and(AnnouncementSpecification.notBlockedBy(viewerId))
                .and(AnnouncementSpecification.notTraveledBy(viewerId));
        Sort order = Sort.by(Sort.Direction.ASC, "departureDate")
                .and(Sort.by(Sort.Direction.ASC, "pricePerKgEur"))
                .and(Sort.by(Sort.Direction.ASC, "id"));
        Page<AnnouncementEntity> trips = announcementRepository.findAll(spec,
                PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), order));
        List<AnnouncementSearchResponse> cards =
                announcementService.searchCardsWithoutAddresses(trips.getContent(), viewerId);
        return new ShoppingTripsResponse(date, window.min(), window.max(), earliestDeparture, window.slow(),
                TripSearchPageResponse.from(new PageImpl<>(cards, trips.getPageable(), trips.getTotalElements())));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}

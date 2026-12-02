package com.yadony.api.matching;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.GuestSession;
import com.yadony.api.common.StorageService;
import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.matching.dto.AddressDto;
import com.yadony.api.matching.dto.AnnouncementPriceGridItemResponse;
import com.yadony.api.matching.dto.AnnouncementSearchResponse;
import com.yadony.api.matching.dto.TravelerProfileDto;
import com.yadony.api.payments.currency.AnnouncementPaymentRails;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Stateless mapper: converts an {@link AnnouncementEntity} to an {@link AnnouncementSearchResponse}.
 * Extracted from {@link AnnouncementService#toSearchResponse} so that packages outside
 * {@code matching/} (e.g. {@code favorites/}) can map announcement entities without
 * importing the full {@code AnnouncementService} and creating a cross-package service cycle.
 *
 * <p>No business logic lives here — only field projection and helper calls.
 */
@Component
public class AnnouncementSearchMapper {

    private final UserRepository userRepository;
    private final BidRepository bidRepository;
    private final PriceGridService priceGridService;
    private final StorageService storageService;
    private final PlatformSettingsService settings;

    public AnnouncementSearchMapper(UserRepository userRepository,
                                    BidRepository bidRepository,
                                    PriceGridService priceGridService,
                                    StorageService storageService,
                                    PlatformSettingsService settings) {
        this.userRepository = userRepository;
        this.bidRepository = bidRepository;
        this.priceGridService = priceGridService;
        this.storageService = storageService;
        this.settings = settings;
    }

    /** Porteur des trajets de société, injecté par setter ; sans port (tests construits à la main), rien n'est montré. */
    private TripCarrierPort tripCarrierPort = TripCarrierPort.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTripCarrierPort(TripCarrierPort tripCarrierPort) {
        this.tripCarrierPort = tripCarrierPort;
    }

    /** Trajet de société : porteur et état ; réponse inchangée pour un trajet ordinaire. */
    private AnnouncementSearchResponse withCarrier(AnnouncementSearchResponse response, AnnouncementEntity entity,
                                                   UserEntity creator, UserEntity carrier) {
        TripCarrierPort.TripCarrier shown = tripCarrierPort.describe(entity, creator, carrier);
        return shown == null ? response : response.withCarrier(shown.carrier(), shown.state());
    }

    /**
     * A trip is "urgent" when its departure falls within the next
     * {@code yadony.urgency.threshold-days} (bounds inclusive, today in UTC).
     */
    private boolean computeUrgent(java.time.LocalDate departureDate) {
        if (departureDate == null) return false;
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
        int threshold = settings.urgencyThresholdDays();
        return !departureDate.isBefore(today)
                && !departureDate.isAfter(today.plusDays(threshold));
    }

    /**
     * Batch-aware mapping: reads users, bid counts, and grid items from pre-loaded maps instead
     * of issuing per-row queries.  Call this overload when mapping a list to avoid N+1 queries.
     *
     * @param entity     the announcement entity (must not be null)
     * @param isFavorite whether the viewing user has favorited this trip
     * @param userMap    pre-loaded map of travelerId (and carrierId) → UserEntity (absent = treated as null)
     * @param bidCountMap pre-loaded map of announcementId → visible bid count (absent = 0)
     * @param gridItemMap pre-loaded map of announcementId → grid items (absent = empty list)
     */
    public AnnouncementSearchResponse toSearchResponse(AnnouncementEntity entity, boolean isFavorite,
                                                       Map<UUID, UserEntity> userMap,
                                                       Map<UUID, Long> bidCountMap,
                                                       Map<UUID, List<AnnouncementPriceGridItemResponse>> gridItemMap) {
        UserEntity traveler = userMap.get(entity.getTravelerId());
        boolean kycVerified = traveler != null && traveler.getKycStatus() == KycStatus.VERIFIED;
        TravelerProfileDto profile = traveler != null
                ? new TravelerProfileDto(
                        traveler.getId(),
                        buildDisplayName(traveler),
                        traveler.getAverageRating() != null ? traveler.getAverageRating().doubleValue() : null,
                        traveler.getTotalTrips(),
                        // déprécié : apps antérieures à GP Pro, à retirer
                        false,
                        traveler.isGpPro(),
                        traveler.isProAccount(),
                        kycVerified,
                        storageService.avatarUrl(traveler.getAvatarUrl()),
                        !traveler.isContactKycOnly(),
                        traveler.publicTravelerStatus(),
                        traveler.publicBusinessName(),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessRegistrationNumber()),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessCountry()))
                : null;
        Set<com.yadony.api.payments.cash.PaymentMethod> availablePaymentMethods =
                AnnouncementPaymentRails.offerable(entity.getAcceptedPaymentMethods(), entity.getCurrency(),
                        traveler != null && traveler.hasActiveStripeConnect(),
                        traveler != null && traveler.canReceiveMobileMoney(entity.getCurrency()));
        long bidsCount = bidCountMap.getOrDefault(entity.getId(), 0L);
        List<AnnouncementPriceGridItemResponse> gridItems =
                entity.getPricingMode() == PricingMode.MIXED
                        ? gridItemMap.getOrDefault(entity.getId(), List.of())
                        : List.of();
        AnnouncementSearchResponse response = new AnnouncementSearchResponse(
                entity.getId(), entity.getTravelerId(),
                entity.getDepartureCity(), entity.getArrivalCity(),
                entity.getDepartureDate(),
                entity.getDepartureTime(), entity.getArrivalTime(), entity.getArrivalDate(),
                GuestSession.exactAddressOrNull(new AddressDto(entity.getPickupAddressLabel(),
                        entity.getPickupLat().doubleValue(), entity.getPickupLng().doubleValue())),
                GuestSession.exactAddressOrNull(new AddressDto(entity.getDeliveryAddressLabel(),
                        entity.getDeliveryLat().doubleValue(), entity.getDeliveryLng().doubleValue())),
                entity.getAvailableKg(), entity.getTotalKg(),
                GuestSession.travelerNetOrNull(entity.getPricePerKg()),
                pricePerKgDisplay(entity.getPricePerKg(), entity.getTravelerId()),
                entity.getTransportMode(), entity.getStopsCount(),
                entity.getStatus().name(), bidsCount, profile,
                entity.getDescription(),
                entity.getAcceptedContentTypes(),
                entity.getRefusedTypes(),
                entity.getAcceptedPaymentMethods().stream().map(Enum::name).toList(),
                entity.getCapacityUnit(),
                entity.getCreatedAt(), entity.getUpdatedAt(),
                entity.getPricingMode(),
                gridItems,
                entity.getHandoverDeadline(),
                isFavorite,
                computeUrgent(entity.getDepartureDate()),
                entity.getCurrency(),
                entity.isNegotiable(),
                availablePaymentMethods,
                // Prix convertis : dependants du lecteur, donc poses par
                // AnnouncementService.mapAnnouncements. Restent nuls sur les surfaces sans
                // lecteur identifie (favoris), comme documente sur le DTO.
                null, null, null,
                // Audience : posée par AnnouncementService pour les seuls trajets du lecteur.
                null,
                entity.getTimezone(),
                entity.getMaxItemSize() == null ? null : entity.getMaxItemSize().name(),
                entity.getMaxParcelWeightKg(),
                // Bateau : fourchette, volume, prix au m³ (net masqué pour un invité, brut servi à tous).
                entity.getArrivalDateMax(),
                entity.getVolumeCapacityM3(),
                entity.getAvailableVolumeM3(),
                GuestSession.travelerNetOrNull(entity.getPricePerM3()),
                pricePerKgDisplay(entity.getPricePerM3(), entity.getTravelerId())
        );
        return withCarrier(response, entity, traveler,
                entity.getCarrierId() == null ? null : userMap.get(entity.getCarrierId()));
    }

    /**
     * Maps an entity to the search DTO.
     *
     * @param entity     the announcement entity (must not be null)
     * @param isFavorite whether the viewing user has favorited this trip
     * @return the populated search response record
     */
    public AnnouncementSearchResponse toSearchResponse(AnnouncementEntity entity, boolean isFavorite) {
        UserEntity traveler = userRepository.findById(entity.getTravelerId()).orElse(null);
        boolean kycVerified = traveler != null && traveler.getKycStatus() == KycStatus.VERIFIED;
        TravelerProfileDto profile = traveler != null
                ? new TravelerProfileDto(
                        traveler.getId(),
                        buildDisplayName(traveler),
                        traveler.getAverageRating() != null ? traveler.getAverageRating().doubleValue() : null,
                        traveler.getTotalTrips(),
                        // déprécié : apps antérieures à GP Pro, à retirer
                        false,
                        traveler.isGpPro(),
                        traveler.isProAccount(),
                        kycVerified,
                        storageService.avatarUrl(traveler.getAvatarUrl()),
                        !traveler.isContactKycOnly(),
                        traveler.publicTravelerStatus(),
                        traveler.publicBusinessName(),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessRegistrationNumber()),
                        com.yadony.api.common.GuestSession.businessDetailOrNull(traveler.publicBusinessCountry()))
                : null;
        Set<com.yadony.api.payments.cash.PaymentMethod> availablePaymentMethods =
                AnnouncementPaymentRails.offerable(entity.getAcceptedPaymentMethods(), entity.getCurrency(),
                        traveler != null && traveler.hasActiveStripeConnect(),
                        traveler != null && traveler.canReceiveMobileMoney(entity.getCurrency()));
        long bidsCount = bidRepository.countVisibleByAnnouncementId(entity.getId());
        List<AnnouncementPriceGridItemResponse> gridItems =
                entity.getPricingMode() == PricingMode.MIXED
                        ? priceGridService.getAnnouncementGridItems(entity.getId(), entity.getTravelerId())
                        : List.of();
        AnnouncementSearchResponse response = new AnnouncementSearchResponse(
                entity.getId(), entity.getTravelerId(),
                entity.getDepartureCity(), entity.getArrivalCity(),
                entity.getDepartureDate(),
                entity.getDepartureTime(), entity.getArrivalTime(), entity.getArrivalDate(),
                GuestSession.exactAddressOrNull(new AddressDto(entity.getPickupAddressLabel(),
                        entity.getPickupLat().doubleValue(), entity.getPickupLng().doubleValue())),
                GuestSession.exactAddressOrNull(new AddressDto(entity.getDeliveryAddressLabel(),
                        entity.getDeliveryLat().doubleValue(), entity.getDeliveryLng().doubleValue())),
                entity.getAvailableKg(), entity.getTotalKg(),
                GuestSession.travelerNetOrNull(entity.getPricePerKg()),
                pricePerKgDisplay(entity.getPricePerKg(), entity.getTravelerId()),
                entity.getTransportMode(), entity.getStopsCount(),
                entity.getStatus().name(), bidsCount, profile,
                entity.getDescription(),
                entity.getAcceptedContentTypes(),
                entity.getRefusedTypes(),
                entity.getAcceptedPaymentMethods().stream().map(Enum::name).toList(),
                entity.getCapacityUnit(),
                entity.getCreatedAt(), entity.getUpdatedAt(),
                entity.getPricingMode(),
                gridItems,
                entity.getHandoverDeadline(),
                isFavorite,
                computeUrgent(entity.getDepartureDate()),
                entity.getCurrency(),
                entity.isNegotiable(),
                availablePaymentMethods,
                // Prix convertis : dependants du lecteur, donc poses par
                // AnnouncementService.mapAnnouncements. Restent nuls sur les surfaces sans
                // lecteur identifie (favoris), comme documente sur le DTO.
                null, null, null,
                // Audience : posée par AnnouncementService pour les seuls trajets du lecteur.
                null,
                entity.getTimezone(),
                entity.getMaxItemSize() == null ? null : entity.getMaxItemSize().name(),
                entity.getMaxParcelWeightKg(),
                // Bateau : fourchette, volume, prix au m³ (net masqué pour un invité, brut servi à tous).
                entity.getArrivalDateMax(),
                entity.getVolumeCapacityM3(),
                entity.getAvailableVolumeM3(),
                GuestSession.travelerNetOrNull(entity.getPricePerM3()),
                pricePerKgDisplay(entity.getPricePerM3(), entity.getTravelerId())
        );
        UserEntity carrier = entity.getCarrierId() == null ? null
                : userRepository.findById(entity.getCarrierId()).orElse(null);
        return withCarrier(response, entity, traveler, carrier);
    }

    /**
     * Batch convenience: maps a list of entities to DTOs using a single query per resource type
     * (users, bid counts, grid items). All entities must have {@code isFavorite=true} (used by
     * {@code FavoriteService}). For mixed isFavorite values, callers should use
     * {@link #toSearchResponse(AnnouncementEntity, boolean, Map, Map, Map)} with pre-built maps.
     *
     * @param entities   the announcement entities to map
     * @param favIdSet   set of announcement IDs that the viewer has favorited
     */
    public List<AnnouncementSearchResponse> toSearchResponseList(List<AnnouncementEntity> entities,
                                                                  Set<UUID> favIdSet) {
        if (entities.isEmpty()) return List.of();

        List<UUID> ids = entities.stream().map(AnnouncementEntity::getId).toList();
        // Voyageurs et porteurs des trajets de société, en une seule requête.
        List<UUID> travelerIds = java.util.stream.Stream.concat(
                        entities.stream().map(AnnouncementEntity::getTravelerId),
                        entities.stream().map(AnnouncementEntity::getCarrierId).filter(java.util.Objects::nonNull))
                .distinct().toList();

        Map<UUID, UserEntity> userMap = userRepository.findAllById(travelerIds).stream()
                .collect(Collectors.toMap(UserEntity::getId, u -> u, (a, b) -> a));

        Map<UUID, Long> bidCountMap = bidRepository.countVisibleByAnnouncementIds(ids).stream()
                .collect(Collectors.toMap(
                        row -> (UUID) row[0],
                        row -> (Long) row[1],
                        (a, b) -> a));

        Map<UUID, List<AnnouncementPriceGridItemResponse>> gridItemMap = new HashMap<>();
        for (AnnouncementEntity e : entities) {
            if (e.getPricingMode() == PricingMode.MIXED) {
                gridItemMap.put(e.getId(), priceGridService.getAnnouncementGridItems(e.getId(), e.getTravelerId()));
            }
        }

        List<AnnouncementSearchResponse> result = new ArrayList<>(entities.size());
        for (AnnouncementEntity e : entities) {
            result.add(toSearchResponse(e, favIdSet.contains(e.getId()), userMap, bidCountMap, gridItemMap));
        }
        return result;
    }

    private java.math.BigDecimal pricePerKgDisplay(java.math.BigDecimal net, java.util.UUID travelerId) {
        return net == null ? null : priceGridService.displayPrice(net, travelerId);
    }

    /**
     * Délègue à {@link UserEntity#publicDisplayName()}, qui ne rend jamais {@code null}.
     *
     * <p>Voir {@code AnnouncementService.buildDisplayName} : le {@code null} d'origine faisait
     * afficher le numéro de téléphone du voyageur en guise de nom côté client.
     */
    private String buildDisplayName(UserEntity user) {
        return user.publicDisplayName();
    }
}

package com.yadony.api.admin;

import com.yadony.api.admin.dto.AdminBidShoppingResponse;
import com.yadony.api.admin.dto.AdminBidShoppingResponse.AddressStatus;
import com.yadony.api.admin.dto.AdminBidShoppingResponse.Capture;
import com.yadony.api.admin.dto.AdminBidShoppingResponse.CaptureStatus;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.shopping.ShoppingOrderEntity;
import com.yadony.api.shopping.ShoppingOrderRepository;
import com.yadony.api.shopping.ShoppingParcelEntity;
import com.yadony.api.shopping.ShoppingParcelItemEntity;
import com.yadony.api.shopping.ShoppingParcelItemRepository;
import com.yadony.api.shopping.ShoppingParcelRepository;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Bloc « achat en ligne » de la fiche colis du back-office. L'adresse du voyageur et les captures de boutique, qui la
 * montrent, ne partent qu'avec {@code USER_VIEW}, comme les fiches utilisateur ; le lien de suivi non plus. Le reste (articles, commandes, problème
 * signalé, photos du colis) suit {@code BID_VIEW}, comme les photos de suivi.
 */
@Component
public class AdminBidShoppingAssembler {

    private final ShoppingParcelRepository parcels;
    private final ShoppingParcelItemRepository items;
    private final ShoppingOrderRepository orders;
    private final StorageService storage;

    public AdminBidShoppingAssembler(ShoppingParcelRepository parcels, ShoppingParcelItemRepository items,
                                     ShoppingOrderRepository orders, StorageService storage) {
        this.parcels = parcels;
        this.items = items;
        this.orders = orders;
        this.storage = storage;
    }

    /** Achat en ligne du colis ; null pour un colis ordinaire. */
    public AdminBidShoppingResponse shoppingOf(BidEntity bid, AdminBidDetailAssembler.Access access) {
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            return null;
        }
        return parcels.findByBidId(bid.getId()).map(parcel -> toResponse(parcel, access.users())).orElse(null);
    }

    private AdminBidShoppingResponse toResponse(ShoppingParcelEntity parcel, boolean personalData) {
        AddressStatus address = addressStatus(parcel, personalData);
        return new AdminBidShoppingResponse(
                parcel.getState().name(),
                parcel.getMerchantName(),
                parcel.getMerchantCode(),
                parcel.getExpectedDeliveryDate(),
                parcel.getConsentAt(),
                address,
                address == AddressStatus.VISIBLE ? address(parcel) : null,
                parcel.getAddressRevealedAt(),
                parcel.getCartUrl(),
                capture(parcel.getCartCaptureKey(), parcel.getCartCapturePurgedAt(), personalData),
                items.findByBidIdOrderByPositionAsc(parcel.getBidId()).stream().map(this::item).toList(),
                orders.findByBidIdOrderByCreatedAtAsc(parcel.getBidId()).stream()
                        .map(order -> order(order, personalData)).toList(),
                reception(parcel),
                parcel.getDeferredAt() == null && parcel.getDeferralCount() == 0 ? null
                        : new AdminBidShoppingResponse.Deferral(parcel.getDeferredAt(), parcel.getDeferralCount(),
                                parcel.getWaitNextTripAt()),
                parcel.getStrayArrivalAt() == null ? null
                        : new AdminBidShoppingResponse.Stray(parcel.getStrayArrivalAt(), parcel.getStrayComment(),
                                photos(parcel.getStrayPhotoKeys(), parcel.getStrayPhotosPurgedAt()),
                                purged(parcel.getStrayPhotoKeys(), parcel.getStrayPhotosPurgedAt())));
    }

    /** Une adresse absente n'est jamais dite « masquée » : le support chercherait un droit au lieu d'une explication. */
    private static AddressStatus addressStatus(ShoppingParcelEntity parcel, boolean personalData) {
        if (parcel.getConsentAt() == null) {
            return AddressStatus.NOT_GIVEN;
        }
        if (parcel.getReceptionStreet() == null) {
            return AddressStatus.ERASED;
        }
        return personalData ? AddressStatus.VISIBLE : AddressStatus.MASKED;
    }

    private static AdminBidShoppingResponse.Address address(ShoppingParcelEntity parcel) {
        return new AdminBidShoppingResponse.Address(parcel.getReceptionLabel(), parcel.getReceptionStreet(),
                parcel.getReceptionExtra(), parcel.getReceptionPostalCode(), parcel.getReceptionCity(),
                parcel.getReceptionCountry(), parcel.getReceptionRecipientName(), parcel.getReceptionPhone());
    }

    private Capture capture(String key, LocalDateTime purgedAt, boolean personalData) {
        if (key == null || key.isBlank()) {
            return new Capture(CaptureStatus.NONE, null);
        }
        if (purgedAt != null) {
            return new Capture(CaptureStatus.PURGED, null);
        }
        if (!personalData) {
            return new Capture(CaptureStatus.MASKED, null);
        }
        return new Capture(CaptureStatus.AVAILABLE, sign(key));
    }

    private AdminBidShoppingResponse.Item item(ShoppingParcelItemEntity item) {
        return new AdminBidShoppingResponse.Item(item.getId(), item.getName(), item.getQuantity(), item.getOptions(),
                item.getPriceAmount(), item.getPriceCurrency(), item.getProductUrl(),
                item.getImagePurgedAt() != null ? null : sign(item.getImageKey()));
    }

    private AdminBidShoppingResponse.Order order(ShoppingOrderEntity order, boolean personalData) {
        String tracking = order.getTrackingUrl();
        return new AdminBidShoppingResponse.Order(order.getId(), order.getOrderNumber(), order.getAmount(),
                order.getCurrency(), order.getCreatedAt(), order.getExpectedDeliveryDate(),
                personalData ? tracking : null, !personalData && tracking != null,
                capture(order.getCaptureKey(), order.getCapturePurgedAt(), personalData));
    }

    private AdminBidShoppingResponse.Reception reception(ShoppingParcelEntity parcel) {
        if (parcel.getReceivedAt() == null && parcel.getReceivedConform() == null
                && parcel.getProblemReason() == null) {
            return null;
        }
        return new AdminBidShoppingResponse.Reception(parcel.getReceivedAt(), parcel.getReceivedWeightKg(),
                parcel.getReceivedConform(), parcel.getProblemReason(), parcel.getProblemComment(),
                photos(parcel.getReceivedPhotoKeys(), parcel.getPhotosPurgedAt()),
                purged(parcel.getReceivedPhotoKeys(), parcel.getPhotosPurgedAt()));
    }

    /** Photos signées, dans l'ordre d'envoi ; vide une fois purgées. Une clé qui ne se signe pas est ignorée. */
    private List<String> photos(String keys, LocalDateTime purgedAt) {
        if (keys == null || purgedAt != null) {
            return List.of();
        }
        return Arrays.stream(keys.split(",")).map(this::sign).filter(Objects::nonNull).toList();
    }

    private static boolean purged(String keys, LocalDateTime purgedAt) {
        return purgedAt != null && keys != null && !keys.isBlank();
    }

    private String sign(String key) {
        return AdminBidDetailAssembler.sign(storage, key == null ? null : key.strip());
    }
}

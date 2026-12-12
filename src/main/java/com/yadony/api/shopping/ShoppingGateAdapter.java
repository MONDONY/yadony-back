package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.ShoppingGate;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingView;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/**
 * Règles de création d'un colis achat en ligne ({@link ShoppingGate}) et écriture de sa fiche. Appelé dans la
 * transaction de la création du colis : un refus annule tout, la fiche naît avec l'offre ou pas du tout.
 */
@Component
public class ShoppingGateAdapter implements ShoppingGate {

    private final ShoppingProperties properties;
    private final ShoppingParcelRepository parcels;
    private final ShoppingViewService viewService;

    ShoppingGateAdapter(ShoppingProperties properties, ShoppingParcelRepository parcels,
                        ShoppingViewService viewService) {
        this.properties = properties;
        this.parcels = parcels;
        this.viewService = viewService;
    }

    @Override
    public void validateCreation(AnnouncementEntity announcement, ShoppingDetailsRequest details,
                                 PaymentMethod method, BigDecimal parcelValue) {
        properties.requireEnabled();
        if (announcement.getTransportMode() != TransportMode.PLANE) {
            throw unprocessable("shopping-air-only");
        }
        // Trajet de société avec un magasin de départ : la remise y est prévue au magasin, et la réception d'un achat en
        // magasin n'existe pas encore (conception, non-objectifs). L'achat serait livré chez le voyageur à tort.
        if (announcement.getDepartureStoreId() != null) {
            throw unprocessable("shopping-store-trip-not-supported");
        }
        if (method != PaymentMethod.STRIPE) {
            throw unprocessable("shopping-card-only");
        }
        if (parcelValue == null) {
            throw unprocessable("shopping-value-required");
        }
        LocalDate expected = details.expectedDeliveryDate();
        if (expected.isBefore(LocalDate.now(ZoneOffset.UTC))) {
            throw unprocessable("shopping-delivery-in-past");
        }
        LocalDate departure = announcement.getDepartureDate();
        if (departure != null && expected.isAfter(departure.minusDays(properties.minDaysBeforeDeparture()))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-late",
                    "problem.shopping-delivery-too-late", properties.minDaysBeforeDeparture());
        }
    }

    @Override
    public void recordCreation(BidEntity savedBid, ShoppingDetailsRequest details) {
        var existing = parcels.findByBidId(savedBid.getId());
        if (details == null) {
            // Reprise d'un paiement en attente par une demande ordinaire : la fiche de l'ancienne demande tombe.
            existing.ifPresent(parcel -> {
                parcel.softDelete();
                parcels.save(parcel);
            });
            return;
        }
        ShoppingParcelEntity parcel = existing.orElseGet(() ->
                new ShoppingParcelEntity(savedBid.getId(), details.merchantName(), details.expectedDeliveryDate()));
        parcel.setMerchantCode(blankToNull(details.merchantCode()));
        parcel.setMerchantName(details.merchantName().strip());
        parcel.setExpectedDeliveryDate(details.expectedDeliveryDate());
        parcels.save(parcel);
    }

    @Override
    public void requireReceptionConsent(BidEntity bid) {
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            return;
        }
        boolean consented = parcels.findByBidId(bid.getId())
                .map(parcel -> parcel.getConsentAt() != null)
                .orElse(false);
        if (!consented) {
            throw unprocessable("shopping-reception-consent-required");
        }
    }

    @Override
    public Optional<ShoppingView> viewFor(BidEntity bid, boolean callerIsSender, boolean callerIsTraveler,
                                          boolean singleBid) {
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            return Optional.empty();
        }
        return viewService.viewFor(bid, callerIsSender, callerIsTraveler, singleBid);
    }

    @Override
    public boolean isDeferred(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(parcel -> parcel.getDeferredAt() != null).orElse(false);
    }

    @Override
    public boolean isReceivedConform(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(ShoppingParcelEntity::isReceivedConform).orElse(false);
    }

    @Override
    public boolean hasProblemReported(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(ShoppingParcelEntity::isProblemReported).orElse(false);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static YadonyBusinessException unprocessable(String code) {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, code, "problem." + code);
    }
}

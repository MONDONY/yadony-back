package com.yadony.api.shopping;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.BidCheckoutRequest;
import com.yadony.api.matching.dto.BidNegotiationStartRequest;
import com.yadony.api.matching.dto.BidRequest;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Décor commun des tests de création d'un colis achat en ligne : voyageur, expéditeurs, trajets, trois requêtes. */
final class ShoppingBidFixtures {

    record Sender(UUID id, String uid) {}

    private final JdbcTemplate jdbc;
    private final AnnouncementRepository announcements;
    final UUID travelerId = UUID.randomUUID();

    ShoppingBidFixtures(JdbcTemplate jdbc, AnnouncementRepository announcements) {
        this.jdbc = jdbc;
        this.announcements = announcements;
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, gp_pro, is_pro_account,
                                   stripe_account_id, stripe_account_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', true, false, ?, 'ONBOARDING_COMPLETE')
                """, travelerId, "uid-shopping-traveler-" + travelerId,
                ("t" + travelerId.toString().replace("-", "")).substring(0, 20),
                "acct_" + travelerId.toString().replace("-", "").substring(0, 16));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'TRAVELER')", travelerId);
    }

    /** Identifiant Firebase du voyageur (authentification des appels HTTP). */
    String travelerUid() {
        return "uid-shopping-traveler-" + travelerId;
    }

    Sender sender() {
        UUID id = UUID.randomUUID();
        String uid = "uid-shopping-sender-" + id;
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, stripe_customer_id)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', 'cus_shopping')
                """, id, uid, ("s" + id.toString().replace("-", "")).substring(0, 20));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", id);
        return new Sender(id, uid);
    }

    /** Trajet au kilo (20 kg à 8 / kg), négociable, carte et espèces acceptées, qui part dans {@code departInDays}. */
    AnnouncementEntity trip(TransportMode mode, int departInDays) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(departInDays));
        a.setArrivalDate(LocalDate.now(ZoneOffset.UTC).plusDays(departInDays + 1L));
        a.setTransportMode(mode);
        a.setPickupAddressLabel("Aéroport CDG");
        a.setPickupLat(new BigDecimal("49.009000"));
        a.setPickupLng(new BigDecimal("2.547000"));
        a.setDeliveryAddressLabel("Aéroport AIBD");
        a.setDeliveryLat(new BigDecimal("14.739000"));
        a.setDeliveryLng(new BigDecimal("-17.490000"));
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setNegotiable(true);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
        return announcements.saveAndFlush(a);
    }

    AnnouncementEntity planeTrip(int departInDays) {
        return trip(TransportMode.PLANE, departInDays);
    }

    /** Lien du panier joint par défaut : la preuve du panier est obligatoire (lien ou capture). */
    static final String CART_URL = "https://www.zara.com/fr/fr/shop/cart";

    /** Bloc achat en ligne, livraison chez le voyageur dans {@code deliveryInDays} jours, lien du panier joint. */
    static ShoppingDetailsRequest shopping(int deliveryInDays) {
        return shopping(deliveryInDays, CART_URL, null);
    }

    /** Bloc achat en ligne avec la preuve du panier voulue (lien, clé de capture, l'un, l'autre ou aucun). */
    static ShoppingDetailsRequest shopping(int deliveryInDays, String cartUrl, String cartCaptureKey) {
        return new ShoppingDetailsRequest("zara", "Zara", LocalDate.now(ZoneOffset.UTC).plusDays(deliveryInDays),
                cartUrl, cartCaptureKey);
    }

    static BidRequest firmOffer(String paymentMethod, ShoppingDetailsRequest shopping, BigDecimal parcelValue) {
        return new BidRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567", true, paymentMethod,
                null, null, null, null, null, null, null, null, null, null, shopping, parcelValue, null);
    }

    static BidNegotiationStartRequest proposal(String paymentMethod, ShoppingDetailsRequest shopping,
                                               BigDecimal parcelValue) {
        return new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, paymentMethod, null, null, null, new BigDecimal("50"), null, null, null, null, null, null,
                null, shopping, parcelValue, null);
    }

    static BidCheckoutRequest checkout(UUID tripId, ShoppingDetailsRequest shopping, BigDecimal parcelValue) {
        return new BidCheckoutRequest(tripId, new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, null, null, null, null, null, null, null, null, shopping, parcelValue, null);
    }

    Map<String, Object> bidRow(UUID bidId) {
        return jdbc.queryForMap("SELECT status, parcel_kind FROM bids WHERE id = ?", bidId);
    }

    /** Fiches vivantes de l'offre (les supprimées en douceur ne comptent pas). */
    List<Map<String, Object>> shoppingRows(UUID bidId) {
        return jdbc.queryForList("""
                SELECT state, merchant_code, merchant_name, expected_delivery_date, cart_url, cart_capture_key
                FROM shopping_parcels WHERE bid_id = ? AND deleted_at IS NULL
                """, bidId);
    }

    long bids(UUID tripId) {
        return jdbc.queryForObject("SELECT count(*) FROM bids WHERE announcement_id = ?", Long.class, tripId);
    }

    /** Accord de réception du voyageur posé en base (adresse et nom sur le colis), fiche {@code CONSENTED}. */
    void consent(UUID bidId) {
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                    reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla'
                WHERE bid_id = ?
                """, bidId);
    }

    long shoppingRowsOnTrip(UUID tripId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM shopping_parcels sp JOIN bids b ON b.id = sp.bid_id
                WHERE b.announcement_id = ?
                """, Long.class, tripId);
    }
}

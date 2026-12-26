package com.yadony.api.common.supervision;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Actions montrées par défaut dans l'onglet « Échanges » de la page « En direct ». Liste choisie :
 * la plupart des écritures sont techniques (jeton du téléphone, compteur de vues, devis à chaque
 * frappe) et noieraient les vraies actions. Une route hors liste reste visible dans « Tout ».
 *
 * <p>{@code ExchangeKindRoutesIT} vérifie que chaque route existe : la renommer sans changer cette
 * liste ferait disparaître l'action en silence.
 */
public enum ExchangeKind {

    MESSAGE_SENT(ExchangeOrigin.APP, "POST /internal/messaging/notify"),
    MEDIA_SENT(ExchangeOrigin.APP, "POST /conversations/{id}/images", "POST /conversations/{id}/voice"),
    QUESTION_ASKED(ExchangeOrigin.SENDER_APP, "POST /conversations/inquiry"),
    CALL_STARTED(ExchangeOrigin.APP, "POST /conversations/{conversationId}/calls"),

    PARCEL_REQUESTED(ExchangeOrigin.SENDER_APP,
            "POST /announcements/{announcementId}/bids", "POST /announcements/{announcementId}/bids/negotiation",
            "POST /package-requests", "POST /package-requests/{id}/publish"),
    OFFER_MADE(ExchangeOrigin.APP,
            "POST /bids/{bidId}/negotiation/counter", "POST /negotiations", "POST /negotiations/{id}/counter",
            "POST /negotiations/{id}/submit-trip"),
    OFFER_ACCEPTED(ExchangeOrigin.APP,
            "PUT /bids/{bidId}/accept", "POST /bids/{bidId}/accept-with-commission",
            "POST /bids/{bidId}/mobile-money/accept", "POST /bids/{bidId}/negotiation/accept",
            "POST /negotiations/{id}/accept"),
    OFFER_REJECTED(ExchangeOrigin.APP,
            "PUT /bids/{bidId}/reject", "POST /bids/{bidId}/negotiation/reject", "POST /negotiations/{id}/reject",
            "POST /negotiations/{id}/refuse-trip"),
    PARCEL_CANCELLED(ExchangeOrigin.APP,
            "PUT /bids/{bidId}/cancel", "POST /bids/{bidId}/cancel-before-payment",
            "POST /bids/{bidId}/cancel-after-handover", "POST /bids/{bidId}/refuse-parcel"),
    PARCEL_PHOTO(ExchangeOrigin.APP,
            "POST /bids/photos", "POST /storage/upload/tracking", "POST /tracking/declarations/{id}/photo"),
    TRACKING_STEP(ExchangeOrigin.APP,
            "POST /tracking/events", "POST /tracking/{bidId}/declarations", "POST /tracking/declarations/{id}/respond",
            "POST /tracking/announcements/{announcementId}/declarations/confirm-all",
            "POST /tracking/announcements/{announcementId}/handover-to-carrier", "PUT /bids/{bidId}/confirm-presence"),
    DELIVERY_CONFIRMED(ExchangeOrigin.TRAVELER_APP, "POST /tracking/{bidId}/confirm-delivery"),
    RECEPTION_CONFIRMED(ExchangeOrigin.APP, "POST /receptions/{bidId}/confirm"),

    TRIP_PUBLISHED(ExchangeOrigin.TRAVELER_APP,
            "POST /announcements", "POST /announcements/trips", "POST /announcements/{id}/publish",
            "POST /announcements/{id}/series", "POST /negotiations/{id}/create-dedicated-trip"),
    TRIP_UPDATED(ExchangeOrigin.TRAVELER_APP,
            "PUT /announcements/{id}", "POST /announcements/{id}/reschedule", "POST /announcements/{id}/delays",
            "POST /announcements/{id}/capacity", "POST /announcements/{id}/depart",
            "POST /announcements/{id}/unpublish"),
    TRIP_ARRIVED(ExchangeOrigin.TRAVELER_APP,
            "POST /announcements/{id}/mark-arrived", "POST /tracking/announcements/{announcementId}/arrived"),

    CARD_PAYMENT(ExchangeOrigin.SENDER_APP,
            "POST /bids/checkout", "POST /payments", "POST /bids/{bidId}/confirm-payment",
            "POST /bids/{bidId}/negotiation/checkout", "POST /negotiations/{id}/checkout",
            "POST /negotiations/{id}/initiate-payment"),
    MOBILE_MONEY_PAYMENT(ExchangeOrigin.SENDER_APP,
            "POST /bids/{bidId}/mobile-money/initiate", "POST /negotiations/{id}/mobile-money/initiate",
            "POST /bids/{bidId}/supplements/{supplementId}/mobile-money/initiate"),
    WALLET_TOPUP(ExchangeOrigin.APP,
            "POST /wallet/topup", "POST /wallet/topup/checkout-session", "POST /wallet/topup-codes/redeem"),
    STRIPE_EVENT(ExchangeOrigin.STRIPE, "POST /payments/webhook", "POST /billing/webhook"),
    MOBILE_MONEY_EVENT(ExchangeOrigin.MOBILE_MONEY,
            "POST /pawapay/callbacks/deposits", "POST /pawapay/callbacks/payouts", "POST /pawapay/callbacks/refunds"),

    SIGN_UP(ExchangeOrigin.APP, "POST /auth/register"),
    CODE_SENT(ExchangeOrigin.APP, "POST /auth/email-otp/send", "POST /auth/sms-otp/send"),
    CODE_CHECKED(ExchangeOrigin.APP, "POST /auth/email-otp/verify", "POST /auth/sms-otp/verify"),
    IDENTITY_CHECK(ExchangeOrigin.APP, "POST /kyc/session"),
    IDENTITY_EVENT(ExchangeOrigin.IDENTITY, "POST /kyc/webhook/didit"),
    ASSISTANT_ASKED(ExchangeOrigin.APP, "POST /assistant/ask");

    private static final Map<String, ExchangeKind> BY_ROUTE = Arrays.stream(values())
            .flatMap(k -> k.routes.stream().map(r -> Map.entry(r, k)))
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));

    private final ExchangeOrigin origin;
    private final List<String> routes;

    ExchangeKind(ExchangeOrigin origin, String... routes) {
        this.origin = origin;
        this.routes = List.of(routes);
    }

    public ExchangeOrigin origin() {
        return origin;
    }

    public List<String> routes() {
        return routes;
    }

    /** L'action de cette route, ou null si elle n'est pas dans la liste. */
    public static ExchangeKind of(String method, String routePattern) {
        return BY_ROUTE.get(method + " " + routePattern);
    }
}

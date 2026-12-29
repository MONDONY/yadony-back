package com.yadony.api.notifications;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class PushThrottleTest {

    private final AtomicLong nanos = new AtomicLong();
    private final PushThrottle throttle = new PushThrottle(nanos::get);
    private final UUID user = UUID.randomUUID();
    private final String conversation = "conv_" + UUID.randomUUID();

    private void advance(Duration d) {
        nanos.addAndGet(d.toNanos());
    }

    @Test
    void chat_firstMessagePushes_nextOnesWaitFiveMinutes() {
        Map<String, String> data = Map.of("type", "NEW_MESSAGE", "conversationId", conversation);

        assertThat(throttle.hold(user, "NEW_MESSAGE", data)).isFalse();
        assertThat(throttle.hold(user, "NEW_MESSAGE", data)).isTrue();
        advance(Duration.ofMinutes(4));
        assertThat(throttle.hold(user, "NEW_MESSAGE", data)).isTrue();
        advance(Duration.ofMinutes(6));
        assertThat(throttle.hold(user, "NEW_MESSAGE", data)).isFalse();
    }

    /** Deux réponses de l'équipe à quelques secondes d'écart doivent toutes deux sonner. */
    @Test
    void supportMessages_areNeverHeld() {
        Map<String, String> data = Map.of("type", "SUPPORT_MESSAGE", "ticketId", UUID.randomUUID().toString());

        assertThat(throttle.hold(user, "SUPPORT_MESSAGE", data)).isFalse();
        assertThat(throttle.hold(user, "SUPPORT_MESSAGE", data)).isFalse();
        assertThat(throttle.hold(user, "SUPPORT_MESSAGE", data)).isFalse();
    }

    @Test
    void streamsAreSeparate_perConversationAndPerUser() {
        Map<String, String> a = Map.of("conversationId", conversation);
        Map<String, String> b = Map.of("conversationId", "conv_" + UUID.randomUUID());

        assertThat(throttle.hold(user, "NEW_MESSAGE", a)).isFalse();
        assertThat(throttle.hold(user, "NEW_MESSAGE", b)).isFalse();
        assertThat(throttle.hold(UUID.randomUUID(), "NEW_MESSAGE", a)).isFalse();
    }

    @Test
    void newBidsOnATrip_waitFifteenMinutes() {
        Map<String, String> data = Map.of("announcementId", UUID.randomUUID().toString());

        assertThat(throttle.hold(user, "BID_CREATED", data)).isFalse();
        advance(Duration.ofMinutes(14));
        assertThat(throttle.hold(user, "BID_CREATED", data)).isTrue();
        advance(Duration.ofMinutes(2));
        assertThat(throttle.hold(user, "BID_CREATED", data)).isFalse();
    }

    /** Un trajet annulé avec trois colis du même expéditeur : une seule sonnerie. */
    @Test
    void burstTypes_ringOncePerTwoMinutes() {
        Map<String, String> data = Map.of("bidId", UUID.randomUUID().toString());

        assertThat(throttle.hold(user, "TRIP_CANCELLED", data)).isFalse();
        assertThat(throttle.hold(user, "TRIP_CANCELLED", Map.of("bidId", UUID.randomUUID().toString()))).isTrue();
        assertThat(throttle.hold(user, "TRIP_ARRIVED", data)).isFalse();
        advance(Duration.ofMinutes(3));
        assertThat(throttle.hold(user, "TRIP_CANCELLED", data)).isFalse();
    }

    @Test
    void criticalAndUnlistedTypes_areNeverHeld() {
        Map<String, String> data = Map.of("bidId", UUID.randomUUID().toString());

        for (int i = 0; i < 3; i++) {
            assertThat(throttle.hold(user, "DELIVERY_CONFIRMED", data)).isFalse();
            assertThat(throttle.hold(user, "CONFIRMATION_CODE_READY", data)).isFalse();
        }
        assertThat(throttle.hold(null, "NEW_MESSAGE", Map.of("conversationId", conversation))).isFalse();
        assertThat(throttle.hold(user, null, data)).isFalse();
    }

    /** Sans identifiant exploitable, pas de flux : rien n'est retenu plutôt que tout. */
    @Test
    void chatWithoutUsableId_isNeverHeld() {
        assertThat(throttle.hold(user, "NEW_MESSAGE", Map.of())).isFalse();
        assertThat(throttle.hold(user, "NEW_MESSAGE", Map.of())).isFalse();
    }

    /** Deux alertes, ou une alerte et un abonnement, pour le même trajet : une seule sonnerie. */
    @Test
    void sameTripFromSeveralSources_ringsOncePerDay() {
        String trip = UUID.randomUUID().toString();
        Map<String, String> alertA = Map.of("alertId", UUID.randomUUID().toString(), "announcementId", trip);
        Map<String, String> alertB = Map.of("alertId", UUID.randomUUID().toString(), "announcementId", trip);
        Map<String, String> follow = Map.of("travelerId", UUID.randomUUID().toString(), "announcementId", trip);

        assertThat(throttle.hold(user, "CORRIDOR_ALERT", alertA)).isFalse();
        assertThat(throttle.hold(user, "CORRIDOR_ALERT", alertB)).isTrue();
        assertThat(throttle.hold(user, "TRAVELER_NEW_ANNOUNCEMENT", follow)).isTrue();
        assertThat(throttle.hold(UUID.randomUUID(), "TRAVELER_NEW_ANNOUNCEMENT", follow)).isFalse();
        assertThat(throttle.hold(user, "CORRIDOR_ALERT",
                Map.of("announcementId", UUID.randomUUID().toString()))).isFalse();
        advance(Duration.ofHours(25));
        assertThat(throttle.hold(user, "CORRIDOR_ALERT", alertB)).isFalse();
    }

    /** Même demande de colis : alerte du voyageur et colis compatible ne sonnent qu'une fois. */
    @Test
    void samePackageRequest_ringsOnce() {
        Map<String, String> data = Map.of("requestId", UUID.randomUUID().toString());

        assertThat(throttle.hold(user, "PACKAGE_MATCH", data)).isFalse();
        assertThat(throttle.hold(user, "CORRIDOR_ALERT", data)).isTrue();
    }

    /** Le récapitulatif de 9 h n'a ni trajet ni demande : il n'est jamais retenu. */
    @Test
    void discoveryWithoutSubject_isNeverHeld() {
        Map<String, String> digest = Map.of("corridor", "Paris-Dakar");

        assertThat(throttle.hold(user, "CORRIDOR_ALERT", digest)).isFalse();
        assertThat(throttle.hold(user, "CORRIDOR_ALERT", digest)).isFalse();
    }

    private Map<String, String> nearby(String requestId) {
        return Map.of("type", "PACKAGE_MATCH", PushThrottle.MATCH_KEY, PushThrottle.MATCH_NEARBY,
                "requestId", requestId);
    }

    /** Colis d'une ville voisine : une seule sonnerie par personne et par jour, les autres restent dans le feed. */
    @Test
    void nearbyMatch_ringsOncePerDay_andPerUser() {
        String second = UUID.randomUUID().toString();

        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()))).isFalse();
        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(second))).isTrue();
        assertThat(throttle.hold(UUID.randomUUID(), "PACKAGE_MATCH", nearby(second))).isFalse();
        advance(Duration.ofHours(25));
        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(second))).isFalse();
    }

    /** Retenue par la limite du jour, elle n'a pas sonné : l'alerte de route sur la même demande doit sonner. */
    @Test
    void heldNearbyMatch_doesNotSilenceTheAlertOnTheSameRequest() {
        String second = UUID.randomUUID().toString();
        throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()));

        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(second))).isTrue();
        assertThat(throttle.hold(user, "CORRIDOR_ALERT", Map.of("requestId", second))).isFalse();
    }

    /** L'alerte a déjà sonné pour cette demande : la notification élargie se tait sans user la sonnerie du jour. */
    @Test
    void nearbyMatchAfterAnAlert_isHeld_andKeepsTheDailyRing() {
        String first = UUID.randomUUID().toString();
        throttle.hold(user, "CORRIDOR_ALERT", Map.of("requestId", first));

        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(first))).isTrue();
        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()))).isFalse();
    }

    /** Heures calmes ou plafond du jour : rien n'a sonné, la prochaine demande proche doit pouvoir sonner. */
    @Test
    void releasedNearbyRing_isAvailableAgain() {
        throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()));

        throttle.release(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()));

        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()))).isFalse();
    }

    @Test
    void release_ofAnotherType_keepsTheNearbyRing() {
        throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()));

        throttle.release(user, "PACKAGE_MATCH", Map.of("requestId", UUID.randomUUID().toString()));
        throttle.release(user, "NEW_MESSAGE", Map.of());

        assertThat(throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()))).isTrue();
    }

    @Test
    void exactMatch_isNotLimitedByTheNearbyRing() {
        throttle.hold(user, "PACKAGE_MATCH", nearby(UUID.randomUUID().toString()));

        assertThat(throttle.hold(user, "PACKAGE_MATCH",
                Map.of("requestId", UUID.randomUUID().toString()))).isFalse();
    }

    // ── Fils dont un message a été retenu : relance à la fin du silence ─────

    private Map<String, String> message(String conversationId) {
        return Map.of("type", "NEW_MESSAGE", "conversationId", conversationId);
    }

    /** Le cas du 25/12 : trois messages en trois minutes et demie, un seul push. */
    @Test
    void heldMessage_isDueOnce_whenTheQuietDelayEnds() {
        UUID conv = UUID.randomUUID();
        throttle.hold(user, "NEW_MESSAGE", message(conv.toString()));
        advance(Duration.ofSeconds(147));
        throttle.hold(user, "NEW_MESSAGE", message(conv.toString()));
        advance(Duration.ofSeconds(64));
        throttle.hold(user, "NEW_MESSAGE", message(conv.toString()));

        assertThat(throttle.takeDueConversations()).isEmpty();

        advance(Duration.ofSeconds(90));
        assertThat(throttle.takeDueConversations())
                .containsExactly(new PushThrottle.HeldConversation(user, conv));
        assertThat(throttle.takeDueConversations()).isEmpty();
    }

    @Test
    void singleMessage_isNeverDue() {
        throttle.hold(user, "NEW_MESSAGE", message(UUID.randomUUID().toString()));
        advance(Duration.ofMinutes(6));

        assertThat(throttle.takeDueConversations()).isEmpty();
    }

    /** Un message arrivé juste après le silence sonne lui-même : pas de relance en plus. */
    @Test
    void messageThatRingsAfterTheDelay_cancelsTheReminder() {
        UUID conv = UUID.randomUUID();
        throttle.hold(user, "NEW_MESSAGE", message(conv.toString()));
        throttle.hold(user, "NEW_MESSAGE", message(conv.toString()));
        advance(Duration.ofMinutes(6));
        assertThat(throttle.hold(user, "NEW_MESSAGE", message(conv.toString()))).isFalse();

        advance(Duration.ofMinutes(6));
        assertThat(throttle.takeDueConversations()).isEmpty();
    }

    /** Négociation, demandes, rafales : une ligne existe déjà dans le feed, aucune relance. */
    @Test
    void otherHeldStreams_areNeverDue() {
        Map<String, String> bid = Map.of("bidId", UUID.randomUUID().toString(),
                "announcementId", UUID.randomUUID().toString());
        for (String type : new String[] {"bid_negotiation_message", "BID_CREATED", "TRIP_CANCELLED"}) {
            throttle.hold(user, type, bid);
            throttle.hold(user, type, bid);
        }
        throttle.hold(user, "NEW_MESSAGE", message(conversation));
        assertThat(throttle.hold(user, "NEW_MESSAGE", message(conversation))).isTrue();
        advance(Duration.ofMinutes(20));

        assertThat(throttle.takeDueConversations()).isEmpty();
    }
}

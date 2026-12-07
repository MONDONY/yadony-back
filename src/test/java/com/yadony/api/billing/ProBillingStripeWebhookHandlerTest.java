package com.yadony.api.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Subscription;
import com.stripe.net.ApiResource;
import com.yadony.api.common.stripe.AdminAlertService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProBillingStripeWebhookHandler")
class ProBillingStripeWebhookHandlerTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final String SUBSCRIPTION_ID = "sub_abc";

    @Mock ProSubscriptionRepository repository;
    @Mock ProSubscriptionService subscriptionService;
    @Mock AdminAlertService adminAlertService;

    /**
     * Toute la classe passe par ce mock : sans lui, {@code Subscription.retrieve} partirait vers
     * api.stripe.com dès qu'un contexte Spring a posé {@code Stripe.apiKey} dans la JVM (suite complète).
     * Non stubé, il rend {@code null} : le handler retombe sur l'échéance provisoire.
     */
    private MockedStatic<Subscription> stripeSubscriptions;

    @BeforeEach
    void mockStripeSubscriptions() {
        stripeSubscriptions = mockStatic(Subscription.class);
    }

    @AfterEach
    void closeStripeSubscriptions() {
        stripeSubscriptions.close();
    }

    private ProBillingStripeWebhookHandler handler() {
        return new ProBillingStripeWebhookHandler(repository, subscriptionService, new ObjectMapper(), adminAlertService);
    }

    /** Construit un Event Stripe à partir d'un JSON, comme le fait StripeEventDispatcher. */
    private static Event event(String type, String dataObjectJson) {
        String json = "{\"id\":\"evt_1\",\"object\":\"event\",\"type\":\"" + type
                + "\",\"data\":{\"object\":" + dataObjectJson + "}}";
        return ApiResource.GSON.fromJson(json, Event.class);
    }

    private ProSubscriptionEntity existingSubscription(ProSubscriptionStatus status) {
        ProSubscriptionEntity sub = new ProSubscriptionEntity();
        ReflectionTestUtils.setField(sub, "id", UUID.randomUUID());
        sub.setUserId(USER_ID);
        sub.setStatus(status);
        sub.setSource(ProSubscriptionSource.STRIPE);
        sub.setStripeSubscriptionId(SUBSCRIPTION_ID);
        return sub;
    }

    /** Simule le Subscription Stripe retrouvé par {@code Subscription.retrieve}, avec ses métadonnées. */
    private static Subscription stripeSubscriptionWithMetadata(Map<String, String> metadata) {
        Subscription sub = mock(Subscription.class);
        when(sub.getMetadata()).thenReturn(metadata);
        return sub;
    }

    @Test
    @DisplayName("supports n'accepte que les cinq types attendus")
    void supportsOnlyBillingEvents() {
        ProBillingStripeWebhookHandler h = handler();
        assertThat(h.supports("checkout.session.completed")).isTrue();
        assertThat(h.supports("invoice.paid")).isTrue();
        assertThat(h.supports("invoice.payment_failed")).isTrue();
        assertThat(h.supports("customer.subscription.updated")).isTrue();
        assertThat(h.supports("customer.subscription.deleted")).isTrue();

        // Revendiqués par PaymentStripeWebhookHandler : ne jamais les intercepter.
        assertThat(h.supports("payment_intent.succeeded")).isFalse();
        assertThat(h.supports("charge.refunded")).isFalse();
    }

    @Test
    @DisplayName("checkout.session.completed n'appelle Stripe que par Subscription.retrieve, jamais par le réseau en test")
    void checkoutCompletedReadsSubscriptionThroughMockedRetrieve() {
        String data = "{\"id\":\"cs_1\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"MONTHLY\"}}";

        handler().handle(event("checkout.session.completed", data));

        stripeSubscriptions.verify(() -> Subscription.retrieve(SUBSCRIPTION_ID));
    }

    @Test
    @DisplayName("checkout.session.completed active l'abonnement pour l'utilisateur référencé")
    void checkoutCompletedActivates() {
        String data = "{\"id\":\"cs_1\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"MONTHLY\"}}";

        handler().handle(event("checkout.session.completed", data));

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
    }

    @Test
    @DisplayName("checkout.session.completed sans client_reference_id, avec metadata user_id absente sur l'abonnement, alerte l'admin sans activer")
    void checkoutWithoutUserReferenceIsIgnored() {
        String data = "{\"id\":\"cs_2\",\"payment_status\":\"paid\",\"customer\":\"cus_1\",\"subscription\":\"sub_x\"}";
        Subscription stripeSubscription = stripeSubscriptionWithMetadata(new HashMap<>());

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve("sub_x")).thenReturn(stripeSubscription);

            handler().handle(event("checkout.session.completed", data));
        }

        // Lever ici déclencherait sept relances puis une mise en DEAD_LETTER.
        verifyNoInteractions(subscriptionService);
        // De l'argent encaissé sans utilisateur identifiable doit être visible d'un humain.
        verify(adminAlertService).raise(eq("BILLING_CHECKOUT_UNRESOLVED_USER"), anyString(), anyMap());
    }

    @Test
    @DisplayName("invoice.paid renouvelle l'abonnement retrouvé")
    void invoicePaidRenews() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.PAST_DUE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"period_end\":1788000000}";

        handler().handle(event("invoice.paid", data));

        verify(subscriptionService).renew(eq(sub), any(Instant.class));
    }

    @Test
    @DisplayName("invoice.payment_failed passe en impayé sans couper l'accès")
    void invoiceFailedMarksPastDue() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_2\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("invoice.payment_failed", data));

        verify(subscriptionService).markPastDue(sub);
    }

    @Test
    @DisplayName("invoice.paid lit l'abonnement sous sa forme actuelle parent.subscription_details.subscription")
    void invoicePaidReadsSubscriptionFromParentSubscriptionDetails() {
        // Forme réelle envoyée par Stripe depuis 2025-03-31.basil : le champ racine
        // "subscription" a été retiré de Invoice, remplacé par ce chemin imbriqué.
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.PAST_DUE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_1\",\"parent\":{\"type\":\"subscription_details\","
                + "\"subscription_details\":{\"subscription\":\"" + SUBSCRIPTION_ID + "\"}},"
                + "\"period_end\":1788000000}";

        handler().handle(event("invoice.paid", data));

        verify(subscriptionService).renew(eq(sub), any(Instant.class));
    }

    @Test
    @DisplayName("invoice.payment_failed lit l'abonnement sous sa forme actuelle parent.subscription_details.subscription")
    void invoiceFailedReadsSubscriptionFromParentSubscriptionDetails() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_1\",\"parent\":{\"type\":\"subscription_details\","
                + "\"subscription_details\":{\"subscription\":\"" + SUBSCRIPTION_ID + "\"}}}";

        handler().handle(event("invoice.payment_failed", data));

        verify(subscriptionService).markPastDue(sub);
    }

    @Test
    @DisplayName("un abonnement inconnu est ignoré sans exception")
    void unknownSubscriptionIsIgnored() {
        when(repository.findByStripeSubscriptionId("sub_inconnu")).thenReturn(Optional.empty());
        String data = "{\"id\":\"in_3\",\"subscription\":\"sub_inconnu\"}";

        handler().handle(event("invoice.paid", data));

        verify(subscriptionService, never()).renew(any(), any());
    }

    @Test
    @DisplayName("customer.subscription.updated reporte la résiliation programmée")
    void subscriptionUpdatedReportsCancelAtPeriodEnd() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\",\"cancel_at_period_end\":true}";

        handler().handle(event("customer.subscription.updated", data));

        verify(subscriptionService).markCancelAtPeriodEnd(sub, true);
    }

    @Test
    @DisplayName("customer.subscription.deleted ferme l'abonnement")
    void subscriptionDeletedCancels() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("customer.subscription.deleted", data));

        verify(subscriptionService).cancel(sub);
    }

    @Test
    @DisplayName("un abonnement déjà fermé n'est pas fermé une seconde fois")
    void alreadyClosedSubscriptionIsNotCancelledAgain() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.CANCELED);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("customer.subscription.deleted", data));

        // Stripe rejoue ses événements : une seconde fermeture réécrirait audit_log.
        verify(subscriptionService, never()).cancel(any());
    }

    // --- Lecture du corps de l'événement ---

    @Test
    @DisplayName("un JSON de data object illisible n'entraîne aucune relance")
    void unreadableDataObjectJsonTriggersNoRetry() throws JsonProcessingException {
        ObjectMapper brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.readTree(anyString()))
                .thenThrow(new JsonProcessingException("JSON invalide") {});
        ProBillingStripeWebhookHandler handler =
                new ProBillingStripeWebhookHandler(repository, subscriptionService, brokenMapper, adminAlertService);
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\"}";

        // Lever ici déclencherait sept relances puis une mise en DEAD_LETTER.
        handler.handle(event("customer.subscription.deleted", data));

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("un événement sans objet de données, ou avec un objet vide, est ignoré sans exception")
    void missingOrEmptyDataObjectIsIgnoredWithoutException() {
        String withoutObjectKey = "{\"id\":\"evt_2\",\"object\":\"event\","
                + "\"type\":\"customer.subscription.deleted\",\"data\":{}}";

        handler().handle(ApiResource.GSON.fromJson(withoutObjectKey, Event.class));
        handler().handle(event("customer.subscription.deleted", "{}"));

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("un corps d'événement vide (ni null ni JSON) est ignoré sans exception")
    void blankRawJsonIsIgnoredWithoutException() {
        Event event = mock(Event.class);
        when(event.getId()).thenReturn("evt_9");
        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getRawJson()).thenReturn("   ");
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);

        handler().handle(event);

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("un data object dont le JSON brut vaut littéralement null est ignoré sans exception")
    void nullRawJsonIsIgnoredWithoutException() {
        Event event = mock(Event.class);
        when(event.getId()).thenReturn("evt_10");
        EventDataObjectDeserializer deserializer = mock(EventDataObjectDeserializer.class);
        when(deserializer.getRawJson()).thenReturn(null);
        when(event.getDataObjectDeserializer()).thenReturn(deserializer);

        handler().handle(event);

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("un type d'événement non pris en charge qui atteindrait quand même handle() est ignoré sans exception")
    void unsupportedEventTypeReachingHandleIsIgnoredWithoutException() {
        // Ne devrait jamais arriver en production (supports() filtre en amont dans le
        // dispatcher), mais handle() ne doit pas lever si l'appel se produit quand même.
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("customer.subscription.created", data));

        verifyNoInteractions(subscriptionService);
    }

    // --- Session Checkout ---

    @Test
    @DisplayName("un client_reference_id qui n'est pas un UUID, sans repli metadata exploitable, alerte l'admin sans activer")
    void nonUuidClientReferenceIsIgnoredWithoutRetry() {
        String data = "{\"id\":\"cs_3\",\"payment_status\":\"paid\",\"client_reference_id\":\"pas-un-uuid\","
                + "\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";
        Subscription stripeSubscription = stripeSubscriptionWithMetadata(new HashMap<>());

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(stripeSubscription);

            handler().handle(event("checkout.session.completed", data));
        }

        verifyNoInteractions(subscriptionService);
        verify(adminAlertService).raise(eq("BILLING_CHECKOUT_UNRESOLVED_USER"), anyString(), anyMap());
    }

    @Test
    @DisplayName("client_reference_id absent : repli sur la métadonnée user_id de l'abonnement Stripe")
    void missingClientReferenceFallsBackToSubscriptionMetadataUserId() {
        String data = "{\"id\":\"cs_11\",\"payment_status\":\"paid\",\"customer\":\"cus_1\","
                + "\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";
        Map<String, String> metadata = new HashMap<>();
        metadata.put("user_id", USER_ID.toString());
        Subscription stripeSubscription = stripeSubscriptionWithMetadata(metadata);

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(stripeSubscription);

            handler().handle(event("checkout.session.completed", data));
        }

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
        verifyNoInteractions(adminAlertService);
    }

    @Test
    @DisplayName("client_reference_id non-UUID : repli sur la métadonnée user_id de l'abonnement Stripe")
    void nonUuidClientReferenceFallsBackToSubscriptionMetadataUserId() {
        String data = "{\"id\":\"cs_12\",\"payment_status\":\"paid\",\"client_reference_id\":\"pas-un-uuid\","
                + "\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";
        Map<String, String> metadata = new HashMap<>();
        metadata.put("user_id", USER_ID.toString());
        Subscription stripeSubscription = stripeSubscriptionWithMetadata(metadata);

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(stripeSubscription);

            handler().handle(event("checkout.session.completed", data));
        }

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
        verifyNoInteractions(adminAlertService);
    }

    @Test
    @DisplayName("une session Checkout sans identifiant client Stripe est ignorée")
    void checkoutWithoutStripeCustomerIsIgnored() {
        String data = "{\"id\":\"cs_4\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("une session Checkout sans abonnement Stripe est ignorée")
    void checkoutWithoutStripeSubscriptionIsIgnored() {
        String data = "{\"id\":\"cs_5\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\"}";

        handler().handle(event("checkout.session.completed", data));

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("une session Checkout avec un identifiant client explicitement `null` en JSON est ignorée")
    void checkoutWithExplicitJsonNullCustomerIsIgnored() {
        String data = "{\"id\":\"cs_5b\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":null,\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("une session Checkout avec un cycle annuel active l'abonnement en YEARLY")
    void checkoutWithYearlyBillingCycleActivatesAsYearly() {
        String data = "{\"id\":\"cs_8\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"YEARLY\"}}";

        handler().handle(event("checkout.session.completed", data));

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.YEARLY), any(Instant.class));
    }

    @Test
    @DisplayName("une session Checkout sans métadonnée de cycle active quand même l'abonnement, en mensuel")
    void checkoutWithoutBillingCycleMetadataActivatesAsMonthly() {
        String data = "{\"id\":\"cs_6\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
    }

    @Test
    @DisplayName("une métadonnée de cycle de facturation inconnue active quand même l'abonnement, en mensuel")
    void checkoutWithUnknownBillingCycleMetadataActivatesAsMonthly() {
        String data = "{\"id\":\"cs_7\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"WEEKLY\"}}";

        handler().handle(event("checkout.session.completed", data));

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
    }

    // --- Statut de paiement (SEPA notamment : checkout.session.completed peut arriver "unpaid") ---

    @Test
    @DisplayName("payment_status=unpaid (ex: prélèvement SEPA en attente) n'accorde pas l'accès")
    void checkoutWithUnpaidPaymentStatusIsIgnored() {
        String data = "{\"id\":\"cs_9\",\"payment_status\":\"unpaid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        // L'activation viendra du invoice.paid correspondant, une fois l'argent encaissé.
        verifyNoInteractions(subscriptionService);
    }

    @Test
    @DisplayName("payment_status=no_payment_required (essai gratuit, coupon 100%) active l'abonnement")
    void checkoutWithNoPaymentRequiredStatusActivates() {
        String data = "{\"id\":\"cs_10\",\"payment_status\":\"no_payment_required\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        verify(subscriptionService).activateFromStripe(
                eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
    }

    @Test
    @DisplayName("payment_status absent du payload : comportement prudent, aucune activation")
    void checkoutWithoutPaymentStatusFieldIsIgnored() {
        // On ne sait pas si l'argent est encaissé : mieux vaut ne pas accorder l'accès
        // et laisser invoice.paid l'activer une fois la certitude acquise, plutôt que
        // de risquer un accès gratuit si le champ venait à manquer pour une raison
        // qu'on n'a pas anticipée.
        String data = "{\"id\":\"cs_13\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("checkout.session.completed", data));

        verifyNoInteractions(subscriptionService);
    }

    // --- Facture ---

    @Test
    @DisplayName("une facture payée sans échéance renouvelle quand même, avec une échéance de repli")
    void invoicePaidWithoutPeriodEndRenewsWithFallbackDeadline() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_4\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("invoice.paid", data));

        ArgumentCaptor<Instant> periodEnd = ArgumentCaptor.forClass(Instant.class);
        verify(subscriptionService).renew(eq(sub), periodEnd.capture());
        assertThat(periodEnd.getValue())
                .isAfter(Instant.now().plus(31, ChronoUnit.DAYS))
                .isBefore(Instant.now().plus(33, ChronoUnit.DAYS));
    }

    @Test
    @DisplayName("invoice.paid lit l'échéance de service dans lines.data[0].period.end, pas period_end racine")
    void invoicePaidUsesLineItemPeriodEndOverRootPeriodEnd() {
        // period_end racine = fin de la période d'USAGE facturée (proche de maintenant
        // au moment du renouvellement) ; lines.data[0].period.end = fin de la nouvelle
        // période de SERVICE (ce qu'on doit stocker comme currentPeriodEnd).
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        long rootPeriodEnd = Instant.now().getEpochSecond();
        long lineItemPeriodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        String data = "{\"id\":\"in_6\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"period_end\":" + rootPeriodEnd
                + ",\"lines\":{\"data\":[{\"id\":\"il_1\",\"period\":{\"start\":1000,\"end\":"
                + lineItemPeriodEnd + "}}]}}";

        handler().handle(event("invoice.paid", data));

        verify(subscriptionService).renew(eq(sub), eq(Instant.ofEpochSecond(lineItemPeriodEnd)));
    }

    @Test
    @DisplayName("invoice.paid replie sur period_end racine quand lines.data[0].period.end est absent")
    void invoicePaidFallsBackToRootPeriodEndWhenLineItemMissing() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        long rootPeriodEnd = Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond();
        String data = "{\"id\":\"in_7\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"period_end\":" + rootPeriodEnd + ",\"lines\":{\"data\":[]}}";

        handler().handle(event("invoice.paid", data));

        verify(subscriptionService).renew(eq(sub), eq(Instant.ofEpochSecond(rootPeriodEnd)));
    }

    @Test
    @DisplayName("un impayé déjà signalé PAST_DUE n'est pas re-signalé")
    void invoiceFailedOnAlreadyPastDueSubscriptionIsNotReReported() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.PAST_DUE);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"in_5\",\"subscription\":\"" + SUBSCRIPTION_ID + "\"}";

        handler().handle(event("invoice.payment_failed", data));

        // Stripe rejoue ses événements : un second impayé ne doit pas relancer un dunning déjà en cours.
        verify(subscriptionService, never()).markPastDue(any());
    }

    // --- Abonnement ---

    @Test
    @DisplayName("une résiliation programmée déjà à jour n'est pas réécrite")
    void subscriptionUpdateWithUnchangedCancelAtPeriodEndIsNotRewritten() {
        ProSubscriptionEntity sub = existingSubscription(ProSubscriptionStatus.ACTIVE);
        sub.setCancelAtPeriodEnd(true);
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.of(sub));
        String data = "{\"id\":\"" + SUBSCRIPTION_ID + "\",\"cancel_at_period_end\":true}";

        handler().handle(event("customer.subscription.updated", data));

        verify(subscriptionService, never()).markCancelAtPeriodEnd(any(), anyBoolean());
    }

    @Test
    @DisplayName("un événement d'abonnement sans identifiant du tout est ignoré sans exception")
    void subscriptionEventWithoutAnyIdentifierIsIgnoredWithoutException() {
        String data = "{\"cancel_at_period_end\":true}";

        handler().handle(event("customer.subscription.updated", data));

        verifyNoInteractions(repository, subscriptionService);
    }

    // --- Audit doublons 01/11 : deux sessions Checkout payées pour le même utilisateur ---

    private static final String NEW_SUBSCRIPTION_ID = "sub_new";

    private static String paidCheckoutFor(String subscriptionId) {
        return "{\"id\":\"cs_dup\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + subscriptionId
                + "\",\"metadata\":{\"billing_cycle\":\"MONTHLY\"}}";
    }

    private static Subscription stripeSubscription(String status) {
        Subscription sub = mock(Subscription.class);
        org.mockito.Mockito.lenient().when(sub.getStatus()).thenReturn(status);
        org.mockito.Mockito.lenient().when(sub.getLatestInvoice()).thenReturn("in_dup");
        return sub;
    }

    @Test
    @DisplayName("un second abonnement payé alors que le premier vit chez Stripe est résilié, jamais activé")
    void secondPaidCheckoutWhileFirstSubscriptionIsLive_isCanceledNotActivated() throws Exception {
        when(repository.findByUserId(USER_ID)).thenReturn(Optional.of(existingSubscription(ProSubscriptionStatus.ACTIVE)));
        Subscription live = stripeSubscription("active");
        Subscription duplicate = stripeSubscription("active");

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(live);
            subStatic.when(() -> Subscription.retrieve(NEW_SUBSCRIPTION_ID)).thenReturn(duplicate);

            handler().handle(event("checkout.session.completed", paidCheckoutFor(NEW_SUBSCRIPTION_ID)));
        }

        verify(duplicate).cancel();
        verify(live, never()).cancel();
        verify(subscriptionService, never()).activateFromStripe(any(), any(), any(), any(), any());
        ArgumentCaptor<Map<String, Object>> context = ArgumentCaptor.forClass(Map.class);
        verify(adminAlertService).raise(eq("BILLING_DUPLICATE_SUBSCRIPTION"), anyString(), context.capture());
        assertThat(context.getValue()).containsEntry("canceledSubscriptionId", NEW_SUBSCRIPTION_ID)
                .containsEntry("keptSubscriptionId", SUBSCRIPTION_ID)
                .containsEntry("invoiceToRefund", "in_dup");
    }

    @Test
    @DisplayName("un doublon déjà résilié (rejeu de l'événement) n'est pas résilié une seconde fois")
    void duplicateAlreadyCanceled_isNotCanceledAgain() throws Exception {
        when(repository.findByUserId(USER_ID)).thenReturn(Optional.of(existingSubscription(ProSubscriptionStatus.ACTIVE)));
        Subscription live = stripeSubscription("active");
        Subscription duplicate = stripeSubscription("canceled");

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(live);
            subStatic.when(() -> Subscription.retrieve(NEW_SUBSCRIPTION_ID)).thenReturn(duplicate);

            handler().handle(event("checkout.session.completed", paidCheckoutFor(NEW_SUBSCRIPTION_ID)));
        }

        verify(duplicate, never()).cancel();
        verify(subscriptionService, never()).activateFromStripe(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("l'abonnement enregistré n'existe plus chez Stripe : le nouveau est activé normalement")
    void recordedSubscriptionDeadAtStripe_newOneIsActivated() throws Exception {
        when(repository.findByUserId(USER_ID)).thenReturn(Optional.of(existingSubscription(ProSubscriptionStatus.ACTIVE)));
        Subscription dead = stripeSubscription("canceled");

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dead);

            handler().handle(event("checkout.session.completed", paidCheckoutFor(NEW_SUBSCRIPTION_ID)));
        }

        verify(subscriptionService).activateFromStripe(eq(USER_ID), eq("cus_1"), eq(NEW_SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
        verify(adminAlertService, never()).raise(eq("BILLING_DUPLICATE_SUBSCRIPTION"), anyString(), anyMap());
    }

    @Test
    @DisplayName("rejeu du checkout de l'abonnement déjà enregistré : réactivation idempotente, pas de contrôle de doublon (un seul appel Stripe, pour dater la période)")
    void replayOfTheRecordedSubscription_isActivatedWithoutDuplicateCheck() {
        when(repository.findByUserId(USER_ID)).thenReturn(Optional.of(existingSubscription(ProSubscriptionStatus.ACTIVE)));
        Subscription dated = stripeSubscriptionDated(null, Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond());

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dated);
            handler().handle(event("checkout.session.completed", paidCheckoutFor(SUBSCRIPTION_ID)));
            // Le seul appel est la lecture de la date ; l'abonnement n'est jamais résilié comme doublon.
            subStatic.verify(() -> Subscription.retrieve(anyString()), org.mockito.Mockito.times(1));
        }

        verify(subscriptionService).activateFromStripe(eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), any(Instant.class));
    }

    @Test
    @DisplayName("abonnement enregistré illisible chez Stripe : exception pour rejouer l'événement, rien activé ni résilié")
    void recordedSubscriptionUnreadable_throwsSoTheEventIsReplayed() {
        when(repository.findByUserId(USER_ID)).thenReturn(Optional.of(existingSubscription(ProSubscriptionStatus.ACTIVE)));

        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID))
                    .thenThrow(new com.stripe.exception.ApiConnectionException("timeout"));

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    handler().handle(event("checkout.session.completed", paidCheckoutFor(NEW_SUBSCRIPTION_ID))))
                    .isInstanceOf(IllegalStateException.class);
        }

        verify(subscriptionService, never()).activateFromStripe(any(), any(), any(), any(), any());
    }

    // --- Première période : lue chez Stripe, car invoice.paid peut précéder la session (essai) ---

    private static Subscription stripeSubscriptionDated(Long trialEnd, Long itemPeriodEnd) {
        Subscription sub = mock(Subscription.class);
        // lenient : selon le cas, le trial_end ou la ligne de l'abonnement n'est pas lu.
        org.mockito.Mockito.lenient().when(sub.getTrialEnd()).thenReturn(trialEnd);
        if (itemPeriodEnd != null) {
            com.stripe.model.SubscriptionItem item = mock(com.stripe.model.SubscriptionItem.class);
            org.mockito.Mockito.lenient().when(item.getCurrentPeriodEnd()).thenReturn(itemPeriodEnd);
            com.stripe.model.SubscriptionItemCollection items = mock(com.stripe.model.SubscriptionItemCollection.class);
            org.mockito.Mockito.lenient().when(items.getData()).thenReturn(java.util.List.of(item));
            org.mockito.Mockito.lenient().when(sub.getItems()).thenReturn(items);
        }
        return sub;
    }

    private static String paidCheckout() {
        return "{\"id\":\"cs_t\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"MONTHLY\"}}";
    }

    private Instant activatedPeriodEnd() {
        ArgumentCaptor<Instant> end = ArgumentCaptor.forClass(Instant.class);
        verify(subscriptionService).activateFromStripe(eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.MONTHLY), end.capture());
        return end.getValue();
    }

    @Test
    @DisplayName("invoice.paid de l'essai reçu avant la session : la fin de période est le trial_end (90 jours)")
    void invoicePaidBeforeSessionStillLeavesTrialEnd() {
        long trialEnd = Instant.now().plus(90, ChronoUnit.DAYS).getEpochSecond();
        when(repository.findByStripeSubscriptionId(SUBSCRIPTION_ID)).thenReturn(Optional.empty());
        ProBillingStripeWebhookHandler h = handler();

        // La facture à 0 € arrive d'abord : aucune ligne, elle est abandonnée.
        h.handle(event("invoice.paid", "{\"id\":\"in_0\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"period_end\":" + trialEnd + "}"));
        verify(subscriptionService, never()).renew(any(), any());

        Subscription dated = stripeSubscriptionDated(trialEnd, Instant.now().plus(32, ChronoUnit.DAYS).getEpochSecond());
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dated);
            h.handle(event("checkout.session.completed", paidCheckout()));
        }

        assertThat(activatedPeriodEnd()).isEqualTo(Instant.ofEpochSecond(trialEnd));
    }

    @Test
    @DisplayName("abonnement sans essai : la fin de période est current_period_end de l'abonnement")
    void subscriptionWithoutTrialUsesCurrentPeriodEnd() {
        long periodEnd = Instant.now().plus(31, ChronoUnit.DAYS).getEpochSecond();

        Subscription dated = stripeSubscriptionDated(null, periodEnd);
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dated);
            handler().handle(event("checkout.session.completed", paidCheckout()));
        }

        assertThat(activatedPeriodEnd()).isEqualTo(Instant.ofEpochSecond(periodEnd));
    }

    @Test
    @DisplayName("trial_end déjà passé (événement rejoué) : on prend current_period_end")
    void elapsedTrialEndFallsBackToCurrentPeriodEnd() {
        long past = Instant.now().minus(2, ChronoUnit.DAYS).getEpochSecond();
        long periodEnd = Instant.now().plus(20, ChronoUnit.DAYS).getEpochSecond();

        Subscription dated = stripeSubscriptionDated(past, periodEnd);
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dated);
            handler().handle(event("checkout.session.completed", paidCheckout()));
        }

        assertThat(activatedPeriodEnd()).isEqualTo(Instant.ofEpochSecond(periodEnd));
    }

    @Test
    @DisplayName("appel Stripe en échec : la borne provisoire de 32 jours est gardée, sans lever d'exception")
    void stripeFailureKeepsProvisionalEnd() {
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID))
                    .thenThrow(new com.stripe.exception.ApiConnectionException("réseau coupé"));
            handler().handle(event("checkout.session.completed", paidCheckout()));
        }

        Instant end = activatedPeriodEnd();
        assertThat(end).isBetween(Instant.now().plus(31, ChronoUnit.DAYS), Instant.now().plus(33, ChronoUnit.DAYS));
    }

    @Test
    @DisplayName("abonnement annuel sans date lisible : borne provisoire de 366 jours")
    void yearlyWithoutUsableDatesKeepsProvisionalEnd() {
        String data = "{\"id\":\"cs_y\",\"payment_status\":\"paid\",\"client_reference_id\":\"" + USER_ID
                + "\",\"customer\":\"cus_1\",\"subscription\":\"" + SUBSCRIPTION_ID
                + "\",\"metadata\":{\"billing_cycle\":\"YEARLY\"}}";

        Subscription dated = stripeSubscriptionDated(null, null);
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(dated);
            handler().handle(event("checkout.session.completed", data));
        }

        ArgumentCaptor<Instant> end = ArgumentCaptor.forClass(Instant.class);
        verify(subscriptionService).activateFromStripe(eq(USER_ID), eq("cus_1"), eq(SUBSCRIPTION_ID),
                eq(BillingCycle.YEARLY), end.capture());
        assertThat(end.getValue()).isBetween(Instant.now().plus(365, ChronoUnit.DAYS), Instant.now().plus(367, ChronoUnit.DAYS));
    }

    @Test
    @DisplayName("abonnement introuvable chez Stripe (réponse nulle) : borne provisoire")
    void nullStripeSubscriptionKeepsProvisionalEnd() {
        {
            MockedStatic<Subscription> subStatic = stripeSubscriptions;
            subStatic.when(() -> Subscription.retrieve(SUBSCRIPTION_ID)).thenReturn(null);
            handler().handle(event("checkout.session.completed", paidCheckout()));
        }

        assertThat(activatedPeriodEnd()).isAfter(Instant.now().plus(31, ChronoUnit.DAYS));
    }
}

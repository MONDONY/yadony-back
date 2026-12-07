package com.yadony.api.billing;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.billing.ProTrialPolicy.TrialKind;
import com.yadony.api.billing.ProTrialPolicy.TrialOffer;
import com.yadony.api.billing.port.CompanyStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * La règle d'éligibilité à l'essai, testée seule.
 *
 * <p>Elle vit ici plutôt que dans {@code StripeBillingService} parce que deux appelants la
 * partagent : le Checkout et {@code GET /billing/subscription}. Une divergence entre les
 * deux ferait annoncer au portail un essai que Stripe refuserait — d'où une classe unique,
 * et des tests qui portent sur elle.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProTrialPolicy — qui a droit à l'essai gratuit")
class ProTrialPolicyTest {

    private static final UUID USER_ID = UUID.randomUUID();

    @Mock UserRepository userRepository;
    @Mock ProSubscriptionRepository subscriptionRepository;
    @Mock CompanyStatus companyStatus;

    private BillingProperties withTrial(Integer days, Integer companyDays) {
        return new BillingProperties(false, 60, 5, "price_m", "price_y",
                "https://yadony.com/pro/ok", "https://yadony.com/pro/ko",
                "https://yadony.com/pro/parametres/abonnement", days, companyDays);
    }

    private ProTrialPolicy policy(Integer trialDays) {
        return new ProTrialPolicy(userRepository, subscriptionRepository, withTrial(trialDays, null),
                companyStatus);
    }

    private ProTrialPolicy companyPolicy(Integer trialDays, Integer companyDays) {
        return new ProTrialPolicy(userRepository, subscriptionRepository, withTrial(trialDays, companyDays),
                companyStatus);
    }

    private void travelerWith(int trips) {
        UserEntity user = new UserEntity();
        user.setTotalTrips(trips);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
    }

    private ProSubscriptionEntity subscriptionWithCustomer(String customerId) {
        ProSubscriptionEntity sub = new ProSubscriptionEntity();
        sub.setUserId(USER_ID);
        sub.setStatus(ProSubscriptionStatus.EXPIRED);
        sub.setSource(ProSubscriptionSource.STRIPE);
        sub.setStripeCustomerId(customerId);
        return sub;
    }

    private Optional<TrialOffer> offer(ProTrialPolicy policy) {
        return policy.offerFor(USER_ID);
    }

    @Test
    @DisplayName("un trajet réalisé et jamais client Stripe : essai standard de 7 jours")
    void completedTripAndNeverPaidIsEligible() {
        travelerWith(1);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(policy(7))).contains(new TrialOffer(7L, TrialKind.STANDARD));
    }

    @Test
    @DisplayName("aucun trajet réalisé : pas d'essai")
    void noCompletedTripIsNotEligible() {
        travelerWith(0);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(policy(7))).isEmpty();
    }

    /**
     * L'identifiant client Stripe survit volontairement à une résiliation. Sans cette
     * condition, résilier puis se réabonner rendrait l'essai renouvelable sans fin.
     */
    @Test
    @DisplayName("ancien client Stripe : pas d'essai, même avec des trajets")
    void formerStripeCustomerIsNotEligible() {
        when(subscriptionRepository.findByUserId(USER_ID))
                .thenReturn(Optional.of(subscriptionWithCustomer("cus_123")));

        assertThat(offer(policy(7))).isEmpty();
    }

    @Test
    @DisplayName("un identifiant client vide ne vaut pas un passé de client payant")
    void blankCustomerIdDoesNotCount() {
        travelerWith(1);
        when(subscriptionRepository.findByUserId(USER_ID))
                .thenReturn(Optional.of(subscriptionWithCustomer("   ")));

        assertThat(offer(policy(7))).contains(new TrialOffer(7L, TrialKind.STANDARD));
    }

    @Test
    @DisplayName("aucun essai configuré : personne n'est éligible, et la base n'est même pas lue")
    void disabledTrialShortCircuits() {
        assertThat(offer(policy(0))).isEmpty();
        assertThat(offer(policy(null))).isEmpty();
        verifyNoInteractions(userRepository, subscriptionRepository, companyStatus);
    }

    @Test
    @DisplayName("utilisateur introuvable : pas d'essai, jamais d'exception")
    void unknownUserIsNotEligible() {
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());
        when(userRepository.findById(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(policy(7))).isEmpty();
    }

    @Test
    @DisplayName("société sans aucun trajet : 90 jours, nature COMPANY, sans condition de trajet")
    void companyWithoutTripGetsCompanyTrial() {
        when(companyStatus.isCompany(USER_ID)).thenReturn(true);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(7, 90))).contains(new TrialOffer(90L, TrialKind.COMPANY));
        // La règle standard (trajet réalisé) n'est jamais consultée pour une société qui a son essai.
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("société : l'essai de société ne dépend pas de l'essai standard")
    void companyTrialIsIndependentFromStandardTrial() {
        when(companyStatus.isCompany(USER_ID)).thenReturn(true);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(null, 90))).contains(new TrialOffer(90L, TrialKind.COMPANY));
        assertThat(offer(companyPolicy(0, 30))).contains(new TrialOffer(30L, TrialKind.COMPANY));
    }

    @Test
    @DisplayName("société déjà cliente Stripe : aucun essai, ni de société ni standard")
    void companyThatWasAStripeCustomerHasNoTrial() {
        when(subscriptionRepository.findByUserId(USER_ID))
                .thenReturn(Optional.of(subscriptionWithCustomer("cus_123")));

        assertThat(offer(companyPolicy(7, 90))).isEmpty();
    }

    @Test
    @DisplayName("société, essai de société coupé (absent, nul) : retombe sur la règle standard")
    void companyWithoutCompanyTrialFallsBackToStandardRule() {
        travelerWith(2);
        lenient().when(companyStatus.isCompany(USER_ID)).thenReturn(true);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(7, null))).contains(new TrialOffer(7L, TrialKind.STANDARD));
        assertThat(offer(companyPolicy(7, 0))).contains(new TrialOffer(7L, TrialKind.STANDARD));
    }

    @Test
    @DisplayName("société sans trajet, essai de société coupé : pas d'essai (règle standard)")
    void companyWithoutTripAndWithoutCompanyTrialHasNoTrial() {
        travelerWith(0);
        lenient().when(companyStatus.isCompany(USER_ID)).thenReturn(true);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(7, null))).isEmpty();
    }

    @Test
    @DisplayName("non-société : règle standard inchangée, nature STANDARD")
    void nonCompanyKeepsStandardRule() {
        travelerWith(1);
        when(companyStatus.isCompany(USER_ID)).thenReturn(false);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(7, 90))).contains(new TrialOffer(7L, TrialKind.STANDARD));
    }

    @Test
    @DisplayName("non-société sans trajet : pas d'essai malgré l'essai de société configuré")
    void nonCompanyWithoutTripHasNoTrial() {
        travelerWith(0);
        when(companyStatus.isCompany(USER_ID)).thenReturn(false);
        when(subscriptionRepository.findByUserId(USER_ID)).thenReturn(Optional.empty());

        assertThat(offer(companyPolicy(7, 90))).isEmpty();
    }
}

package com.yadony.api.billing;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.billing.port.CompanyStatus;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Décide si un utilisateur a droit à l'essai gratuit, et pour combien de jours.
 *
 * <p>Une seule classe porte la règle, et les deux appelants la partagent : le Checkout
 * ({@link StripeBillingService}) et l'état d'abonnement lu par le portail
 * ({@code GET /billing/subscription}). Dupliquer la condition les laisserait diverger —
 * le portail annoncerait « 7 jours offerts » à quelqu'un que Stripe facturerait
 * immédiatement, ce qui est bien pire que de ne rien annoncer du tout.
 */
@Component
public class ProTrialPolicy {

    /**
     * Nombre de trajets réalisés exigé pour prétendre à l'essai.
     *
     * <p>{@code users.total_trips} est incrémenté une seule fois par trajet physique, à la
     * première livraison confirmée sur une annonce et après commit
     * ({@code TravelerStatsListener}). Plusieurs colis sur un même trajet ne comptent donc
     * que pour un, et un trajet annulé n'a jamais été compté.
     */
    private static final int REQUIRED_COMPLETED_TRIPS = 1;

    private final UserRepository userRepository;
    private final ProSubscriptionRepository subscriptionRepository;
    private final BillingProperties properties;
    private final CompanyStatus companyStatus;

    public ProTrialPolicy(UserRepository userRepository,
                          ProSubscriptionRepository subscriptionRepository,
                          BillingProperties properties,
                          CompanyStatus companyStatus) {
        this.userRepository = userRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.properties = properties;
        this.companyStatus = companyStatus;
    }

    /**
     * L'essai auquel cet utilisateur a droit (durée et nature), ou vide s'il n'y a pas droit.
     *
     * <p>Un seul calcul rend les deux : la durée et la nature ne peuvent pas diverger, et
     * l'utilisateur n'est lu qu'une fois par appel.
     *
     * <p>Règle, dans l'ordre :
     * <ol>
     *   <li>jamais client Stripe, pour tout le monde. L'identifiant client survit à une résiliation
     *       ({@code purgeTransverseFields} le conserve volontairement) : sans cette condition,
     *       résilier puis se réabonner rendrait l'essai renouvelable sans fin ;</li>
     *   <li>une société ({@code CompanyStatus}) dont l'essai propre est configuré
     *       ({@code yadony.billing.company-trial-days}, 90 jours par défaut) l'obtient sans aucun
     *       trajet réalisé : nature {@link TrialKind#COMPANY} ;</li>
     *   <li>sinon, règle standard : un essai configuré ({@code yadony.billing.trial-days}) et au
     *       moins un trajet réalisé, l'essai récompensant un usage réel : nature
     *       {@link TrialKind#STANDARD}. C'est aussi la règle d'une société quand l'essai des
     *       sociétés est coupé (réglage absent, nul ou à 0) : on retrouve le comportement d'avant.</li>
     * </ol>
     *
     * <p>Ne pas y avoir droit n'empêche jamais de s'abonner : le Checkout part simplement
     * sans essai, et l'utilisateur est PRO dès le premier paiement.
     */
    public Optional<TrialOffer> offerFor(UUID userId) {
        Long companyDays = properties.companyTrialDaysOrNull();
        Long standardDays = properties.trialDaysOrNull();
        if (companyDays == null && standardDays == null) {
            return Optional.empty();
        }
        if (hasBeenStripeCustomer(userId)) {
            return Optional.empty();
        }
        if (companyDays != null && companyStatus.isCompany(userId)) {
            return Optional.of(new TrialOffer(companyDays, TrialKind.COMPANY));
        }
        if (standardDays != null && hasCompletedTrip(userId)) {
            return Optional.of(new TrialOffer(standardDays, TrialKind.STANDARD));
        }
        return Optional.empty();
    }

    /** Les deux familles d'essai exposées au portail. */
    public enum TrialKind {
        STANDARD,
        COMPANY
    }

    /** Un essai accordé : sa durée en jours et sa nature (le portail en tire ses libellés). */
    public record TrialOffer(long days, TrialKind kind) {}

    private boolean hasCompletedTrip(UUID userId) {
        return userRepository.findById(userId)
                .map(user -> user.getTotalTrips() >= REQUIRED_COMPLETED_TRIPS)
                .orElse(false);
    }

    private boolean hasBeenStripeCustomer(UUID userId) {
        return subscriptionRepository.findByUserId(userId)
                .map(ProSubscriptionEntity::getStripeCustomerId)
                .filter(id -> !id.isBlank())
                .isPresent();
    }
}

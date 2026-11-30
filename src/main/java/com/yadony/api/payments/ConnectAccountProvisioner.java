package com.yadony.api.payments;

import com.stripe.exception.StripeException;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.payments.dto.ConnectAccountTokenDraftResponse;

/**
 * Seul point de contact pour la création d'un compte Stripe Connect voyageur.
 * {@link PaymentService} ne sait pas comment le compte est provisionné : il reçoit
 * un identifiant {@code acct_...} et l'enregistre.
 *
 * <p>La méthode rend un {@code String} et non un objet {@code Account} : l'appelant
 * ne consomme que l'identifiant. Rendre le type v1 {@code com.stripe.model.Account}
 * imposerait, depuis une création v2, soit un {@code Account.retrieve} superflu,
 * soit la fabrication d'un objet v1 à partir d'un {@code v2.core.Account}, qui est
 * un type distinct.
 */
public interface ConnectAccountProvisioner {

    /**
     * @param accountToken account token Stripe v2 émis par l'application avec la clé publiable.
     *                     Obligatoire pour les pays qui exigent la configuration marchande
     *                     (US, Canada), ignoré ailleurs.
     * @return l'identifiant du compte connecté créé ({@code acct_...})
     */
    String provision(UserEntity user, String accountToken) throws StripeException;

    /**
     * Contenu de l'account token que l'application doit créer avant {@link #provision}.
     * Ne crée rien chez Stripe ; applique les mêmes gardes que {@link #provision}.
     */
    ConnectAccountTokenDraftResponse tokenDraft(UserEntity user);
}

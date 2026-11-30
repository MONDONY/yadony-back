package com.yadony.api.payments.dto;

/**
 * Ce que l'application doit mettre dans l'account token Stripe avant de créer le compte
 * connecté (US / Canada).
 *
 * <p>En production, Stripe n'accepte un account token que s'il est créé avec la clé
 * <em>publiable</em> ({@code token_must_be_created_with_publishable_key}) : seul le client peut
 * donc l'émettre. Le back garde la main sur le contenu (garde KYC, pays, e-mail de contact lu
 * chez Firebase, nom vérifié) et le rend ici, sans rien créer chez Stripe.
 *
 * @param tokenRequired    faux quand aucun token n'est à créer (zone euro, Suisse, Royaume-Uni,
 *                         ou compte déjà créé) : les autres champs sont alors {@code null}.
 * @param stripeApiVersion version d'API à envoyer dans l'en-tête {@code Stripe-Version} de
 *                         {@code POST /v2/core/account_tokens}, la même que celle du SDK du back.
 * @param contactEmail     e-mail de contact du compte ({@code contact_email} du token).
 * @param entityType       {@code individual} ou {@code company} ({@code identity.entity_type}).
 * @param givenName        prénom ({@code identity.individual.given_name}), absent pour un compte pro.
 * @param surname          nom ({@code identity.individual.surname}), absent pour un compte pro.
 */
public record ConnectAccountTokenDraftResponse(
        boolean tokenRequired,
        String stripeApiVersion,
        String contactEmail,
        String entityType,
        String givenName,
        String surname
) {

    /** Aucun token à créer : le compte se crée sans corps, comme avant. */
    public static ConnectAccountTokenDraftResponse notRequired() {
        return new ConnectAccountTokenDraftResponse(false, null, null, null, null, null);
    }
}

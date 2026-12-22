package com.yadony.api.common.rewards;

/** Source des conditions du parrainage : {@code referral/} en dépend, pas du paquet qui les stocke. */
public interface ReferralTermsProvider {

    /** Conditions en vigueur maintenant. */
    ReferralTerms current();
}

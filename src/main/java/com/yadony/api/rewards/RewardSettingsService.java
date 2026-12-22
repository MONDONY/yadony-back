package com.yadony.api.rewards;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.rewards.ReferralTerms;
import com.yadony.api.common.rewards.ReferralTermsProvider;
import com.yadony.api.promo.PromoDiscountKind;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Réglages des récompenses de parrainage (ligne unique {@code reward_settings}) et source des conditions
 * en vigueur pour {@code referral/} via {@link ReferralTermsProvider}.
 *
 * <p><b>Cache</b> : {@code reward-settings}, une entrée ({@code terms}). Vidé APRÈS le commit de chaque
 * écriture (vidé avant, un appel concurrent le repeuplerait avec l'ancien état) ; la TTL de 30 s n'est
 * qu'un filet si plusieurs instances tournent.
 *
 * <p><b>Ligne absente</b> (base de test H2 sans Flyway, restauration partielle) : les valeurs historiques,
 * celles de V442, pour que le parrainage continue de fonctionner comme avant.
 */
@Service
public class RewardSettingsService implements ReferralTermsProvider {

    static final String CACHE = "reward-settings";
    private static final String CACHE_KEY = "terms";

    static final String AUDIT_ENTITY = "REWARD_SETTINGS";
    /** Identifiant fixe de l'entrée d'audit : la table n'a qu'une ligne et son id n'est pas un UUID. */
    static final UUID AUDIT_ENTITY_ID = new UUID(0L, 1L);
    static final String AUDIT_ACTION = "REWARD_SETTINGS_UPDATED";

    static final String INVALID_CODE = "reward-settings-invalid";
    private static final String INVALID_KEY = "problem.reward-settings-invalid";

    static final String WALLET_CURRENCY = "EUR";
    private static final BigDecimal MIN_WALLET_EUR = new BigDecimal("0.50");
    private static final BigDecimal MAX_WALLET_EUR = new BigDecimal("50");
    private static final BigDecimal MAX_BUDGET_EUR = new BigDecimal("1000000");
    private static final int MAX_PERCENT_PRICE = 20;
    private static final int MAX_PERCENT_FEE = 100;
    private static final int MIN_VALIDITY_MONTHS = 1;
    private static final int MAX_VALIDITY_MONTHS = 24;
    private static final int MIN_REFEREES = 1;
    private static final int MAX_REFEREES = 500;
    private static final int MAX_ALERT_PERCENT = 100;

    private final RewardSettingsRepository repository;
    private final AuditService auditService;
    private final CacheManager cacheManager;

    public RewardSettingsService(RewardSettingsRepository repository, AuditService auditService,
                                 CacheManager cacheManager) {
        this.repository = repository;
        this.auditService = auditService;
        this.cacheManager = cacheManager;
    }

    // ── Lecture ──────────────────────────────────────────────────────────────────

    @Override
    public ReferralTerms current() {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache != null) {
            ReferralTerms cached = cache.get(CACHE_KEY, ReferralTerms.class);
            if (cached != null) {
                return cached;
            }
        }
        ReferralTerms terms = toTerms(get());
        if (cache != null) {
            cache.put(CACHE_KEY, terms);
        }
        return terms;
    }

    /** Les réglages bruts (écran admin) ; les valeurs historiques si la ligne manque. */
    public RewardSettingsEntity get() {
        return repository.findById(RewardSettingsEntity.SINGLETON_ID).orElseGet(RewardSettingsEntity::defaults);
    }

    private static ReferralTerms toTerms(RewardSettingsEntity row) {
        PromoDiscountKind kind = Boolean.TRUE.equals(row.getFeeDiscountEnabled())
                ? PromoDiscountKind.COMMISSION_PERCENT
                : PromoDiscountKind.PRICE_PERCENT;
        return new ReferralTerms(row.getWalletAmount(), WALLET_CURRENCY,
                kind, row.getDiscountPercent(), kind, row.getWelcomePercent(),
                row.getCodeValidityMonths(), row.getMaxRewardedReferees());
    }

    // ── Écriture ─────────────────────────────────────────────────────────────────

    /**
     * Enregistre les nouveaux réglages. La ligne est verrouillée avant d'être lue : l'audit avant/après
     * de deux administrateurs simultanés ne s'entremêle pas. Une requête qui ne change rien n'écrit rien.
     *
     * @throws YadonyBusinessException 422 {@code reward-settings-invalid}, propriété {@code field} = champ refusé
     */
    @Transactional
    public RewardSettingsEntity update(RewardSettingsUpdate update, UUID adminId) {
        validate(update);

        RewardSettingsEntity row = repository.findForUpdate(RewardSettingsEntity.SINGLETON_ID)
                .orElseGet(RewardSettingsEntity::defaults);

        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        BigDecimal walletAmount = update.walletAmount().setScale(2, RoundingMode.HALF_UP);
        BigDecimal budget = update.monthlyBudgetEur() == null
                ? null : update.monthlyBudgetEur().setScale(2, RoundingMode.HALF_UP);

        if (row.getWalletAmount().compareTo(walletAmount) != 0) {
            track(before, after, "walletAmount", row.getWalletAmount().toPlainString(), walletAmount.toPlainString());
        }
        track(before, after, "discountPercent", row.getDiscountPercent(), update.discountPercent());
        track(before, after, "welcomePercent", row.getWelcomePercent(), update.welcomePercent());
        track(before, after, "codeValidityMonths", row.getCodeValidityMonths(), update.codeValidityMonths());
        track(before, after, "maxRewardedReferees", row.getMaxRewardedReferees(), update.maxRewardedReferees());
        track(before, after, "feeDiscountEnabled", row.getFeeDiscountEnabled(), update.feeDiscountEnabled());
        if (!sameAmount(row.getMonthlyBudgetEur(), budget)) {
            track(before, after, "monthlyBudgetEur",
                    row.getMonthlyBudgetEur() == null ? null : row.getMonthlyBudgetEur().toPlainString(),
                    budget == null ? null : budget.toPlainString());
        }
        track(before, after, "budgetAlertPercent", row.getBudgetAlertPercent(), update.budgetAlertPercent());

        if (after.isEmpty()) {
            return row;
        }

        row.setWalletAmount(walletAmount);
        row.setDiscountPercent(update.discountPercent());
        row.setWelcomePercent(update.welcomePercent());
        row.setCodeValidityMonths(update.codeValidityMonths());
        row.setMaxRewardedReferees(update.maxRewardedReferees());
        row.setFeeDiscountEnabled(update.feeDiscountEnabled());
        row.setMonthlyBudgetEur(budget);
        row.setBudgetAlertPercent(update.budgetAlertPercent());
        row.setUpdatedBy(adminId);
        row.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
        RewardSettingsEntity saved = repository.save(row);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("before", before);
        payload.put("after", after);
        auditService.log(AUDIT_ENTITY, AUDIT_ENTITY_ID, AUDIT_ACTION, adminId, payload);

        evictAfterCommit();
        return saved;
    }

    private static void track(Map<String, Object> before, Map<String, Object> after,
                              String field, Object oldValue, Object newValue) {
        if (!Objects.equals(oldValue, newValue)) {
            before.put(field, oldValue);
            after.put(field, newValue);
        }
    }

    private static boolean sameAmount(BigDecimal a, BigDecimal b) {
        return a == null ? b == null : b != null && a.compareTo(b) == 0;
    }

    // ── Validation ───────────────────────────────────────────────────────────────

    private static void validate(RewardSettingsUpdate u) {
        // Le drapeau d'abord : il fixe la borne des deux pourcentages.
        require(u.feeDiscountEnabled() != null, "feeDiscountEnabled", "true / false");
        require(u.walletAmount() != null && u.walletAmount().compareTo(MIN_WALLET_EUR) >= 0
                && u.walletAmount().compareTo(MAX_WALLET_EUR) <= 0,
                "walletAmount", "[" + MIN_WALLET_EUR.toPlainString() + ", " + MAX_WALLET_EUR.toPlainString() + "]");
        int maxPercent = u.feeDiscountEnabled() ? MAX_PERCENT_FEE : MAX_PERCENT_PRICE;
        String percentRange = "[1, " + maxPercent + "]";
        require(inRange(u.discountPercent(), 1, maxPercent), "discountPercent", percentRange);
        require(inRange(u.welcomePercent(), 1, maxPercent), "welcomePercent", percentRange);
        require(inRange(u.codeValidityMonths(), MIN_VALIDITY_MONTHS, MAX_VALIDITY_MONTHS),
                "codeValidityMonths", "[" + MIN_VALIDITY_MONTHS + ", " + MAX_VALIDITY_MONTHS + "]");
        require(inRange(u.maxRewardedReferees(), MIN_REFEREES, MAX_REFEREES),
                "maxRewardedReferees", "[" + MIN_REFEREES + ", " + MAX_REFEREES + "]");
        // Validé sur la valeur arrondie à 2 décimales, celle qui sera écrite : 0.004 deviendrait 0.00 (CHECK > 0).
        BigDecimal budget = u.monthlyBudgetEur() == null
                ? null : u.monthlyBudgetEur().setScale(2, RoundingMode.HALF_UP);
        require(budget == null || (budget.signum() > 0 && budget.compareTo(MAX_BUDGET_EUR) <= 0),
                "monthlyBudgetEur", "]0, " + MAX_BUDGET_EUR.toPlainString() + "]");
        require(inRange(u.budgetAlertPercent(), 1, MAX_ALERT_PERCENT),
                "budgetAlertPercent", "[1, " + MAX_ALERT_PERCENT + "]");
    }

    private static boolean inRange(Integer value, int min, int max) {
        return value != null && value >= min && value <= max;
    }

    private static void require(boolean ok, String field, String allowed) {
        if (!ok) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, INVALID_CODE, INVALID_KEY,
                    Map.of("field", field), field, allowed);
        }
    }

    // ── Cache ────────────────────────────────────────────────────────────────────

    private void evictAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict();
                }
            });
        } else {
            evict();
        }
    }

    private void evict() {
        Cache cache = cacheManager.getCache(CACHE);
        if (cache != null) {
            cache.clear();
        }
    }
}

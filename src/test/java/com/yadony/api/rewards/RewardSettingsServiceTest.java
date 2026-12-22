package com.yadony.api.rewards;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.rewards.ReferralTerms;
import com.yadony.api.promo.PromoDiscountKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("RewardSettingsService : valeurs par défaut, bornes, audit avant/après, cache")
class RewardSettingsServiceTest {

    private static final UUID ADMIN = UUID.randomUUID();

    private RewardSettingsRepository repository;
    private AuditService auditService;
    private ConcurrentMapCacheManager cacheManager;
    private RewardSettingsService service;
    private RewardSettingsEntity row;

    @BeforeEach
    void setUp() {
        repository = mock(RewardSettingsRepository.class);
        auditService = mock(AuditService.class);
        cacheManager = new ConcurrentMapCacheManager("reward-settings");
        row = RewardSettingsEntity.defaults();
        when(repository.findById(RewardSettingsEntity.SINGLETON_ID)).thenReturn(Optional.of(row));
        when(repository.findForUpdate(RewardSettingsEntity.SINGLETON_ID)).thenReturn(Optional.of(row));
        when(repository.save(any(RewardSettingsEntity.class))).thenAnswer(i -> i.getArgument(0));
        service = new RewardSettingsService(repository, auditService, cacheManager);
    }

    /** Réglages du déploiement : rien ne change pour les utilisateurs. */
    private static RewardSettingsUpdate historical() {
        return new RewardSettingsUpdate(new BigDecimal("5.00"), 5, 5, 6, 50, false, null, 80);
    }

    private static RewardSettingsUpdate with(UnaryOperator<Builder> change) {
        return change.apply(new Builder()).build();
    }

    private static final class Builder {
        BigDecimal walletAmount = new BigDecimal("5.00");
        Integer discountPercent = 5;
        Integer welcomePercent = 5;
        Integer codeValidityMonths = 6;
        Integer maxRewardedReferees = 50;
        Boolean feeDiscountEnabled = false;
        BigDecimal monthlyBudgetEur = null;
        Integer budgetAlertPercent = 80;

        Builder wallet(String v) { walletAmount = v == null ? null : new BigDecimal(v); return this; }
        Builder discount(Integer v) { discountPercent = v; return this; }
        Builder welcome(Integer v) { welcomePercent = v; return this; }
        Builder months(Integer v) { codeValidityMonths = v; return this; }
        Builder referees(Integer v) { maxRewardedReferees = v; return this; }
        Builder fee(Boolean v) { feeDiscountEnabled = v; return this; }
        Builder budget(String v) { monthlyBudgetEur = v == null ? null : new BigDecimal(v); return this; }
        Builder alert(Integer v) { budgetAlertPercent = v; return this; }

        RewardSettingsUpdate build() {
            return new RewardSettingsUpdate(walletAmount, discountPercent, welcomePercent, codeValidityMonths,
                    maxRewardedReferees, feeDiscountEnabled, monthlyBudgetEur, budgetAlertPercent);
        }
    }

    @Test
    @DisplayName("current_returnsHistoricalTermsByDefault : 5,00 EUR, PRICE_PERCENT 5, 5, 6 mois, 50")
    void current_returnsHistoricalTermsByDefault() {
        ReferralTerms terms = service.current();

        assertThat(terms.walletAmount()).isEqualByComparingTo("5.00");
        assertThat(terms.walletCurrency()).isEqualTo("EUR");
        assertThat(terms.discountKind()).isEqualTo(PromoDiscountKind.PRICE_PERCENT);
        assertThat(terms.discountPercent()).isEqualTo(5);
        assertThat(terms.welcomeKind()).isEqualTo(PromoDiscountKind.PRICE_PERCENT);
        assertThat(terms.welcomePercent()).isEqualTo(5);
        assertThat(terms.codeValidityMonths()).isEqualTo(6);
        assertThat(terms.maxRewardedReferees()).isEqualTo(50);
    }

    @Test
    @DisplayName("current : aucune ligne en base (H2, restauration partielle) donne les valeurs historiques")
    void current_withoutRow_fallsBackToDefaults() {
        when(repository.findById(RewardSettingsEntity.SINGLETON_ID)).thenReturn(Optional.empty());

        assertThat(service.current().discountPercent()).isEqualTo(5);
        assertThat(service.get().getMaxRewardedReferees()).isEqualTo(50);
    }

    @Test
    @DisplayName("current : feeDiscountEnabled vrai donne COMMISSION_PERCENT pour les deux codes")
    void current_feeDiscountEnabled_usesCommissionPercentForBothCodes() {
        service.update(with(b -> b.fee(true).discount(100).welcome(50)), ADMIN);

        ReferralTerms terms = service.current();
        assertThat(terms.discountKind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);
        assertThat(terms.welcomeKind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);
        assertThat(terms.discountPercent()).isEqualTo(100);
        assertThat(terms.welcomePercent()).isEqualTo(50);
    }

    static Stream<Arguments> outOfRange() {
        return Stream.of(
                Arguments.of("walletAmount", with(b -> b.wallet("0.49"))),
                Arguments.of("walletAmount", with(b -> b.wallet("50.01"))),
                Arguments.of("walletAmount", with(b -> b.wallet(null))),
                Arguments.of("discountPercent", with(b -> b.discount(0))),
                Arguments.of("discountPercent", with(b -> b.discount(21))),
                Arguments.of("discountPercent", with(b -> b.fee(true).discount(101))),
                Arguments.of("discountPercent", with(b -> b.fee(true).discount(0))),
                Arguments.of("discountPercent", with(b -> b.discount(null))),
                Arguments.of("welcomePercent", with(b -> b.welcome(0))),
                Arguments.of("welcomePercent", with(b -> b.welcome(21))),
                Arguments.of("welcomePercent", with(b -> b.fee(true).welcome(101))),
                Arguments.of("codeValidityMonths", with(b -> b.months(0))),
                Arguments.of("codeValidityMonths", with(b -> b.months(25))),
                Arguments.of("maxRewardedReferees", with(b -> b.referees(0))),
                Arguments.of("maxRewardedReferees", with(b -> b.referees(501))),
                Arguments.of("monthlyBudgetEur", with(b -> b.budget("0"))),
                Arguments.of("monthlyBudgetEur", with(b -> b.budget("-10"))),
                Arguments.of("monthlyBudgetEur", with(b -> b.budget("0.004"))),
                Arguments.of("monthlyBudgetEur", with(b -> b.budget("1000001"))),
                Arguments.of("budgetAlertPercent", with(b -> b.alert(0))),
                Arguments.of("budgetAlertPercent", with(b -> b.alert(101))),
                Arguments.of("feeDiscountEnabled", with(b -> b.fee(null))));
    }

    @ParameterizedTest(name = "{0} refusé")
    @MethodSource("outOfRange")
    @DisplayName("update_rejectsOutOfRange : 422 reward-settings-invalid avec le nom du champ")
    void update_rejectsOutOfRange(String field, RewardSettingsUpdate update) {
        assertThatThrownBy(() -> service.update(update, ADMIN))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("reward-settings-invalid");
                    assertThat(e.getProperties()).containsEntry("field", field);
                    assertThat(e.getMessage()).contains(field);
                });

        verify(repository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), anyMap());
    }

    @Test
    @DisplayName("update : les bornes incluses sont acceptées (0,50 et 50 EUR, 20 %, 100 % avec remise des frais, 24 mois, 500 filleuls, alerte 100)")
    void update_acceptsBoundaryValues() {
        service.update(with(b -> b.wallet("0.50").discount(20).welcome(1).months(24).referees(500).alert(100)
                .budget("0.01")), ADMIN);
        service.update(with(b -> b.wallet("50").fee(true).discount(100).welcome(100).months(1).referees(1).alert(1)), ADMIN);

        assertThat(row.getFeeDiscountEnabled()).isTrue();
        assertThat(row.getDiscountPercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("update : budget mensuel à 1 000 000 EUR accepté (borne incluse)")
    void update_acceptsBudgetAtUpperBound() {
        service.update(with(b -> b.budget("1000000")), ADMIN);

        assertThat(row.getMonthlyBudgetEur()).isEqualByComparingTo("1000000");
    }

    @Test
    @DisplayName("update : le cache garde l'ancienne valeur jusqu'à afterCommit, puis est vidé")
    void update_evictsCacheOnlyAfterCommit() {
        assertThat(service.current().discountPercent()).isEqualTo(5);
        TransactionSynchronizationManager.initSynchronization();
        try {
            service.update(with(b -> b.discount(10)), ADMIN);

            // Avant le commit : un lecteur concurrent voit encore l'ancienne valeur en cache.
            assertThat(service.current().discountPercent()).isEqualTo(5);

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

            assertThat(cacheManager.getCache("reward-settings").get("terms")).isNull();
            assertThat(service.current().discountPercent()).isEqualTo(10);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("update : le plafond de 20 % dépend de feeDiscountEnabled enregistré dans la même requête")
    void update_percentBoundFollowsTheSavedFlag() {
        // 100 % et drapeau coupé dans la même requête : refusé, même si la base avait le drapeau allumé.
        row.setFeeDiscountEnabled(true);
        assertThatThrownBy(() -> service.update(with(b -> b.fee(false).discount(100)), ADMIN))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getProperties()).containsEntry("field", "discountPercent"));

        // 100 % avec drapeau allumé dans la même requête : accepté, même si la base l'avait éteint.
        row.setFeeDiscountEnabled(false);
        service.update(with(b -> b.fee(true).discount(100)), ADMIN);
        assertThat(row.getDiscountPercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("update_auditsOldAndNewValuesAndEvictsCache : audit des seuls champs changés, current() rend la nouvelle valeur")
    void update_auditsOldAndNewValuesAndEvictsCache() {
        // Remplit le cache avec l'ancienne valeur.
        assertThat(service.current().discountPercent()).isEqualTo(5);

        service.update(with(b -> b.discount(10).budget("200.00")), ADMIN);

        assertThat(service.current().discountPercent()).isEqualTo(10);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("REWARD_SETTINGS"), eq(RewardSettingsService.AUDIT_ENTITY_ID),
                eq("REWARD_SETTINGS_UPDATED"), eq(ADMIN), payload.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> before = (Map<String, Object>) payload.getValue().get("before");
        @SuppressWarnings("unchecked")
        Map<String, Object> after = (Map<String, Object>) payload.getValue().get("after");
        assertThat(before).containsOnlyKeys("discountPercent", "monthlyBudgetEur")
                .containsEntry("discountPercent", 5)
                .containsEntry("monthlyBudgetEur", null);
        assertThat(after).containsOnlyKeys("discountPercent", "monthlyBudgetEur")
                .containsEntry("discountPercent", 10)
                .containsEntry("monthlyBudgetEur", "200.00");
        assertThat(row.getUpdatedBy()).isEqualTo(ADMIN);
    }

    @Test
    @DisplayName("update : une requête qui ne change rien n'écrit ni audit ni purge de cache")
    void update_withoutChange_isANoOp() {
        service.current();

        service.update(historical(), ADMIN);

        verify(auditService, never()).log(any(), any(), any(), any(), anyMap());
        verify(repository, never()).save(any());
        service.current();
        verify(repository, times(1)).findById(RewardSettingsEntity.SINGLETON_ID);
    }

    @Test
    @DisplayName("update : le verrou pessimiste de la ligne est pris avant la lecture")
    void update_locksTheRow() {
        service.update(with(b -> b.months(12)), ADMIN);

        verify(repository).findForUpdate(RewardSettingsEntity.SINGLETON_ID);
    }

    @Test
    @DisplayName("update : ligne absente (H2) insérée avec les valeurs reçues")
    void update_withoutRow_insertsIt() {
        when(repository.findForUpdate(RewardSettingsEntity.SINGLETON_ID)).thenReturn(Optional.empty());

        RewardSettingsEntity saved = service.update(with(b -> b.months(12)), ADMIN);

        assertThat(saved.getCodeValidityMonths()).isEqualTo(12);
        verify(repository).save(saved);
    }
}

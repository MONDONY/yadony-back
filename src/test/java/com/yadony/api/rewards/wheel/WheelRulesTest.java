package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.promo.PromoService;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.LegalStatus;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelOdds;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("Roue : tirage, cases, pays, âge, calendrier de Paris")
class WheelRulesTest {

    private static PrizeConfig code(int percent, int bp) {
        return new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, percent, null, 14, bp, WheelAudience.ALL, true);
    }

    private static WheelOdds odds(int... bps) {
        return WheelOdds.of(IntStream.range(0, bps.length).mapToObj(i -> code(i + 1, bps[i])).toList(), WheelAudience.ALL);
    }

    // ── Tirage ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("100 000 tirages au générateur fixé : chaque lot et « perdu » à moins d'un point de leur probabilité")
    void hundredThousandDrawsMatchTheOdds() {
        WheelOdds odds = odds(200, 600, 1200, 2000);
        Random random = new Random(20261223L);
        Map<PrizeConfig, Integer> hits = new HashMap<>();
        for (int i = 0; i < 100_000; i++) {
            hits.merge(WheelDraw.draw(odds, random), 1, Integer::sum);
        }

        odds.prizes().forEach(p ->
                assertThat(hits.get(p) / 1000.0).as("%d %%", p.percent()).isCloseTo(p.probabilityBp() / 100.0, within(1.0)));
        assertThat(hits.get(null) / 1000.0).isCloseTo(60.0, within(1.0));
    }

    @ParameterizedTest(name = "tirage {0} -> lot {1}")
    @CsvSource({"0,1", "199,1", "200,2", "799,2", "800,", "9999,"})
    void drawBoundaries(int roll, Integer percent) {
        Random fixed = new Random() {
            @Override
            public int nextInt(int bound) {
                assertThat(bound).isEqualTo(10_000);
                return roll;
            }
        };

        PrizeConfig drawn = WheelDraw.draw(odds(200, 600), fixed);

        assertThat(drawn == null ? null : drawn.percent()).isEqualTo(percent);
    }

    // ── Cases ────────────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "{0} lots")
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 9})
    @DisplayName("10 cases, une par lot, toujours les mêmes ; jamais deux lots côte à côte tant que c'est possible")
    void segments(int count) {
        WheelOdds odds = odds(IntStream.range(0, count).map(i -> 100).toArray());

        List<PrizeConfig> cells = WheelSegments.of(odds);

        assertThat(cells).hasSize(10).containsAll(odds.prizes()).isEqualTo(WheelSegments.of(odds));
        assertThat(cells.stream().filter(java.util.Objects::isNull)).hasSize(10 - count);
        if (count <= 5) {
            for (int i = 0; i < 10; i++) {
                assertThat(cells.get(i) != null && cells.get((i + 1) % 10) != null).isFalse();
            }
        }
    }

    @Test
    @DisplayName("la case annoncée est celle du lot tiré ; perdu : n'importe quelle case « perdu »")
    void indexPointsToTheDrawnPrize() {
        WheelOdds odds = odds(100, 100, 100);
        List<PrizeConfig> cells = WheelSegments.of(odds);
        Random random = new Random(1);

        odds.prizes().forEach(p -> assertThat(cells.get(WheelSegments.indexOf(cells, p, random))).isSameAs(p));
        HashSet<Integer> losing = new HashSet<>();
        for (int i = 0; i < 500; i++) {
            losing.add(WheelSegments.indexOf(cells, null, random));
        }
        assertThat(losing).hasSize(7).allSatisfy(i -> assertThat(cells.get(i)).isNull());
    }

    @Test
    void tenPrizesDoNotFit() {
        WheelOdds odds = odds(IntStream.range(0, 10).map(i -> 100).toArray());
        assertThatThrownBy(() -> WheelSegments.of(odds)).isInstanceOf(IllegalStateException.class);
    }

    private static PrizeConfig wallet(String amount) {
        return new PrizeConfig(UUID.randomUUID(), PrizeType.WALLET, null, new BigDecimal(amount), null, 100,
                WheelAudience.TRAVELER, true);
    }

    @ParameterizedTest(name = "reste {0}, gains en solde du mois {1} : {2} lots")
    @CsvSource(value = {"null,0,4", "5.00,1,4", "4.99,0,3", "2.00,0,3", "1.99,0,2", "0,0,1", "-3,0,1", "null,2,1"},
            nullValues = "null")
    @DisplayName("lots en solde : retirés au-delà du reste ou du plafond mensuel ; un code jamais")
    void walletPrizesFollowTheBudget(BigDecimal rest, long won, int left) {
        RewardGrantRepository grants = mock(RewardGrantRepository.class);
        RewardBudgetService budget = mock(RewardBudgetService.class);
        when(grants.countWalletWins(any(), any(), any(), any())).thenReturn(won);
        when(budget.remaining(any())).thenReturn(Optional.ofNullable(rest));
        GoldWheelConfig gold = new GoldWheelConfig(true, 3, 4, 2, 18, 30, List.of());
        List<PrizeConfig> prizes = List.of(code(80, 1500), wallet("1.00"), wallet("2.00"), wallet("5.00"));

        assertThat(new BudgetPrizeFilter(grants, budget).drawable(UUID.randomUUID(), WheelKind.GOLD, gold, prizes,
                LocalDateTime.of(2027, 1, 31, 23, 30))).isEqualTo(prizes.subList(0, left));
        if (won < 2) {
            // 00:30 le 1er février à Paris.
            verify(budget).remaining(new ParisMonth(YearMonth.of(2027, 2)));
        }
    }

    @Test
    @DisplayName("sans lot en solde : ni budget ni gains lus")
    void codesNeverReadTheBudget() {
        RewardGrantRepository grants = mock(RewardGrantRepository.class);
        RewardBudgetService budget = mock(RewardBudgetService.class);
        List<PrizeConfig> prizes = List.of(code(80, 1500));

        assertThat(new BudgetPrizeFilter(grants, budget).drawable(UUID.randomUUID(), WheelKind.NORMAL, null, prizes,
                LocalDateTime.now())).isEqualTo(prizes);
        verifyNoInteractions(grants, budget);
    }

    // ── Pays et âge ──────────────────────────────────────────────────────────────

    private static CountryConfig country(String callingCode, boolean open) {
        return new CountryConfig(callingCode, "X", open, LegalStatus.TO_CHECK);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({"+33612345678,true", "+221771234567,false", "+2250700000000,true", "+4915112345678,false",
            "+12025550123,true", "+12420000000,false"})
    @DisplayName("le plus long indicatif réglé décide")
    void longestCallingCodeWins(String phone, boolean open) {
        List<CountryConfig> countries = List.of(country("33", true), country("221", false), country("225", true),
                country("22", true), country("1", true), country("1242", false));

        assertThat(WheelEligibility.countryOpen(phone, countries)).isEqualTo(open);
    }

    private static WheelStatus gate(LocalDate birthDate, boolean confirmed, int minAge, boolean active, boolean allowed) {
        return WheelEligibility.gate(new WheelPlayer(UUID.randomUUID(), "Awa", birthDate, confirmed, allowed),
                new WheelConfig(active, 3, 300, 2, minAge, 30, List.of()), LocalDateTime.of(2026, 12, 23, 23, 30));
    }

    private static WheelStatus gate(LocalDate birthDate, boolean active, boolean allowed) {
        return gate(birthDate, false, 18, active, allowed);
    }

    @Test
    @DisplayName("majorité déclarée : suffit sans date de naissance, jamais contre une date de mineur, jamais au-delà de 18 ans")
    void declaredMajority() {
        assertThat(gate(null, true, 18, true, true)).isEqualTo(WheelStatus.READY);
        assertThat(gate(LocalDate.of(2008, 12, 25), true, 18, true, true)).isEqualTo(WheelStatus.CLOSED);
        assertThat(gate(null, true, 21, true, true)).isEqualTo(WheelStatus.CLOSED);
        assertThat(gate(null, false, 21, true, true)).isEqualTo(WheelStatus.CLOSED);
        assertThat(gate(LocalDate.of(2000, 1, 1), false, 21, true, true)).isEqualTo(WheelStatus.READY);
        assertThat(gate(null, true, 18, true, false)).isEqualTo(WheelStatus.CLOSED);
    }

    @Test
    @DisplayName("âge au jour de Paris : majeur le 24/12 à Paris alors qu'il est encore le 23 en UTC")
    void ageGate() {
        assertThat(gate(LocalDate.of(2008, 12, 24), true, true)).isEqualTo(WheelStatus.READY);
        assertThat(gate(LocalDate.of(2008, 12, 25), true, true)).isEqualTo(WheelStatus.CLOSED);
        assertThat(gate(null, true, true)).isEqualTo(WheelStatus.AGE_REQUIRED);
        assertThat(gate(null, false, true)).isEqualTo(WheelStatus.CLOSED);
        assertThat(gate(null, true, false)).isEqualTo(WheelStatus.CLOSED);
    }

    private final UserRepository users = mock(UserRepository.class);
    private final FirebaseContactService contacts = mock(FirebaseContactService.class);
    private final PhoneLookupService phones = mock(PhoneLookupService.class);
    private final WheelConfigService config = mock(WheelConfigService.class);
    private final WheelEligibility eligibility = new WheelEligibility(users, contacts, phones, config,
            mock(WheelAgeConfirmationRepository.class), new WheelClock());

    private boolean allowed(UserStatus status, boolean normalActive, FirebaseContactService.Contact contact,
                            String trustedDeclared) {
        WheelConfig on = new WheelConfig(normalActive, 3, 300, 2, 18, 30, List.of());
        WheelConfig off = new WheelConfig(false, 3, 300, 2, 18, 30, List.of());
        when(config.wheel(WheelKind.NORMAL)).thenReturn(on);
        when(config.wheel(WheelKind.GOLD)).thenReturn(off);
        when(config.countries()).thenReturn(List.of(country("33", true)));
        when(contacts.getContact("uid")).thenReturn(contact);
        when(phones.trustedDeclaredPhone(any(), any())).thenReturn(Optional.ofNullable(trustedDeclared));
        UserEntity user = new UserEntity();
        user.setFirebaseUid("uid");
        user.setStatus(status);
        return eligibility.player(user).allowed();
    }

    @Test
    @DisplayName("numéro validé par SMS ou par Yadony ; seulement déclaré ou absent : fermé ; compte non actif : fermé")
    void verifiedPhoneOnly() {
        FirebaseContactService.Contact sms = new FirebaseContactService.Contact("+33612345678", null, null);
        FirebaseContactService.Contact declared = new FirebaseContactService.Contact(null, null, "+33612345678");

        assertThat(allowed(UserStatus.ACTIVE, true, sms, null)).isTrue();
        assertThat(allowed(UserStatus.ACTIVE, true, declared, "+33612345678")).isTrue();
        assertThat(allowed(UserStatus.ACTIVE, true, declared, null)).isFalse();
        assertThat(allowed(UserStatus.ACTIVE, true, FirebaseContactService.Contact.EMPTY, null)).isFalse();
        assertThat(allowed(UserStatus.SUSPENDED, true, sms, null)).isFalse();
        assertThat(allowed(UserStatus.PENDING_DELETION, true, sms, null)).isFalse();
    }

    @Test
    @DisplayName("roues éteintes : Firebase n'est pas interrogé")
    void noFirebaseCallWhenOff() {
        assertThat(allowed(UserStatus.ACTIVE, false, null, null)).isFalse();
        verifyNoInteractions(phones);
        org.mockito.Mockito.verify(contacts, org.mockito.Mockito.never()).getContact(any());
    }

    @Test
    void unknownAccountIs404() {
        when(users.findByFirebaseUid("ghost")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> eligibility.user("ghost")).isInstanceOfSatisfying(YadonyBusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("user-not-found"));
    }

    // ── Calendrier et préfixe ────────────────────────────────────────────────────

    @Test
    @DisplayName("mois de Paris : bornes en UTC, heure d'hiver et d'été")
    void parisMonth() {
        assertThat(WheelClock.parisMonthStart(LocalDateTime.of(2026, 12, 31, 22, 59), 0))
                .isEqualTo(LocalDateTime.of(2026, 11, 30, 23, 0));
        assertThat(WheelClock.parisMonthStart(LocalDateTime.of(2026, 12, 31, 23, 0), 0))
                .isEqualTo(LocalDateTime.of(2026, 12, 31, 23, 0));
        assertThat(WheelClock.parisMonthStart(LocalDateTime.of(2026, 3, 15, 12, 0), 1))
                .isEqualTo(LocalDateTime.of(2026, 3, 31, 22, 0));
    }

    @Test
    void clockIsUtcToTheSecond() {
        WheelClock clock = new WheelClock(Clock.fixed(Instant.parse("2026-12-23T10:00:00.987Z"), ZoneOffset.UTC));
        assertThat(clock.now()).isEqualTo(LocalDateTime.of(2026, 12, 23, 10, 0));
        assertThat(WheelClock.instant(clock.now())).hasToString("2026-12-23T10:00:00Z");
        assertThat(WheelClock.instant(null)).isNull();
    }

    @ParameterizedTest
    @CsvSource({"Aïssatou,ROUE-AISS", "Bô,ROUE-BO", "'',ROUE-YADO", ",ROUE-YADO", "Élise-Marie,ROUE-ELIS"})
    void codePrefix(String firstName, String prefix) {
        assertThat(PromoService.personalCodePrefix("ROUE", firstName)).isEqualTo(prefix);
    }
}

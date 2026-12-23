package com.yadony.api.rewards.wheel.config;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("WheelConfigValidator : bornes et chemins des champs refusés")
class WheelConfigValidatorTest {

    private static PrizeConfig code(int percent, int bp) {
        return new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, percent, null, 14, bp, WheelAudience.ALL, true);
    }

    private static PrizeConfig wallet(String amount, int bp, WheelAudience audience) {
        return new PrizeConfig(UUID.randomUUID(), PrizeType.WALLET, null, new BigDecimal(amount), null, bp, audience, true);
    }

    private static WheelConfig normal(UnaryOperator<WheelConfig> change) {
        return change.apply(WheelConfig.defaults());
    }

    private static WheelConfig normalWith(Integer chances, Integer cooldown, Integer cap, Integer age, Integer expiry) {
        return new WheelConfig(true, chances, cooldown, cap, age, expiry, WheelConfig.defaults().prizes());
    }

    private static WheelConfig normalPrizes(List<PrizeConfig> prizes) {
        return new WheelConfig(true, 3, 300, 2, 18, 30, prizes);
    }

    private static GoldWheelConfig goldPrizes(List<PrizeConfig> prizes) {
        return new GoldWheelConfig(true, 3, 4, 2, 18, 30, prizes);
    }

    private static void assertRejected(WheelSection section, Object value, String field) {
        assertThatThrownBy(() -> WheelConfigValidator.validate(section, value))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(422);
                    assertThat(e.getErrorCode()).isEqualTo("reward-settings-invalid");
                    assertThat(e.getProperties()).containsEntry("field", field);
                });
    }

    static Stream<Arguments> normalBounds() {
        return Stream.of(
                Arguments.of("chances 0", normalWith(0, 300, 2, 18, 30), "chances"),
                Arguments.of("chances 11", normalWith(11, 300, 2, 18, 30), "chances"),
                Arguments.of("chances absent", normalWith(null, 300, 2, 18, 30), "chances"),
                Arguments.of("attente 4", normalWith(3, 4, 2, 18, 30), "cooldownMinutes"),
                Arguments.of("attente 43201", normalWith(3, 43_201, 2, 18, 30), "cooldownMinutes"),
                Arguments.of("plafond 0", normalWith(3, 300, 0, 18, 30), "monthlyWinCap"),
                Arguments.of("plafond 101", normalWith(3, 300, 101, 18, 30), "monthlyWinCap"),
                Arguments.of("âge 17", normalWith(3, 300, 2, 17, 30), "minAge"),
                Arguments.of("âge 100", normalWith(3, 300, 2, 100, 30), "minAge"),
                Arguments.of("expiration 0", normalWith(3, 300, 2, 18, 0), "chancesExpiryDays"),
                Arguments.of("expiration 366", normalWith(3, 300, 2, 18, 366), "chancesExpiryDays"));
    }

    @ParameterizedTest(name = "{0} refusé")
    @MethodSource("normalBounds")
    void normalBoundsRejected(String label, WheelConfig config, String field) {
        assertRejected(WheelSection.NORMAL, config, field);
    }

    @Test
    @DisplayName("les bornes incluses sont acceptées")
    void inclusiveBoundsAccepted() {
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalWith(1, 5, 1, 18, 1)))
                .doesNotThrowAnyException();
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalWith(10, 43_200, 100, 99, 365)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("lot : pourcentage 0 et 101, validité 0 et 366, probabilité 0 et 10 001 refusés avec l'indice du lot")
    void prizeBounds() {
        PrizeConfig ok = code(50, 1000);
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(ok, code(0, 1000))), "prizes[1].percent");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(ok, code(101, 1000))), "prizes[1].percent");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, PrizeType.FEE_CODE, 50, null, 0,
                1000, WheelAudience.ALL, true))), "prizes[0].validityDays");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, PrizeType.FEE_CODE, 50, null, 366,
                1000, WheelAudience.ALL, true))), "prizes[0].validityDays");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(code(50, 0))), "prizes[0].probabilityBp");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(code(50, 10_001))), "prizes[0].probabilityBp");
    }

    @Test
    @DisplayName("lot : type, public, actif et probabilité obligatoires")
    void prizeRequiredFields() {
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, null, 50, null, 14, 1000,
                WheelAudience.ALL, true))), "prizes[0].type");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, PrizeType.FEE_CODE, 50, null, 14,
                1000, null, true))), "prizes[0].audience");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, PrizeType.FEE_CODE, 50, null, 14,
                1000, WheelAudience.ALL, null))), "prizes[0].active");
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(new PrizeConfig(null, PrizeType.FEE_CODE, null, null,
                14, 1000, WheelAudience.ALL, true))), "prizes[0].percent");
    }

    @Test
    @DisplayName("solde : montant de 0,49 et 20,01 refusés, 0,50 et 20 acceptés")
    void walletAmountBounds() {
        assertRejected(WheelSection.GOLD, goldPrizes(List.of(wallet("0.49", 100, WheelAudience.TRAVELER))),
                "prizes[0].amount");
        assertRejected(WheelSection.GOLD, goldPrizes(List.of(wallet("20.01", 100, WheelAudience.TRAVELER))),
                "prizes[0].amount");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.GOLD, goldPrizes(List.of(
                wallet("0.50", 100, WheelAudience.TRAVELER), wallet("20", 100, WheelAudience.TRAVELER)))))
                .doesNotThrowAnyException();
        assertRejected(WheelSection.GOLD, goldPrizes(List.of(new PrizeConfig(null, PrizeType.WALLET, null, null, null,
                100, WheelAudience.TRAVELER, true))), "prizes[0].amount");
    }

    @Test
    @DisplayName("solde : refusé sur la roue normale, refusé pour un public autre que le voyageur")
    void walletOnlyGoldAndTraveler() {
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(wallet("1.00", 100, WheelAudience.TRAVELER))),
                "prizes[0].type");
        assertRejected(WheelSection.GOLD, goldPrizes(List.of(wallet("1.00", 100, WheelAudience.ALL))),
                "prizes[0].audience");
        assertRejected(WheelSection.GOLD, goldPrizes(List.of(wallet("1.00", 100, WheelAudience.SENDER))),
                "prizes[0].audience");
    }

    @Test
    @DisplayName("10 lots actifs refusés, 9 acceptés ; un lot inactif ne compte pas dans les 9")
    void maxNineActivePrizes() {
        List<PrizeConfig> nine = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            nine.add(code(10 + i, 100));
        }
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalPrizes(nine))).doesNotThrowAnyException();

        List<PrizeConfig> ten = new ArrayList<>(nine);
        ten.add(code(99, 100));
        assertRejected(WheelSection.NORMAL, normalPrizes(ten), "prizes");

        List<PrizeConfig> tenWithInactive = new ArrayList<>(nine);
        tenWithInactive.add(new PrizeConfig(null, PrizeType.FEE_CODE, 99, null, 14, 100, WheelAudience.ALL, false));
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalPrizes(tenWithInactive)))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("somme des lots actifs : 10 000 refusée, 9 999 acceptée ; un lot inactif est borné mais pas sommé")
    void probabilitySum() {
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(code(50, 5000), code(20, 5000))), "prizes");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalPrizes(List.of(code(50, 5000),
                code(20, 4999))))).doesNotThrowAnyException();
        PrizeConfig inactive = new PrizeConfig(null, PrizeType.FEE_CODE, 99, null, 14, 9000, WheelAudience.ALL, false);
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalPrizes(List.of(code(50, 5000),
                inactive)))).doesNotThrowAnyException();
        PrizeConfig inactiveOutOfBounds = new PrizeConfig(null, PrizeType.FEE_CODE, 99, null, 14, 10_001,
                WheelAudience.ALL, false);
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(inactiveOutOfBounds)), "prizes[0].probabilityBp");
    }

    @Test
    @DisplayName("somme par public : les lots ALL comptent dans chaque public")
    void probabilitySumPerAudience() {
        // voyageur : 6000 (solde) + 4000 (ALL) = 10 000 → refusé ; expéditeur : 4000 seulement.
        GoldWheelConfig config = goldPrizes(List.of(wallet("1.00", 6000, WheelAudience.TRAVELER),
                new PrizeConfig(null, PrizeType.FEE_CODE, 80, null, 30, 4000, WheelAudience.ALL, true)));
        assertRejected(WheelSection.GOLD, config, "prizes");
        GoldWheelConfig fine = goldPrizes(List.of(wallet("1.00", 5999, WheelAudience.TRAVELER),
                new PrizeConfig(null, PrizeType.FEE_CODE, 80, null, 30, 4000, WheelAudience.ALL, true)));
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.GOLD, fine)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("roue en or : plafond de gains et plafond en solde de 1 à 100")
    void goldCaps() {
        assertRejected(WheelSection.GOLD, new GoldWheelConfig(true, 3, 0, 2, 18, 30, List.of()), "monthlyWinCap");
        assertRejected(WheelSection.GOLD, new GoldWheelConfig(true, 3, 4, 101, 18, 30, List.of()), "monthlyWalletWinCap");
        assertRejected(WheelSection.GOLD, new GoldWheelConfig(true, 3, 4, null, 18, 30, List.of()), "monthlyWalletWinCap");
        assertRejected(WheelSection.GOLD, new GoldWheelConfig(null, 3, 4, 2, 18, 30, List.of()), "active");
    }

    @Test
    @DisplayName("objectifs : chances 1 à 10, une seule ligne par type, chemin indexé")
    void objectives() {
        assertRejected(WheelSection.OBJECTIVES, List.of(new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 0, true)),
                "objectives[0].chances");
        assertRejected(WheelSection.OBJECTIVES, List.of(
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 3, true),
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 2, true)), "objectives[1].type");
        assertRejected(WheelSection.OBJECTIVES, List.of(new ObjectiveConfig(null, 3, true)), "objectives[0].type");
        assertRejected(WheelSection.OBJECTIVES, List.of(new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 3, null)),
                "objectives[0].active");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.OBJECTIVES,
                List.of(new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 10, false)))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("sources or : chances 1 à 10, une seule ligne par type")
    void goldSources() {
        assertRejected(WheelSection.GOLD_SOURCES, List.of(new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 11, true)),
                "goldSources[0].chances");
        assertRejected(WheelSection.GOLD_SOURCES, List.of(
                new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 3, true),
                new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 3, true)), "goldSources[1].type");
    }

    @Test
    @DisplayName("pays : indicatif connu, une seule ligne par indicatif, ouvert obligatoire")
    void countries() {
        assertRejected(WheelSection.COUNTRIES, List.of(new CountryConfig("999", null, true, null)),
                "countries[0].callingCode");
        assertRejected(WheelSection.COUNTRIES, List.of(new CountryConfig(null, null, true, null)),
                "countries[0].callingCode");
        assertRejected(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, true, null),
                new CountryConfig("33", null, false, null)), "countries[1].callingCode");
        assertRejected(WheelSection.COUNTRIES, List.of(new CountryConfig("33", null, null, null)), "countries[0].open");
    }

    private static DisplayConfig display(DisplayConfig.MomentConfig... moments) {
        return new DisplayConfig(2, 3, 7, List.of(moments));
    }

    private static DisplayConfig.MomentConfig moment(DisplayConfig.Moment m, DisplayConfig.Content c, int delay) {
        return new DisplayConfig.MomentConfig(m, c, delay, DisplayConfig.Frequency.DAILY, true);
    }

    @Test
    @DisplayName("affichage : délai 0 à 60 s, une seule ligne par moment")
    void displayBounds() {
        assertRejected(WheelSection.DISPLAY, display(moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.NORMAL, -1)),
                "moments[0].delaySeconds");
        assertRejected(WheelSection.DISPLAY, display(moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.NORMAL, 61)),
                "moments[0].delaySeconds");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.DISPLAY,
                display(moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.NORMAL, 0),
                        moment(DisplayConfig.Moment.KYC_VERIFIED, DisplayConfig.Content.NORMAL, 60))))
                .doesNotThrowAnyException();
        assertRejected(WheelSection.DISPLAY, display(
                moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.NORMAL, 3),
                moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.OBJECTIVE, 3)), "moments[1].moment");
    }

    @Test
    @DisplayName("affichage : le contenu GOLD n'est permis que pour DELIVERY_CONFIRMED")
    void goldContentOnlyForDelivery() {
        assertRejected(WheelSection.DISPLAY, display(moment(DisplayConfig.Moment.APP_OPEN, DisplayConfig.Content.GOLD, 3)),
                "moments[0].content");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.DISPLAY,
                display(moment(DisplayConfig.Moment.DELIVERY_CONFIRMED, DisplayConfig.Content.GOLD, 3))))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("affichage : limites du jour, de la pause et champs obligatoires")
    void displayLimits() {
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(0, 3, 7, List.of()), "maxPerDay");
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(2, 0, 7, List.of()), "laterBeforePause");
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(2, 3, 0, List.of()), "pauseDays");
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(21, 3, 7, List.of()), "maxPerDay");
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(2, 21, 7, List.of()), "laterBeforePause");
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(2, 3, 91, List.of()), "pauseDays");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.DISPLAY, new DisplayConfig(20, 20, 90, List.of())))
                .doesNotThrowAnyException();
        assertRejected(WheelSection.DISPLAY, new DisplayConfig(2, 3, 7, null), "moments");
        assertRejected(WheelSection.DISPLAY, display(new DisplayConfig.MomentConfig(DisplayConfig.Moment.APP_OPEN,
                DisplayConfig.Content.NORMAL, 3, null, true)), "moments[0].frequency");
        assertRejected(WheelSection.DISPLAY, display(new DisplayConfig.MomentConfig(DisplayConfig.Moment.APP_OPEN,
                DisplayConfig.Content.NORMAL, 3, DisplayConfig.Frequency.ALWAYS, null)), "moments[0].active");
    }

    @Test
    @DisplayName("une section absente (null) ou une liste absente est refusée avec le nom de la section")
    void nullSection() {
        assertRejected(WheelSection.NORMAL, null, "normal");
        assertRejected(WheelSection.OBJECTIVES, null, "objectives");
        assertRejected(WheelSection.NORMAL, normal(c -> new WheelConfig(true, 3, 300, 2, 18, 30, null)), "prizes");
    }

    @Test
    @DisplayName("identifiants de lot : un doublon dans la section → 422 sur le second lot")
    void duplicatePrizeIdRejected() {
        UUID id = UUID.randomUUID();
        PrizeConfig a = new PrizeConfig(id, PrizeType.FEE_CODE, 50, null, 14, 1000, WheelAudience.ALL, true);
        PrizeConfig b = new PrizeConfig(id, PrizeType.FEE_CODE, 20, null, 14, 1000, WheelAudience.ALL, true);
        assertRejected(WheelSection.NORMAL, normalPrizes(List.of(a, b)), "prizes[1].id");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL,
                normalPrizes(List.of(a, new PrizeConfig(null, PrizeType.FEE_CODE, 20, null, 14, 1000,
                        WheelAudience.ALL, true), new PrizeConfig(null, PrizeType.FEE_CODE, 10, null, 14, 1000,
                        WheelAudience.ALL, true))))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("9 lots actifs au plus PAR PUBLIC : ALL compte dans chacun, des lots de publics distincts s'additionnent pas")
    void maxNineActivePerAudience() {
        List<PrizeConfig> fiveSender = new ArrayList<>();
        List<PrizeConfig> all = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            fiveSender.add(new PrizeConfig(null, PrizeType.FEE_CODE, 10 + i, null, 14, 100, WheelAudience.SENDER, true));
            all.add(code(30 + i, 100));
        }
        List<PrizeConfig> fiveTraveler = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            fiveTraveler.add(new PrizeConfig(null, PrizeType.FEE_CODE, 50 + i, null, 14, 100, WheelAudience.TRAVELER, true));
        }
        // 5 SENDER + 5 TRAVELER : 10 lots au total, mais 5 par public : accepté.
        List<PrizeConfig> split = new ArrayList<>(fiveSender);
        split.addAll(fiveTraveler);
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.NORMAL, normalPrizes(split)))
                .doesNotThrowAnyException();
        // 5 ALL + 5 SENDER : 10 pour l'expéditeur : refusé.
        List<PrizeConfig> tooManyForSender = new ArrayList<>(all);
        tooManyForSender.addAll(fiveSender);
        assertRejected(WheelSection.NORMAL, normalPrizes(tooManyForSender), "prizes");
    }

    @Test
    @DisplayName("monthlyWalletWinCap au plus égal à monthlyWinCap")
    void walletCapNotAboveWinCap() {
        assertRejected(WheelSection.GOLD, new GoldWheelConfig(true, 3, 2, 3, 18, 30, List.of()), "monthlyWalletWinCap");
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.GOLD,
                new GoldWheelConfig(true, 3, 2, 2, 18, 30, List.of()))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("lot WALLET envoyé avec percent et validityDays : accepté (champs ignorés)")
    void walletWithPercentAccepted() {
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.GOLD, goldPrizes(List.of(
                new PrizeConfig(null, PrizeType.WALLET, 80, new BigDecimal("1.00"), 30, 100, WheelAudience.TRAVELER,
                        true))))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("une liste de pays sans la France est acceptée")
    void countriesWithoutFrance() {
        assertThatCode(() -> WheelConfigValidator.validate(WheelSection.COUNTRIES,
                List.of(new CountryConfig("221", null, false, null)))).doesNotThrowAnyException();
    }
}

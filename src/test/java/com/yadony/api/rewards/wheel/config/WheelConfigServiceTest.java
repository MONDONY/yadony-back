package com.yadony.api.rewards.wheel.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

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

@DisplayName("WheelConfigService : défauts, versions, cache, audit, aides de tirage")
class WheelConfigServiceTest {

    private static final UUID ADMIN = UUID.randomUUID();

    private final ObjectMapper mapper = new ObjectMapper();
    private RewardConfigVersionRepository repository;
    private AuditService auditService;
    private ConcurrentMapCacheManager cacheManager;
    private WheelConfigService service;

    @BeforeEach
    void setUp() {
        repository = mock(RewardConfigVersionRepository.class);
        auditService = mock(AuditService.class);
        cacheManager = new ConcurrentMapCacheManager(WheelConfigService.CACHE);
        when(repository.findFirstBySectionOrderByVersionDesc(any())).thenReturn(Optional.empty());
        when(repository.save(any(RewardConfigVersionEntity.class))).thenAnswer(i -> i.getArgument(0));
        service = new WheelConfigService(repository, auditService, cacheManager, mapper, "jdbc:h2:mem:x");
    }

    // ── Valeurs par défaut (aucune version) ─────────────────────────────────────────

    @Test
    @DisplayName("sans version : roue normale éteinte, 3 chances, 300 min, 2 gains, 18 ans, 30 jours, 4 lots 200/600/1200/2000")
    void normalDefaults() {
        WheelConfig normal = service.normal();

        assertThat(normal.active()).isFalse();
        assertThat(normal.chances()).isEqualTo(3);
        assertThat(normal.cooldownMinutes()).isEqualTo(300);
        assertThat(normal.monthlyWinCap()).isEqualTo(2);
        assertThat(normal.minAge()).isEqualTo(18);
        assertThat(normal.chancesExpiryDays()).isEqualTo(30);
        assertThat(normal.prizes()).extracting(PrizeConfig::percent).containsExactly(100, 80, 50, 20);
        assertThat(normal.prizes()).extracting(PrizeConfig::probabilityBp).containsExactly(200, 600, 1200, 2000);
        assertThat(normal.prizes()).extracting(PrizeConfig::validityDays).containsOnly(14);
        assertThat(normal.prizes()).extracting(PrizeConfig::type).containsOnly(PrizeType.FEE_CODE);
        assertThat(normal.prizes()).extracting(PrizeConfig::audience).containsOnly(WheelAudience.ALL);
        assertThat(normal.prizes()).extracting(PrizeConfig::id).doesNotContainNull();
    }

    @Test
    @DisplayName("sans version : roue en or éteinte, 3 chances, 4 gains dont 2 en solde, lots voyageur 1/2/5 EUR et lots tous 80/100 %")
    void goldDefaults() {
        GoldWheelConfig gold = service.gold();

        assertThat(gold.active()).isFalse();
        assertThat(gold.chances()).isEqualTo(3);
        assertThat(gold.monthlyWinCap()).isEqualTo(4);
        assertThat(gold.monthlyWalletWinCap()).isEqualTo(2);
        assertThat(gold.minAge()).isEqualTo(18);
        assertThat(gold.chancesExpiryDays()).isEqualTo(30);
        List<PrizeConfig> wallets = gold.prizes().stream().filter(p -> p.type() == PrizeType.WALLET).toList();
        assertThat(wallets).extracting(PrizeConfig::amount)
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal("1.00"), new BigDecimal("2.00"), new BigDecimal("5.00"));
        assertThat(wallets).extracting(PrizeConfig::probabilityBp).containsExactly(1500, 800, 200);
        assertThat(wallets).extracting(PrizeConfig::audience).containsOnly(WheelAudience.TRAVELER);
        List<PrizeConfig> codes = gold.prizes().stream().filter(p -> p.type() == PrizeType.FEE_CODE).toList();
        assertThat(codes).extracting(PrizeConfig::percent).containsExactly(80, 100);
        assertThat(codes).extracting(PrizeConfig::probabilityBp).containsExactly(1500, 500);
        assertThat(codes).extracting(PrizeConfig::validityDays).containsOnly(30);
        assertThat(codes).extracting(PrizeConfig::audience).containsOnly(WheelAudience.ALL);
    }

    @Test
    @DisplayName("sans version : les ids des lots par défaut sont stables d'un appel à l'autre")
    void defaultPrizeIdsAreStable() {
        assertThat(service.normal().prizes()).isEqualTo(service.normal().prizes());
        assertThat(WheelConfig.defaults().prizes().get(0).id()).isEqualTo(WheelConfig.defaults().prizes().get(0).id());
    }

    @Test
    @DisplayName("sans version : objectifs compte 3, colis 3, trajet 3 actifs, moyen de paiement 1 inactif ; sources or 3 et 3")
    void objectivesAndGoldSourcesDefaults() {
        assertThat(service.objectives()).containsExactly(
                new ObjectiveConfig(ObjectiveType.ACCOUNT_COMPLETED, 3, true),
                new ObjectiveConfig(ObjectiveType.PAYMENT_METHOD_ADDED, 1, false),
                new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 3, true),
                new ObjectiveConfig(ObjectiveType.TRIP_FIRST_PARCEL, 3, true));
        assertThat(service.goldSources()).containsExactly(
                new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 3, true),
                new GoldSourceConfig(GoldSourceType.REFEREE_DELIVERED, 3, true));
    }

    @Test
    @DisplayName("sans version : 9 pays dans l'ordre, France ouverte seule, 225 à autorisation, autres à vérifier")
    void countriesDefaults() {
        List<CountryConfig> countries = service.countries();

        assertThat(countries).extracting(CountryConfig::callingCode)
                .containsExactly("33", "221", "225", "223", "237", "32", "41", "1", "44");
        assertThat(countries).extracting(CountryConfig::country)
                .containsExactly("FR", "SN", "CI", "ML", "CM", "BE", "CH", "US/CA", "GB");
        assertThat(countries).filteredOn(CountryConfig::open).extracting(CountryConfig::callingCode).containsExactly("33");
        assertThat(countries.get(0).legalStatus()).isEqualTo(LegalStatus.OPEN);
        assertThat(countries.get(2).legalStatus()).isEqualTo(LegalStatus.AUTHORIZATION_REQUIRED);
        assertThat(countries).filteredOn(c -> !c.callingCode().equals("33") && !c.callingCode().equals("225"))
                .extracting(CountryConfig::legalStatus).containsOnly(LegalStatus.TO_CHECK);
    }

    @Test
    @DisplayName("sans version : affichage 2 par jour, pause de 7 jours après 3 « Plus tard », 7 moments dont la recherche éteinte")
    void displayDefaults() {
        DisplayConfig display = service.display();

        assertThat(display.maxPerDay()).isEqualTo(2);
        assertThat(display.laterBeforePause()).isEqualTo(3);
        assertThat(display.pauseDays()).isEqualTo(7);
        assertThat(display.moments()).extracting(DisplayConfig.MomentConfig::moment)
                .containsExactlyInAnyOrder(DisplayConfig.Moment.values());
        assertThat(display.moments()).filteredOn(m -> !m.active()).extracting(DisplayConfig.MomentConfig::moment)
                .containsExactly(DisplayConfig.Moment.SEARCH_NO_TRIP_RESULTS);
        assertThat(display.moments()).contains(
                new DisplayConfig.MomentConfig(DisplayConfig.Moment.TRIP_PUBLISHED, DisplayConfig.Content.OBJECTIVE, 1,
                        DisplayConfig.Frequency.DAILY, true),
                new DisplayConfig.MomentConfig(DisplayConfig.Moment.REQUEST_PUBLISHED, DisplayConfig.Content.OBJECTIVE, 1,
                        DisplayConfig.Frequency.DAILY, true));
        assertThat(display.moments()).filteredOn(m -> !m.active()).extracting(DisplayConfig.MomentConfig::frequency)
                .containsExactly(DisplayConfig.Frequency.WEEKLY);
        DisplayConfig.MomentConfig appOpen = display.moments().stream()
                .filter(m -> m.moment() == DisplayConfig.Moment.APP_OPEN).findFirst().orElseThrow();
        assertThat(appOpen.content()).isEqualTo(DisplayConfig.Content.NORMAL);
        assertThat(appOpen.delaySeconds()).isEqualTo(3);
        assertThat(appOpen.frequency()).isEqualTo(DisplayConfig.Frequency.DAILY);
    }

    @Test
    @DisplayName("les valeurs par défaut passent la validation (un PUT du GET est accepté)")
    void defaultsAreValid() {
        for (WheelSection section : WheelSection.values()) {
            Object value = service.current(section);
            WheelConfigValidator.validate(section, value);
        }
    }

    @Test
    @DisplayName("sans version : versionId est nul")
    void noVersionId() {
        assertThat(service.versionId(WheelSection.NORMAL)).isNull();
    }

    // ── Lecture d'une version ───────────────────────────────────────────────────────

    @Test
    @DisplayName("la dernière version est lue et son id exposé ; un second appel vient du cache")
    void readsLatestVersionOnceThenCache() {
        WheelConfig custom = new WheelConfig(true, 5, 60, 7, 21, 10, List.of());
        RewardConfigVersionEntity row = RewardConfigVersionEntity.of(WheelSection.NORMAL.path(), 4,
                service.toStored(custom), ADMIN);
        when(repository.findFirstBySectionOrderByVersionDesc("normal")).thenReturn(Optional.of(row));

        assertThat(service.normal()).isEqualTo(custom);
        assertThat(service.normal().chances()).isEqualTo(5);
        assertThat(service.versionId(WheelSection.NORMAL)).isEqualTo(row.getId());

        verify(repository, times(1)).findFirstBySectionOrderByVersionDesc("normal");
    }

    // ── Écriture ────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("update : première version = 1, id de lot attribué s'il manque, conservé s'il est présent, audit avant/après")
    void updateWritesVersionOneAndAudits() {
        UUID kept = UUID.randomUUID();
        WheelConfig input = new WheelConfig(true, 3, 300, 2, 18, 30, List.of(
                new PrizeConfig(null, PrizeType.FEE_CODE, 50, null, 14, 1200, WheelAudience.ALL, true),
                new PrizeConfig(kept, PrizeType.FEE_CODE, 20, null, 14, 2000, WheelAudience.ALL, true)));

        WheelConfig saved = (WheelConfig) service.update(WheelSection.NORMAL, input, ADMIN);

        assertThat(saved.prizes().get(0).id()).isNotNull();
        assertThat(saved.prizes().get(1).id()).isEqualTo(kept);
        ArgumentCaptor<RewardConfigVersionEntity> row = ArgumentCaptor.forClass(RewardConfigVersionEntity.class);
        verify(repository).save(row.capture());
        assertThat(row.getValue().getSection()).isEqualTo("normal");
        assertThat(row.getValue().getVersion()).isEqualTo(1);
        assertThat(row.getValue().getCreatedBy()).isEqualTo(ADMIN);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("REWARD_CONFIG"), eq(row.getValue().getId()), eq("WHEEL_CONFIG_UPDATED"),
                eq(ADMIN), payload.capture());
        assertThat(payload.getValue()).containsKeys("section", "version", "before", "after");
        assertThat(payload.getValue().get("section")).isEqualTo("normal");
        // Le cache est vidé : la lecture suivante voit la nouvelle version.
        when(repository.findFirstBySectionOrderByVersionDesc("normal")).thenReturn(Optional.of(row.getValue()));
        assertThat(service.normal().active()).isTrue();
    }

    @Test
    @DisplayName("update : la version suivante est la dernière + 1")
    void updateIncrementsVersion() {
        RewardConfigVersionEntity last = RewardConfigVersionEntity.of("normal", 7,
                service.toStored(WheelConfig.defaults()), ADMIN);
        when(repository.findFirstBySectionOrderByVersionDesc("normal")).thenReturn(Optional.of(last));

        service.update(WheelSection.NORMAL, new WheelConfig(true, 3, 300, 2, 18, 30, WheelConfig.defaults().prizes()), ADMIN);

        ArgumentCaptor<RewardConfigVersionEntity> row = ArgumentCaptor.forClass(RewardConfigVersionEntity.class);
        verify(repository).save(row.capture());
        assertThat(row.getValue().getVersion()).isEqualTo(8);
    }

    @Test
    @DisplayName("update : une valeur identique à la version en vigueur n'écrit rien et n'audite rien")
    void unchangedWritesNothing() {
        service.update(WheelSection.NORMAL, WheelConfig.defaults(), ADMIN);

        verify(repository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), anyMap());
    }

    @Test
    @DisplayName("update : valeur invalide → 422 reward-settings-invalid avec le chemin, rien n'est écrit")
    void invalidWritesNothing() {
        WheelConfig bad = new WheelConfig(true, 11, 300, 2, 18, 30, WheelConfig.defaults().prizes());

        assertThatThrownBy(() -> service.update(WheelSection.NORMAL, bad, ADMIN))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("reward-settings-invalid");
                    assertThat(e.getProperties()).containsEntry("field", "chances");
                });
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("update : la valeur a un type étranger à la section → 422")
    void wrongTypeRejected() {
        assertThatThrownBy(() -> service.update(WheelSection.GOLD, WheelConfig.defaults(), ADMIN))
                .isInstanceOf(YadonyBusinessException.class);
    }

    @Test
    @DisplayName("update sur Postgres : le verrou consultatif de la section est pris avant la lecture de la dernière version")
    void takesAdvisoryLockOnPostgres() {
        WheelConfigService pg = new WheelConfigService(repository, auditService, cacheManager, mapper,
                "jdbc:postgresql://localhost/dony");

        pg.update(WheelSection.NORMAL, new WheelConfig(true, 3, 300, 2, 18, 30, WheelConfig.defaults().prizes()), ADMIN);

        verify(repository).lockSection("normal");
    }

    @Test
    @DisplayName("update hors Postgres (H2) : aucun verrou consultatif")
    void noAdvisoryLockOnH2() {
        service.update(WheelSection.NORMAL, new WheelConfig(true, 3, 300, 2, 18, 30, WheelConfig.defaults().prizes()), ADMIN);

        verify(repository, never()).lockSection(any());
    }

    @Test
    @DisplayName("les pays : country et legalStatus sont recalculés côté serveur, la valeur envoyée est ignorée")
    void countriesAreNormalised() {
        List<CountryConfig> saved = castList(service.update(WheelSection.COUNTRIES, List.of(
                new CountryConfig("225", "XX", true, LegalStatus.OPEN),
                new CountryConfig("33", null, true, null)), ADMIN));

        assertThat(saved).containsExactly(
                new CountryConfig("225", "CI", true, LegalStatus.AUTHORIZATION_REQUIRED),
                new CountryConfig("33", "FR", true, LegalStatus.OPEN));
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> castList(Object o) {
        return (List<T>) o;
    }

    // ── Lecture du JSON envoyé ──────────────────────────────────────────────────────

    @Test
    @DisplayName("parse : un champ manquant donne null (refusé ensuite par la validation avec son chemin)")
    void parseMissingFieldIsNull() throws Exception {
        JsonNode body = mapper.readTree("{\"active\":true}");

        WheelConfig parsed = (WheelConfig) service.parse(WheelSection.NORMAL, body);

        assertThat(parsed.active()).isTrue();
        assertThat(parsed.chances()).isNull();
    }

    @Test
    @DisplayName("parse : une valeur d'énumération inconnue → 422 avec le chemin du champ")
    void parseUnknownEnumHasPath() throws Exception {
        JsonNode body = mapper.readTree("""
                {"active":true,"prizes":[{"type":"FEE_CODE"},{"type":"NOPE"}]}""");

        assertThatThrownBy(() -> service.parse(WheelSection.NORMAL, body))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getProperties()).containsEntry("field", "prizes[1].type"));
    }

    @Test
    @DisplayName("parse : une section tableau reçoit un objet → 422 sur le corps")
    void parseWrongShape() throws Exception {
        JsonNode body = mapper.readTree("{\"a\":1}");

        assertThatThrownBy(() -> service.parse(WheelSection.OBJECTIVES, body))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getProperties()).containsEntry("field", "objectives"));
    }

    @Test
    @DisplayName("parse : un id de lot qui n'est pas un UUID → 422 avec son chemin")
    void parseBadPrizeId() throws Exception {
        JsonNode body = mapper.readTree("""
                {"prizes":[{"id":"pas-un-uuid"}]}""");

        assertThatThrownBy(() -> service.parse(WheelSection.GOLD, body))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getProperties()).containsEntry("field", "prizes[0].id"));
    }

    @Test
    @DisplayName("le montant d'un lot en solde garde ses décimales à l'aller-retour JSON")
    void amountSurvivesRoundTrip() {
        RewardConfigVersionEntity row = RewardConfigVersionEntity.of("gold", 1,
                service.toStored(GoldWheelConfig.defaults()), ADMIN);
        when(repository.findFirstBySectionOrderByVersionDesc("gold")).thenReturn(Optional.of(row));

        assertThat(service.gold().prizes().stream().filter(p -> p.type() == PrizeType.WALLET).findFirst().orElseThrow()
                .amount()).isEqualByComparingTo("1.00");
    }

    // ── Aides de tirage ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("odds NORMAL / SENDER : 4 lots, perdu = 10 000 - 4 000 = 6 000")
    void oddsNormal() {
        WheelOdds odds = service.odds(WheelKind.NORMAL, WheelAudience.SENDER);

        assertThat(odds.prizes()).hasSize(4);
        assertThat(odds.losingBp()).isEqualTo(6000);
    }

    @Test
    @DisplayName("odds GOLD : lots du public + lots ALL ; voyageur 4 500, expéditeur 2 000")
    void oddsGoldByAudience() {
        WheelOdds traveler = service.odds(WheelKind.GOLD, WheelAudience.TRAVELER);
        WheelOdds sender = service.odds(WheelKind.GOLD, WheelAudience.SENDER);

        assertThat(traveler.prizes()).hasSize(5);
        assertThat(traveler.losingBp()).isEqualTo(10_000 - 4_500);
        assertThat(sender.prizes()).hasSize(2);
        assertThat(sender.losingBp()).isEqualTo(10_000 - 2_000);
    }

    @Test
    @DisplayName("WheelOdds.of : un lot inactif n'est ni tirable ni compté ; sans lot, perdu = 10 000")
    void oddsIgnoreInactive() {
        PrizeConfig inactive = new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, 80, null, 14, 3000,
                WheelAudience.ALL, false);
        PrizeConfig active = new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, 50, null, 14, 1000,
                WheelAudience.ALL, true);

        assertThat(WheelOdds.of(List.of(inactive, active), WheelAudience.SENDER).prizes()).containsExactly(active);
        assertThat(WheelOdds.of(List.of(inactive, active), WheelAudience.SENDER).losingBp()).isEqualTo(9000);
        assertThat(WheelOdds.of(List.of(), WheelAudience.TRAVELER).losingBp()).isEqualTo(10_000);
        assertThat(WheelOdds.of(List.of(), WheelAudience.TRAVELER).hasPrizes()).isFalse();
    }

    @Test
    @DisplayName("WheelOdds.of : un public ALL ne voit que les lots ALL")
    void oddsAudienceAll() {
        PrizeConfig traveler = new PrizeConfig(UUID.randomUUID(), PrizeType.WALLET, null, new BigDecimal("1.00"), null,
                1000, WheelAudience.TRAVELER, true);
        PrizeConfig all = new PrizeConfig(UUID.randomUUID(), PrizeType.FEE_CODE, 50, null, 14, 1000,
                WheelAudience.ALL, true);

        assertThat(WheelOdds.of(List.of(traveler, all), WheelAudience.ALL).prizes()).containsExactly(all);
    }
}

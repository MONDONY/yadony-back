package com.yadony.api.company;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.MessagesResolver;
import com.yadony.api.company.dto.StoreJournalEntry;
import com.yadony.api.company.port.BidEventsAtStore;
import com.yadony.api.company.port.BidEventsAtStore.BidEventLine;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.JournalLine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Journal du jour d'un magasin : fenêtre du jour dans le fuseau du magasin, deux types mêlés, libellés, plafond. */
@DisplayName("Journal du jour d'un magasin")
class StoreJournalServiceTest {

    /** Lundi 7 décembre 2026, 23:30 UTC : déjà mardi 8, 00:30 à Paris, encore lundi à Abidjan. */
    private static final Instant NOW = Instant.parse("2026-12-07T23:30:00Z");

    private final StoreReadAccess access = mock(StoreReadAccess.class);
    private final BidEventsAtStore bidEvents = mock(BidEventsAtStore.class);
    private final ExternalParcelsAtStore external = mock(ExternalParcelsAtStore.class);
    private final UserRepository users = mock(UserRepository.class);
    private final MessagesResolver resolver = mock(MessagesResolver.class);
    private final StoreJournalService service = new StoreJournalService(access, bidEvents, external, users, resolver,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID caller = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();
    private final UUID parcelId = UUID.randomUUID();
    private StoreEntity paris;
    private StoreEntity abidjan;

    private static StoreEntity store(String name, String timezone) {
        StoreEntity s = new StoreEntity(UUID.randomUUID(), name, "Rue des Jardins", "Paris", "FR",
                new BigDecimal("48.891200"), new BigDecimal("2.345600"), null, timezone, "{}");
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        return s;
    }

    @BeforeEach
    void setUp() {
        paris = store("Paris 18e", "Europe/Paris");
        abidjan = store("Abidjan Cocody", "Africa/Abidjan");
        when(access.readableStore(caller, paris.getId())).thenReturn(paris);
        when(access.readableStore(caller, abidjan.getId())).thenReturn(abidjan);
        when(bidEvents.eventsAtStore(any(), any(), any())).thenReturn(List.of());
        when(external.journal(any(), any(), any())).thenReturn(List.of());
        when(users.findAllById(any())).thenReturn(List.of());
        when(resolver.forRequest()).thenReturn(new Messages(MessageSourceFactory.create(), AppLanguage.FR));
    }

    private static UserEntity user(String first) {
        UserEntity u = new UserEntity();
        ReflectionTestUtils.setField(u, "id", UUID.randomUUID());
        u.setFirstName(first);
        u.setLastName("Diallo");
        return u;
    }

    // ── Fenêtre du jour (Review Focus 4) ────────────────────────────────────

    @Test
    @DisplayName("sans date : aujourd'hui dans le fuseau du magasin (mardi à Paris, lundi à Abidjan), pas en UTC")
    void defaultDay_isTodayInTheStoreZone() {
        service.journal(caller, paris.getId(), null);
        service.journal(caller, abidjan.getId(), null);

        // Paris (UTC+1) : le mardi 8 décembre commence lundi 23:00 UTC.
        verify(bidEvents).eventsAtStore(paris.getId(), Instant.parse("2026-12-07T23:00:00Z"),
                Instant.parse("2026-12-08T23:00:00Z"));
        verify(external).journal(paris.getId(), Instant.parse("2026-12-07T23:00:00Z"),
                Instant.parse("2026-12-08T23:00:00Z"));
        // Abidjan (UTC+0) : le lundi 7 décembre.
        verify(bidEvents).eventsAtStore(abidjan.getId(), Instant.parse("2026-12-07T00:00:00Z"),
                Instant.parse("2026-12-08T00:00:00Z"));
    }

    @Test
    @DisplayName("date donnée : le jour entier du fuseau du magasin, à cheval sur minuit UTC")
    void givenDay_isTheWholeLocalDay() {
        service.journal(caller, paris.getId(), LocalDate.of(2026, 12, 7));

        // Lundi 7 à Paris = de dimanche 23:00 UTC à lundi 23:00 UTC : une étape de 23:30 UTC est du mardi.
        verify(bidEvents).eventsAtStore(paris.getId(), Instant.parse("2026-12-06T23:00:00Z"),
                Instant.parse("2026-12-07T23:00:00Z"));
    }

    @Test
    @DisplayName("jour de changement d'heure : 25 heures, la borne de fin suit l'heure d'hiver")
    void dayOfTimeChange_isTwentyFiveHours() {
        service.journal(caller, paris.getId(), LocalDate.of(2026, 10, 25));

        verify(bidEvents).eventsAtStore(paris.getId(), Instant.parse("2026-10-24T22:00:00Z"),
                Instant.parse("2026-10-25T23:00:00Z"));
    }

    @Test
    @DisplayName("fuseau du magasin illisible : UTC, sans erreur")
    void invalidZone_fallsBackToUtc() {
        StoreEntity odd = store("Étrange", "Mars/Olympus");
        when(access.readableStore(caller, odd.getId())).thenReturn(odd);

        service.journal(caller, odd.getId(), LocalDate.of(2026, 12, 7));

        verify(bidEvents).eventsAtStore(odd.getId(), Instant.parse("2026-12-07T00:00:00Z"),
                Instant.parse("2026-12-08T00:00:00Z"));
    }

    // ── Contenu ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("deux types mêlés et triés du plus récent au plus ancien, avec libellé et prénom de l'auteur")
    void mixedAndSortedDescending() {
        UserEntity awa = user("Awa");
        UserEntity fanta = user("Fanta");
        when(users.findAllById(any())).thenReturn(List.of(awa, fanta));
        when(bidEvents.eventsAtStore(any(), any(), any())).thenReturn(List.of(
                new BidEventLine(Instant.parse("2026-12-07T15:00:00Z"), bidId, "DON-AAAAAAA1", "STORE_ARRIVAL",
                        awa.getId()),
                new BidEventLine(Instant.parse("2026-12-07T09:00:00Z"), bidId, "DON-AAAAAAA1", "DEPART", null)));
        when(external.journal(any(), any(), any())).thenReturn(List.of(
                new JournalLine(Instant.parse("2026-12-07T17:00:00Z"), parcelId, "DON-BBBBBBB2", "DELIVERED",
                        fanta.getId()),
                new JournalLine(Instant.parse("2026-12-07T12:00:00Z"), parcelId, "DON-BBBBBBB2", "ARRIVED",
                        UUID.randomUUID())));

        List<StoreJournalEntry> entries = service.journal(caller, abidjan.getId(), LocalDate.of(2026, 12, 7));

        assertThat(entries).extracting(StoreJournalEntry::step)
                .containsExactly("DELIVERED", "STORE_ARRIVAL", "ARRIVED", "DEPART");
        assertThat(entries).extracting(StoreJournalEntry::kind).containsExactly("EXTERNAL", "APP", "EXTERNAL", "APP");
        assertThat(entries).extracting(StoreJournalEntry::stepLabel)
                .containsExactly("Remis au destinataire", "Arrivé au magasin", "Arrivé au magasin", "Reçu au magasin");
        // Prénom seulement ; auteur inconnu ou absent : pas de prénom.
        assertThat(entries).extracting(StoreJournalEntry::actorFirstName).containsExactly("Fanta", "Awa", null, null);
        StoreJournalEntry first = entries.get(0);
        assertThat(first.externalParcelId()).isEqualTo(parcelId);
        assertThat(first.bidId()).isNull();
        assertThat(first.trackingNumber()).isEqualTo("DON-BBBBBBB2");
        assertThat(first.at()).isEqualTo(Instant.parse("2026-12-07T17:00:00Z"));
        StoreJournalEntry app = entries.get(1);
        assertThat(app.bidId()).isEqualTo(bidId);
        assertThat(app.externalParcelId()).isNull();
        assertThat(entries.toString()).doesNotContain("Diallo");
    }

    @Test
    @DisplayName("libellés de toutes les étapes en français et en anglais, sans tiret cadratin")
    void labelsInBothLanguages() {
        List<String> appSteps = List.of("DEPART", "TRANSIT", "STORE_ARRIVAL", "ARRIVEE");
        List<String> externalSteps = List.of("CREATED", "HANDED_TO_TRAVELER", "ARRIVED", "DELIVERED", "RETURNED",
                "CANCELLED");
        for (AppLanguage language : new AppLanguage[] {AppLanguage.FR, AppLanguage.EN}) {
            when(resolver.forRequest()).thenReturn(new Messages(MessageSourceFactory.create(), language));
            List<BidEventLine> app = new ArrayList<>();
            appSteps.forEach(s -> app.add(new BidEventLine(NOW, bidId, "DON-AAAAAAA1", s, null)));
            List<JournalLine> ext = new ArrayList<>();
            externalSteps.forEach(s -> ext.add(new JournalLine(NOW, parcelId, "DON-BBBBBBB2", s, null)));
            when(bidEvents.eventsAtStore(any(), any(), any())).thenReturn(app);
            when(external.journal(any(), any(), any())).thenReturn(ext);

            List<StoreJournalEntry> entries = service.journal(caller, abidjan.getId(), null);

            assertThat(entries).hasSize(10).allSatisfy(e -> {
                assertThat(e.stepLabel()).as(language + " " + e.step()).isNotBlank().doesNotContain("—")
                        .isNotEqualTo(e.step()).doesNotContain("store.journal");
            });
        }
    }

    @Test
    @DisplayName("étape inconnue : son type tient lieu de libellé, sans erreur")
    void unknownStep_usesTheTypeAsLabel() {
        when(bidEvents.eventsAtStore(any(), any(), any()))
                .thenReturn(List.of(new BidEventLine(NOW, bidId, "DON-AAAAAAA1", "NOUVELLE_ETAPE", null)));

        assertThat(service.journal(caller, abidjan.getId(), null)).singleElement()
                .extracting(StoreJournalEntry::stepLabel).isEqualTo("NOUVELLE_ETAPE");
    }

    @Test
    @DisplayName("500 lignes au plus, les plus récentes")
    void capsAtFiveHundred() {
        List<BidEventLine> app = new ArrayList<>();
        List<JournalLine> ext = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            app.add(new BidEventLine(NOW.minusSeconds(2L * i), bidId, "DON-AAAAAAA1", "DEPART", null));
            ext.add(new JournalLine(NOW.minusSeconds(2L * i + 1), parcelId, "DON-BBBBBBB2", "CREATED", null));
        }
        when(bidEvents.eventsAtStore(any(), any(), any())).thenReturn(app);
        when(external.journal(any(), any(), any())).thenReturn(ext);

        List<StoreJournalEntry> entries = service.journal(caller, abidjan.getId(), null);

        assertThat(entries).hasSize(500);
        assertThat(entries.get(0).at()).isEqualTo(NOW);
        assertThat(entries.get(499).at()).isEqualTo(NOW.minusSeconds(499));
    }

    @Test
    @DisplayName("les prénoms sont lus en une fois, pour les seuls auteurs présents")
    void authorsReadOnce() {
        UserEntity awa = user("Awa");
        when(users.findAllById(any())).thenReturn(List.of(awa));
        when(bidEvents.eventsAtStore(any(), any(), any())).thenReturn(List.of(
                new BidEventLine(NOW, bidId, "DON-AAAAAAA1", "DEPART", awa.getId()),
                new BidEventLine(NOW, bidId, "DON-AAAAAAA1", "TRANSIT", awa.getId())));

        service.journal(caller, abidjan.getId(), null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<UUID>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(users).findAllById(ids.capture());
        assertThat(ids.getValue()).containsExactly(awa.getId());
    }

    // ── Droits ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("magasinier d'un autre magasin : 403 wrong-store, aucune lecture")
    void otherStoreKeeper_isRefusedBeforeAnyRead() {
        StoreEntity lyon = store("Lyon", "Europe/Paris");
        when(access.readableStore(caller, lyon.getId())).thenThrow(StoreReadAccess.wrongStore());

        assertThatThrownBy(() -> service.journal(caller, lyon.getId(), null))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
        verifyNoInteractions(bidEvents, external, users);
    }

    @Test
    @DisplayName("aucune étape : liste vide, aucun prénom lu")
    void empty() {
        assertThat(service.journal(caller, abidjan.getId(), null)).isEmpty();
        verifyNoInteractions(users);
    }
}

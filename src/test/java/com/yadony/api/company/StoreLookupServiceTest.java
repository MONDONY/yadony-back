package com.yadony.api.company;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.StoreLookupResponse;
import com.yadony.api.company.port.BidsAtStore;
import com.yadony.api.company.port.BidsAtStore.BidAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore;
import com.yadony.api.company.port.ExternalParcelsAtStore.ExternalAtStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Recherche unique du guichet : analyse de la saisie (numéro, URL du QR d'un colis Yadony, URL {@code /c/} d'un colis
 * hors Yadony), colis d'un autre magasin ou d'une autre société, et actions selon le côté et l'étape.
 */
@DisplayName("Recherche unique du guichet")
class StoreLookupServiceTest {

    private static final String TOKEN = "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0U1v";

    private final StoreReadAccess access = mock(StoreReadAccess.class);
    private final StoreRepository stores = mock(StoreRepository.class);
    private final BidsAtStore bids = mock(BidsAtStore.class);
    private final ExternalParcelsAtStore external = mock(ExternalParcelsAtStore.class);
    private final StoreLookupService service = new StoreLookupService(access, stores, bids, external);

    private final UUID caller = UUID.randomUUID();
    private final UUID companyId = UUID.randomUUID();
    private StoreEntity paris;
    private StoreEntity abidjan;
    private StoreEntity lyon;

    private static StoreEntity store(UUID companyId, String name) {
        StoreEntity s = new StoreEntity(companyId, name, "Rue des Jardins", "Paris", "FR", new BigDecimal("48.891200"),
                new BigDecimal("2.345600"), null, "Europe/Paris", "{}");
        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
        return s;
    }

    @BeforeEach
    void setUp() {
        paris = store(companyId, "Paris 18e");
        abidjan = store(companyId, "Abidjan Cocody");
        lyon = store(companyId, "Lyon La Guillotière");
        for (StoreEntity s : List.of(paris, abidjan, lyon)) {
            when(stores.findById(s.getId())).thenReturn(Optional.of(s));
            when(access.readableStore(caller, s.getId())).thenReturn(s);
        }
        when(bids.byId(any())).thenReturn(Optional.empty());
        when(bids.byTrackingNumber(anyString())).thenReturn(Optional.empty());
        when(external.byTrackingNumber(anyString())).thenReturn(Optional.empty());
        when(external.byPublicToken(anyString())).thenReturn(Optional.empty());
    }

    private BidAtStore bid(String status, boolean departed, boolean receivedAtArrival) {
        return bid(companyId, paris, abidjan, status, departed, receivedAtArrival);
    }

    private BidAtStore bid(UUID owner, StoreEntity departure, StoreEntity arrival, String status, boolean departed,
                           boolean receivedAtArrival) {
        return new BidAtStore(UUID.randomUUID(), "DON-77B1MN3P", status, UUID.randomUUID(), owner,
                departure == null ? null : departure.getId(), arrival == null ? null : arrival.getId(),
                "Paris → Abidjan", "Aïssata K.", "Éloïse T.", departed, receivedAtArrival);
    }

    private ExternalAtStore ext(String status) {
        return ext(companyId, paris, abidjan, status);
    }

    private ExternalAtStore ext(UUID owner, StoreEntity departure, StoreEntity arrival, String status) {
        return new ExternalAtStore(UUID.randomUUID(), "DON-77B1MN3P", "CLOTHING", new BigDecimal("2.50"), "Awa D.",
                "Moussa T.", status, UUID.randomUUID(), null, "Paris → Abidjan", LocalDate.of(2026, 12, 20), owner,
                departure == null ? null : departure.getId(), arrival == null ? null : arrival.getId());
    }

    private StoreLookupResponse lookup(StoreEntity at, String q) {
        return service.lookup(caller, at.getId(), q);
    }

    // ── Analyse de la saisie (Review Focus 1, 2) ────────────────────────────

    @Test
    @DisplayName("lecteur de codes-barres : retour chariot, espaces, minuscules (« don 77b1mn3p ») = le numéro")
    void scannerInput_isTheNumber() {
        BidAtStore b = bid("ACCEPTED", false, false);
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(b));

        for (String q : new String[] {"DON-77B1MN3P", "don 77b1mn3p", " don77b1mn3p\r\n", "\r\ndon-77b1mn3p\r\n",
                "Don-77B1 MN3P"}) {
            StoreLookupResponse r = lookup(paris, q);
            assertThat(r.match()).as(q).isEqualTo("FOUND");
            assertThat(r.bidId()).as(q).isEqualTo(b.bidId());
        }
    }

    @Test
    @DisplayName("numéro inconnu des offres : cherché parmi les colis hors Yadony")
    void numberNotAnOffer_fallsBackToExternalParcels() {
        ExternalAtStore e = ext("AT_DEPARTURE_STORE");
        when(external.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(e));

        StoreLookupResponse r = lookup(paris, "don-77b1mn3p");

        assertThat(r.match()).isEqualTo("FOUND");
        assertThat(r.kind()).isEqualTo("EXTERNAL");
        assertThat(r.externalParcelId()).isEqualTo(e.id());
        assertThat(r.bidId()).isNull();
    }

    @Test
    @DisplayName("URL du QR d'un colis Yadony : l'identifiant est lu dans le chemin, quel que soit l'hôte, avec ou sans ?k=")
    void bidQrUrl_idReadFromPathWhateverTheHost() {
        BidAtStore b = bid("ACCEPTED", false, false);
        when(bids.byId(b.bidId())).thenReturn(Optional.of(b));

        for (String host : new String[] {"https://yadony.com/api/v1", "https://staging.yadony.com/api/v1",
                "http://localhost:8080/api/v1"}) {
            assertThat(lookup(paris, host + "/tracking/" + b.bidId() + "/scan").match()).as(host).isEqualTo("FOUND");
        }
        assertThat(lookup(paris, "https://yadony.com/api/v1/tracking/" + b.bidId().toString().toUpperCase()
                + "/scan?k=abc-123_def\r\n").bidId()).isEqualTo(b.bidId());
        verify(bids, never()).byTrackingNumber(anyString());
        verifyNoInteractions(external);
    }

    @Test
    @DisplayName("URL /c/ d'un colis hors Yadony : cherché par jeton, jamais par numéro ; requête et fragment ignorés")
    void externalUrl_lookedUpByToken() {
        ExternalAtStore e = ext("ARRIVED");
        when(external.byPublicToken(TOKEN)).thenReturn(Optional.of(e));

        assertThat(lookup(abidjan, "https://yadony.com/c/" + TOKEN).externalParcelId()).isEqualTo(e.id());
        assertThat(lookup(abidjan, "  https://yadony.com/c/" + TOKEN + "?utm=qr#top\r\n").externalParcelId())
                .isEqualTo(e.id());
        verify(external, never()).byTrackingNumber(anyString());
        verifyNoInteractions(bids);
    }

    @Test
    @DisplayName("drapeau des colis hors Yadony éteint : l'URL /c/ ne trouve rien (NOT_FOUND), sans erreur")
    void externalFlagOff_externalUrlIsNotFound() {
        // Le port rend vide drapeau éteint.
        assertThat(lookup(abidjan, "https://yadony.com/c/" + TOKEN)).isEqualTo(StoreLookupResponse.notFound());
    }

    @Test
    @DisplayName("saisie vide, trop longue ou qui n'est ni numéro ni URL connue : NOT_FOUND, aucune recherche")
    void garbageInput_isNotFoundWithoutSearching() {
        for (String q : new String[] {null, "", "   ", "\r\n", "bonjour", "DON-77B1MN3", "https://yadony.com/autre",
                "https://yadony.com/c/trop-court", "x".repeat(5000), "' OR 1=1 --"}) {
            assertThat(lookup(paris, q)).as(String.valueOf(q)).isEqualTo(StoreLookupResponse.notFound());
        }
        verifyNoInteractions(bids, external);
    }

    @Test
    @DisplayName("jeton qui n'est pas un chemin /c/ valide mais un jeton nu : pas reconnu (le jeton vient d'un lien)")
    void bareTokenIsNotAToken() {
        assertThat(lookup(paris, TOKEN)).isEqualTo(StoreLookupResponse.notFound());
        verifyNoInteractions(external);
    }

    // ── Magasin et société (Review Focus 3) ─────────────────────────────────

    @Test
    @DisplayName("même société, autre magasin : OTHER_STORE avec le nom du magasin du prochain geste, rien d'autre")
    void sameCompanyOtherStore_namesTheRightStore() {
        // Colis encore à recevoir au départ : le magasin du prochain geste est celui de départ.
        when(bids.byTrackingNumber("DON-77B1MN3P"))
                .thenReturn(Optional.of(bid(companyId, lyon, abidjan, "ACCEPTED", false, false)));

        StoreLookupResponse r = lookup(paris, "DON-77B1MN3P");

        assertThat(r).isEqualTo(StoreLookupResponse.otherStore("APP", "Lyon La Guillotière"));
        assertThat(r.bidId()).isNull();
        assertThat(r.trackingNumber()).isNull();
        assertThat(r.senderShortName()).isNull();
        assertThat(r.actions()).isNull();
    }

    @Test
    @DisplayName("colis en route vers un autre magasin d'arrivée : OTHER_STORE avec le magasin d'arrivée")
    void inTransit_namesTheArrivalStore() {
        when(bids.byTrackingNumber("DON-77B1MN3P"))
                .thenReturn(Optional.of(bid(companyId, paris, lyon, "IN_TRANSIT", true, false)));

        assertThat(lookup(abidjan, "DON-77B1MN3P")).isEqualTo(StoreLookupResponse.otherStore("APP", "Lyon La Guillotière"));
    }

    @Test
    @DisplayName("colis hors Yadony d'un autre magasin de la société : OTHER_STORE (type EXTERNAL)")
    void externalOtherStore() {
        when(external.byTrackingNumber("DON-77B1MN3P"))
                .thenReturn(Optional.of(ext(companyId, lyon, abidjan, "AT_DEPARTURE_STORE")));

        assertThat(lookup(paris, "DON-77B1MN3P"))
                .isEqualTo(StoreLookupResponse.otherStore("EXTERNAL", "Lyon La Guillotière"));
    }

    @Test
    @DisplayName("autre société : NOT_FOUND, même réponse qu'un numéro inconnu, pour les deux types")
    void otherCompany_isNotFound() {
        UUID rival = UUID.randomUUID();
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid(rival, paris, abidjan, "ACCEPTED", false, false)));
        assertThat(lookup(paris, "DON-77B1MN3P")).isEqualTo(StoreLookupResponse.notFound());

        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.empty());
        when(external.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(ext(rival, paris, abidjan, "ARRIVED")));
        assertThat(lookup(abidjan, "DON-77B1MN3P")).isEqualTo(StoreLookupResponse.notFound());
        when(external.byPublicToken(TOKEN)).thenReturn(Optional.of(ext(rival, paris, abidjan, "ARRIVED")));
        assertThat(lookup(abidjan, "https://yadony.com/c/" + TOKEN)).isEqualTo(StoreLookupResponse.notFound());
    }

    @Test
    @DisplayName("même société mais trajet sans magasin de ce côté : OTHER_STORE sans nom")
    void sameCompanyTripWithoutStores_otherStoreWithoutName() {
        when(bids.byTrackingNumber("DON-77B1MN3P"))
                .thenReturn(Optional.of(bid(companyId, null, null, "ACCEPTED", false, false)));

        assertThat(lookup(paris, "DON-77B1MN3P")).isEqualTo(StoreLookupResponse.otherStore("APP", null));
    }

    @Test
    @DisplayName("offre en attente, refusée : ce n'est pas un colis, NOT_FOUND")
    void pendingAndRejectedBids_areNotParcels() {
        for (String status : new String[] {"PENDING", "REJECTED"}) {
            when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid(status, false, false)));
            assertThat(lookup(paris, "DON-77B1MN3P")).as(status).isEqualTo(StoreLookupResponse.notFound());
        }
    }

    @Test
    @DisplayName("droit de lecture : le refus de l'accès (403 wrong-store) remonte avant toute recherche")
    void accessRefused_noLookup() {
        StoreEntity stranger = store(companyId, "Dakar");
        when(access.readableStore(caller, stranger.getId())).thenThrow(StoreReadAccess.wrongStore());

        assertThatThrownBy(() -> service.lookup(caller, stranger.getId(), "DON-77B1MN3P"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("wrong-store"));
        verifyNoInteractions(bids, external);
    }

    // ── Contenu d'une réponse FOUND ─────────────────────────────────────────

    @Test
    @DisplayName("colis Yadony trouvé : champs, côté départ sans destinataire")
    void foundBid_departureSideHidesRecipient() {
        BidAtStore b = bid("ACCEPTED", false, false);
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(b));

        StoreLookupResponse r = lookup(paris, "DON-77B1MN3P");

        assertThat(r.match()).isEqualTo("FOUND");
        assertThat(r.kind()).isEqualTo("APP");
        assertThat(r.trackingNumber()).isEqualTo("DON-77B1MN3P");
        assertThat(r.status()).isEqualTo("ACCEPTED");
        assertThat(r.side()).isEqualTo("DEPARTURE");
        assertThat(r.announcementId()).isEqualTo(b.announcementId());
        assertThat(r.routeLabel()).isEqualTo("Paris → Abidjan");
        assertThat(r.senderShortName()).isEqualTo("Aïssata K.");
        assertThat(r.recipientShortName()).isNull();
        assertThat(r.otherStoreName()).isNull();
    }

    @Test
    @DisplayName("côté arrivée : le destinataire en prénom et initiale")
    void foundBid_arrivalSideShowsRecipient() {
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid("ARRIVED", true, true)));

        StoreLookupResponse r = lookup(abidjan, "DON-77B1MN3P");

        assertThat(r.side()).isEqualTo("ARRIVAL");
        assertThat(r.recipientShortName()).isEqualTo("Éloïse T.");
    }

    // ── Actions ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("actions d'un colis Yadony selon le côté et l'étape")
    void bidActions() {
        assertThat(actionsOf(paris, bid("ACCEPTED", false, false))).containsExactly("RECEIVE");
        assertThat(actionsOf(paris, bid("HANDED_OVER", false, false))).containsExactly("HAND_OVER");
        assertThat(actionsOf(paris, bid("HANDED_OVER", true, false))).isEmpty();
        assertThat(actionsOf(paris, bid("IN_TRANSIT", true, false))).isEmpty();
        assertThat(actionsOf(abidjan, bid("HANDED_OVER", true, false))).containsExactly("MARK_ARRIVED");
        assertThat(actionsOf(abidjan, bid("IN_TRANSIT", true, false))).containsExactly("MARK_ARRIVED");
        assertThat(actionsOf(abidjan, bid("IN_TRANSIT", true, true))).isEmpty();
        assertThat(actionsOf(abidjan, bid("ARRIVED", true, true))).containsExactly("DELIVER_WITH_CODE");
        assertThat(actionsOf(abidjan, bid("ACCEPTED", false, false))).isEmpty();
        assertThat(actionsOf(abidjan, bid("COMPLETED", true, true))).isEmpty();
        assertThat(actionsOf(paris, bid("CANCELLED", false, false))).isEmpty();
    }

    @Test
    @DisplayName("actions d'un colis hors Yadony selon le côté et l'étape : jamais de code")
    void externalActions() {
        assertThat(extActionsOf(paris, ext("AT_DEPARTURE_STORE"))).containsExactly("HAND_OVER");
        assertThat(extActionsOf(paris, ext("WITH_TRAVELER"))).isEmpty();
        assertThat(extActionsOf(abidjan, ext("WITH_TRAVELER"))).containsExactly("MARK_ARRIVED");
        assertThat(extActionsOf(abidjan, ext("ARRIVED"))).containsExactly("DELIVER");
        assertThat(extActionsOf(abidjan, ext("DELIVERED"))).isEmpty();
        assertThat(extActionsOf(abidjan, ext("AT_DEPARTURE_STORE"))).isEmpty();
        assertThat(extActionsOf(paris, ext("RETURNED"))).isEmpty();
        assertThat(extActionsOf(paris, ext("CANCELLED"))).isEmpty();
    }

    @Test
    @DisplayName("même magasin aux deux bouts : le départ prime tant que le colis y attend, puis l'arrivée")
    void sameStoreAtBothEnds() {
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid(companyId, paris, paris, "ACCEPTED", false, false)));
        assertThat(lookup(paris, "DON-77B1MN3P").side()).isEqualTo("DEPARTURE");
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(bid(companyId, paris, paris, "HANDED_OVER", true, false)));
        StoreLookupResponse r = lookup(paris, "DON-77B1MN3P");
        assertThat(r.side()).isEqualTo("ARRIVAL");
        assertThat(r.actions()).containsExactly("MARK_ARRIVED");
    }

    private List<String> actionsOf(StoreEntity at, BidAtStore b) {
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(b));
        StoreLookupResponse r = lookup(at, "DON-77B1MN3P");
        assertThat(r.match()).isEqualTo("FOUND");
        return r.actions();
    }

    private List<String> extActionsOf(StoreEntity at, ExternalAtStore e) {
        when(bids.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.empty());
        when(external.byTrackingNumber("DON-77B1MN3P")).thenReturn(Optional.of(e));
        StoreLookupResponse r = lookup(at, "DON-77B1MN3P");
        assertThat(r.match()).isEqualTo("FOUND");
        return r.actions();
    }
}

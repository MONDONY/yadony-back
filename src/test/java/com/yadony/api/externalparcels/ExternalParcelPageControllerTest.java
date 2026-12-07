package com.yadony.api.externalparcels;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.common.StorageService;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.externalparcels.port.TripPort;
import com.yadony.api.externalparcels.port.TripPort.TripView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Page publique {@code /c/{token}} d'un colis hors Yadony, sans compte : statut, trajet, étapes, lieu de retrait,
 * photo signée, prénom du destinataire seulement. Le trajet et le stockage sont des doublures (le port du trajet est testé à part) ; le
 * magasin d'arrivée est un vrai magasin lu par {@code StoreViews} ; les colis et leurs étapes passent par la vraie base H2.
 */
@SpringBootTest(properties = {"yadony.external-parcels.enabled=true", "yadony.company.stores.enabled=true"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ExternalParcelPageControllerTest {

    private static final String SENDER_PHONE = "+33612345678";
    private static final String RECIPIENT_PHONE = "+221771234567";
    private static final String PHOTO_URL = "https://r2.example/signed/colis.jpg";

    @Autowired MockMvc mockMvc;
    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageService storage;
    @MockitoBean TripPort trips;
    @Autowired UserRepository users;
    @Autowired StoreRepository storeRepository;

    private final UUID announcementId = UUID.randomUUID();
    private static final String ALWAYS_OPEN = "{\"monday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"tuesday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"wednesday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"thursday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"friday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"saturday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}],"
            + "\"sunday\":[{\"open\":\"00:00\",\"close\":\"24:00\"}]}";

    private UUID arrivalStoreId;
    private String token;

    @BeforeEach
    void setUp() {
        clean();
        when(storage.generatePresignedUrl(any(), any())).thenReturn(PHOTO_URL);
        arrivalStoreId = saveStore("{}").getId();
        when(trips.findForPublicPage(announcementId)).thenReturn(Optional.of(trip(arrivalStoreId)));
    }

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM external_parcel_events");
        jdbc.update("DELETE FROM external_parcels");
        CompanyTestData.wipe(jdbc);
    }

    private StoreEntity saveStore(String openingHours) {
        UserEntity co = new UserEntity();
        co.setFirebaseUid("uid-extpage-co-" + UUID.randomUUID());
        co.setUsername("extpageco" + UUID.randomUUID().toString().substring(0, 8));
        co.setStatus(UserStatus.ACTIVE);
        co.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        co.setKycStatus(KycStatus.VERIFIED);
        co.setGpPro(true);
        co.setBusinessName("ETS KONE");
        co.setBusinessCountry("SN");
        UserEntity company = users.save(co);
        return storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Boutique Sandaga",
                "12 rue Sandaga, Dakar", "Dakar", "SN", new BigDecimal("14.693400"), new BigDecimal("-17.444700"),
                "+221771230000", "Africa/Dakar", openingHours));
    }

    private TripView trip(UUID arrivalStore) {
        return new TripView(announcementId, UUID.randomUUID(), UUID.randomUUID(), "ACTIVE", true, false,
                arrivalStore, "Paris", "Dakar", LocalDateTime.of(2026, 12, 20, 14, 30), "FR", "SN");
    }

    private ExternalParcelEntity saveParcel(ExternalParcelStatus status) {
        token = ExternalParcelTokens.newToken();
        ExternalParcelEntity p = new ExternalParcelEntity(announcementId, UUID.randomUUID(), UUID.randomUUID(), "DON-PAGE0001",
                token,
                ExternalParcelTokens.hash(token), "external_parcels/trip/photo.jpg", new BigDecimal("4.50"),
                "CLOTHING");
        p.setSender("Awa Diallo", SENDER_PHONE, "k".repeat(64));
        p.setRecipient("Moussa Traoré", RECIPIENT_PHONE, "r".repeat(64));
        p.setStatus(status);
        ExternalParcelEntity saved = parcels.saveAndFlush(p);
        events.saveAndFlush(new ExternalParcelEventEntity(saved.getId(), ExternalParcelEventType.CREATED, null, null,
                LocalDateTime.of(2026, 12, 18, 9, 5)));
        events.saveAndFlush(new ExternalParcelEventEntity(saved.getId(), ExternalParcelEventType.HANDED_TO_TRAVELER,
                null, null, LocalDateTime.of(2026, 12, 19, 16, 40)));
        return saved;
    }

    @Test
    void page_validToken_rendersStatusStepsAndNoPhone() throws Exception {
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        String html = mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Hors Yadony")))
                .andExpect(content().string(containsString("Remis au voyageur")))
                .andExpect(content().string(containsString("Paris")))
                .andExpect(content().string(containsString("Dakar")))
                .andExpect(content().string(containsString("DON-PAGE0001")))
                .andExpect(content().string(containsString("19/12/2026 16:40")))
                .andExpect(content().string(containsString("Boutique Sandaga")))
                .andExpect(content().string(containsString("12 rue Sandaga, Dakar")))
                .andExpect(content().string(containsString("Fermé actuellement")))
                .andExpect(content().string(containsString(PHOTO_URL)))
                .andExpect(content().string(containsString("Moussa")))
                .andExpect(content().string(containsString("Ouvrir dans Yadony")))
                .andExpect(content().string(containsString("Télécharger l&#39;app")))
                .andReturn().getResponse().getContentAsString();

        assertThat(html).doesNotContain("771230000").doesNotContain("+33").doesNotContain("+221").doesNotContain("33612345678")
                .doesNotContain("771234567").doesNotContain("Traoré").doesNotContain("Awa")
                .doesNotContain("Diallo").doesNotContain("4.50").doesNotContain("4,50");
        verify(storage).generatePresignedUrl("external_parcels/trip/photo.jpg", Duration.ofHours(1));
    }

    @Test
    void page_stepTimes_areLocalToTheCityOfTheirSide() throws Exception {
        when(trips.knownZone(announcementId, TripPort.Side.DEPARTURE))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("Europe/Paris"), true)));
        when(trips.knownZone(announcementId, TripPort.Side.ARRIVAL))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("Africa/Dakar"), true)));
        ExternalParcelEntity p = saveParcel(ExternalParcelStatus.DELIVERED);
        // Arrivée 21/12 à 23:30 UTC : 23:30 à Dakar (UTC+0) ; livraison 22/12 à 10:15 UTC.
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.ARRIVED, null, null,
                LocalDateTime.of(2026, 12, 21, 23, 30)));
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.DELIVERED, null, null,
                LocalDateTime.of(2026, 12, 22, 10, 15)));

        String html = mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Départ à Paris (UTC+1 en décembre) : 09:05 UTC → 10:05, 16:40 UTC → 17:40.
        assertThat(html).contains("18/12/2026 10:05 (heure de Paris)")
                .contains("19/12/2026 17:40 (heure de Paris)")
                .contains("21/12/2026 23:30 (heure de Dakar)")
                .contains("22/12/2026 10:15 (heure de Dakar)")
                .doesNotContain("UTC");
    }

    @Test
    void page_returnedAfterArrival_isAtArrivalTime_beforeArrival_atDepartureTime() throws Exception {
        when(trips.knownZone(announcementId, TripPort.Side.DEPARTURE))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("Europe/Paris"), true)));
        when(trips.knownZone(announcementId, TripPort.Side.ARRIVAL))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("Africa/Abidjan"), true)));
        when(trips.findForPublicPage(announcementId)).thenReturn(Optional.of(new TripView(announcementId,
                UUID.randomUUID(), null, "ACTIVE", true, false, null, "Paris", "Abidjan",
                LocalDateTime.of(2026, 12, 20, 14, 30), "FR", "CI")));
        ExternalParcelEntity p = saveParcel(ExternalParcelStatus.RETURNED);
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.RETURNED, null, null,
                LocalDateTime.of(2026, 12, 19, 18, 0)));

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("19/12/2026 19:00 (heure de Paris)")));

        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.ARRIVED, null, null,
                LocalDateTime.of(2026, 12, 19, 17, 0)));

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("19/12/2026 17:00 (heure d&#39;Abidjan)")))
                .andExpect(content().string(containsString("19/12/2026 18:00 (heure d&#39;Abidjan)")));
    }

    @Test
    void page_zoneOfAMultiZoneCountry_namesTheZone_notTheCity() throws Exception {
        // Ville absente du référentiel, fuseau principal des États-Unis : Village n'est peut-être pas à New York.
        when(trips.knownZone(announcementId, TripPort.Side.DEPARTURE))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("America/New_York"), false)));
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        String html = mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 16:40 UTC le 19/12 : 11:40 à New York (UTC-5).
        assertThat(html).contains("19/12/2026 11:40 (").doesNotContain("heure de Paris");
    }

    @Test
    void page_unknownZone_saysUtc() throws Exception {
        when(trips.knownZone(any(), any())).thenReturn(Optional.empty());
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("19/12/2026 16:40 UTC")));
    }

    @Test
    void page_englishLocalTime_namesTheCity() throws Exception {
        when(trips.knownZone(announcementId, TripPort.Side.DEPARTURE))
                .thenReturn(Optional.of(new TripPort.LocalZone(java.time.ZoneId.of("Europe/Paris"), true)));
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/c/" + token).header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Dec 19, 2026 17:40 (Paris time)")));
    }

    @Test
    void page_openArrivalStore_saysOpenNow() throws Exception {
        UUID openStore = saveStore(ALWAYS_OPEN).getId();
        when(trips.findForPublicPage(announcementId)).thenReturn(Optional.of(trip(openStore)));
        saveParcel(ExternalParcelStatus.ARRIVED);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Ouvert actuellement")))
                .andExpect(content().string(not(containsString("Fermé actuellement"))));
    }

    @Test
    void page_englishRequest_isTranslated() throws Exception {
        saveParcel(ExternalParcelStatus.ARRIVED);

        mockMvc.perform(get("/c/" + token).header("Accept-Language", "en"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Outside Yadony")))
                .andExpect(content().string(containsString("Arrived at destination")))
                .andExpect(content().string(containsString("Open in Yadony")))
                .andExpect(content().string(not(containsString("Hors Yadony"))));
    }

    @Test
    void page_withoutArrivalStore_saysAsAgreedWithTheTraveler() throws Exception {
        when(trips.findForPublicPage(announcementId)).thenReturn(Optional.of(trip(null)));
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Comme convenu avec le voyageur")))
                .andExpect(content().string(not(containsString("Boutique Sandaga"))));
    }

    @Test
    void page_unknownToken_returns410() throws Exception {
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        mockMvc.perform(get("/c/" + ExternalParcelTokens.newToken()))
                .andExpect(status().isGone())
                .andExpect(content().string(containsString("n&#39;est plus valable")))
                .andExpect(content().string(not(containsString("DON-PAGE0001"))))
                .andExpect(content().string(not(containsString("Moussa"))));
    }

    @Test
    void page_malformedToken_returns410SameBody() throws Exception {
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        String unknown = mockMvc.perform(get("/c/" + ExternalParcelTokens.newToken()))
                .andExpect(status().isGone()).andReturn().getResponse().getContentAsString();
        for (String malformed : new String[] {"abc", "x".repeat(200), "a b", "<script>", "é".repeat(43)}) {
            String body = mockMvc.perform(get("/c/" + malformed))
                    .andExpect(status().isGone()).andReturn().getResponse().getContentAsString();
            assertThat(body).isEqualTo(unknown);
        }
    }

    @Test
    void page_anonymizedParcel_returns410() throws Exception {
        ExternalParcelEntity p = saveParcel(ExternalParcelStatus.DELIVERED);
        p.setAnonymizedAt(LocalDateTime.of(2027, 12, 25, 0, 0));
        parcels.saveAndFlush(p);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isGone())
                .andExpect(content().string(not(containsString("DON-PAGE0001"))));
        verifyNoInteractions(storage);
    }

    @Test
    void page_deletedParcel_returns410() throws Exception {
        ExternalParcelEntity p = saveParcel(ExternalParcelStatus.WITH_TRAVELER);
        jdbc.update("UPDATE external_parcels SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", p.getId());

        mockMvc.perform(get("/c/" + token)).andExpect(status().isGone());
    }

    @Test
    void page_setsNoStoreNoIndexNoReferrerHeaders() throws Exception {
        saveParcel(ExternalParcelStatus.WITH_TRAVELER);

        for (String path : new String[] {"/c/" + token, "/c/" + ExternalParcelTokens.newToken(), "/c/abc"}) {
            mockMvc.perform(get(path))
                    .andExpect(header().string("Cache-Control", containsString("no-store")))
                    .andExpect(header().string("X-Robots-Tag", "noindex, nofollow"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"));
        }
    }

    @Test
    void page_photoOfParcelWithoutPhotoKey_isOmitted() throws Exception {
        ExternalParcelEntity p = saveParcel(ExternalParcelStatus.WITH_TRAVELER);
        p.setPhotoKey("");
        parcels.saveAndFlush(p);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString(PHOTO_URL))));
        verify(storage, org.mockito.Mockito.never()).generatePresignedUrl(any(), eq(Duration.ofHours(1)));
    }

    @Test
    void page_tripNoLongerReadable_stillShowsStatus() throws Exception {
        when(trips.findForPublicPage(announcementId)).thenReturn(Optional.empty());
        saveParcel(ExternalParcelStatus.CANCELLED);

        mockMvc.perform(get("/c/" + token))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Annulé")));
    }
}

package com.yadony.api.externalparcels;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.auth.events.UserPhoneAttachedEvent;
import com.yadony.api.auth.events.UserRegisteredEvent;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.CompanyTestData;
import com.yadony.api.common.StorageService;
import com.yadony.api.externalparcels.port.PhonePort;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.CapacityUnit;
import com.yadony.api.matching.TransportMode;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rattachement d'un colis hors Yadony à un compte : au rattrapage (inscription, ajout du numéro) sur le numéro de
 * confiance seulement, par « Ajouter à mes colis » (numéro de suivi), et la liste « mes colis » qui ne montre jamais
 * un téléphone ni un montant. Sur PostgreSQL embarqué : les index de V422 et les verrous sont réels.
 */
@SpringBootTest(properties = "yadony.external-parcels.enabled=true")
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
class ExternalParcelLinkingIT {

    private static final String SENDER_PHONE = "+33612345678";
    private static final String RECIPIENT_PHONE = "+221771234567";
    private static final String PHOTO_URL = "https://signed.test/colis.jpg";

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.company.stores.enabled", () -> true);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired ExternalParcelLinker linker;
    @Autowired PhonePort phones;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;
    /** Écoute aussi l'inscription : son code de parrainage (clé étrangère vers l'utilisateur) gênerait le nettoyage. */
    @MockitoBean com.yadony.api.referral.UserRegisteredReferralListener referralListener;

    private UserEntity carrier;
    private UserEntity awa;
    private UserEntity moussa;
    private UserEntity stranger;
    private AnnouncementEntity trip;

    @BeforeEach
    void setUp() {
        cleanUp();
        carrier = persistUser("uid-link-carrier", "linkcarrier", "Ibrahima");
        awa = persistUser("uid-link-awa", "linkawa", "Awa");
        moussa = persistUser("uid-link-moussa", "linkmoussa", "Moussa");
        stranger = persistUser("uid-link-stranger", "linkstranger", "Fatou");
        trip = persistTrip();
        when(storage.generatePresignedUrl(anyString(), any())).thenReturn(PHOTO_URL);
    }

    @AfterEach
    void wipe() {
        cleanUp();
    }

    private void cleanUp() {
        jdbc.update("UPDATE announcements SET linked_package_request_id = NULL");
        jdbc.update("DELETE FROM package_requests");
        CompanyTestData.wipe(jdbc);
    }

    // ── Rattrapage ──────────────────────────────────────────────────────────

    @Test
    void registration_withMatchingSmsPhone_linksSenderSide() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0001", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(awa, SENDER_PHONE);

        publisher.publishEvent(new UserRegisteredEvent(awa.getId(), awa.getFirebaseUid()));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
            assertThat(saved.getSenderUserId()).isEqualTo(awa.getId());
            assertThat(saved.getRecipientUserId()).isNull();
        });
    }

    @Test
    void phoneAttached_withMatchingSmsPhone_linksRecipientSide() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0002", ExternalParcelStatus.ARRIVED);
        smsPhone(moussa, RECIPIENT_PHONE);

        publisher.publishEvent(new UserPhoneAttachedEvent(moussa.getId()));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
            assertThat(saved.getRecipientUserId()).isEqualTo(moussa.getId());
            assertThat(saved.getSenderUserId()).isNull();
        });
    }

    @Test
    void registration_withOnlyDeclaredPhone_linksNothing() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0003", ExternalParcelStatus.WITH_TRAVELER);
        when(firebaseContact.getContact(awa.getFirebaseUid()))
                .thenReturn(new FirebaseContactService.Contact(null, null, SENDER_PHONE));

        assertThat(linker.catchUp(awa.getId())).isZero();

        ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
        assertThat(saved.getSenderUserId()).isNull();
        assertThat(saved.getRecipientUserId()).isNull();
    }

    @Test
    void catchUp_withoutAnyPhone_linksNothing() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0004", ExternalParcelStatus.WITH_TRAVELER);

        assertThat(linker.catchUp(awa.getId())).isZero();

        assertThat(parcels.findById(parcel.getId()).orElseThrow().getSenderUserId()).isNull();
    }

    @Test
    void catchUp_ignoresParcelsOlderThan30Days() {
        ExternalParcelEntity old = saveParcel("DON-LINK0005", ExternalParcelStatus.WITH_TRAVELER);
        ageBy(old, 31);
        ExternalParcelEntity recent = saveParcel("DON-LINK0006", ExternalParcelStatus.WITH_TRAVELER);
        ageBy(recent, 29);
        smsPhone(awa, SENDER_PHONE);

        assertThat(linker.catchUp(awa.getId())).isEqualTo(1);

        assertThat(parcels.findById(old.getId()).orElseThrow().getSenderUserId()).isNull();
        assertThat(parcels.findById(recent.getId()).orElseThrow().getSenderUserId()).isEqualTo(awa.getId());
    }

    @Test
    void catchUp_skipsClosedParcels() {
        smsPhone(awa, SENDER_PHONE);
        List<ExternalParcelEntity> closed = List.of(
                saveParcel("DON-LINK0007", ExternalParcelStatus.DELIVERED),
                saveParcel("DON-LINK0008", ExternalParcelStatus.RETURNED),
                saveParcel("DON-LINK0009", ExternalParcelStatus.CANCELLED));

        assertThat(linker.catchUp(awa.getId())).isZero();

        closed.forEach(p -> assertThat(parcels.findById(p.getId()).orElseThrow().getSenderUserId()).isNull());
    }

    @Test
    void catchUp_neverOverwritesAnotherAccount() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0010", ExternalParcelStatus.WITH_TRAVELER);
        parcel.setSenderUserId(stranger.getId());
        parcels.saveAndFlush(parcel);
        smsPhone(awa, SENDER_PHONE);

        assertThat(linker.catchUp(awa.getId())).isZero();

        assertThat(parcels.findById(parcel.getId()).orElseThrow().getSenderUserId()).isEqualTo(stranger.getId());
    }

    @Test
    void catchUp_isIdempotent_andLinksBothSidesWhenBothPhonesAreHis() {
        ExternalParcelEntity parcel = saveParcel("DON-LINK0011", ExternalParcelStatus.WITH_TRAVELER);
        parcel.setRecipient("Awa Diallo", SENDER_PHONE, phones.digitsKey(SENDER_PHONE));
        parcels.saveAndFlush(parcel);
        smsPhone(awa, SENDER_PHONE);

        assertThat(linker.catchUp(awa.getId())).isEqualTo(2);
        assertThat(linker.catchUp(awa.getId())).isZero();

        ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
        assertThat(saved.getSenderUserId()).isEqualTo(awa.getId());
        assertThat(saved.getRecipientUserId()).isEqualTo(awa.getId());
    }

    // ── « Ajouter à mes colis » ─────────────────────────────────────────────

    @Test
    void claim_withMatchingPhone_links() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-ABCD1234")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(parcel.getId().toString()))
                .andExpect(jsonPath("$.trackingNumber").value("DON-ABCD1234"))
                .andExpect(jsonPath("$.role").value("SENDER"))
                .andExpect(jsonPath("$.status").value("WITH_TRAVELER"))
                .andExpect(jsonPath("$.counterpartFirstName").value("Moussa"));

        assertThat(parcels.findById(parcel.getId()).orElseThrow().getSenderUserId()).isEqualTo(awa.getId());
    }

    @Test
    void claim_acceptsLowercaseAndMissingDash() throws Exception {
        saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(moussa, RECIPIENT_PHONE);

        claim(moussa, "  don abcd1234 ")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RECIPIENT"))
                .andExpect(jsonPath("$.counterpartFirstName").value("Awa"));
    }

    @Test
    void claim_onDeliveredParcel_isAllowedForHistory() throws Exception {
        saveParcel("DON-ABCD1234", ExternalParcelStatus.DELIVERED);
        smsPhone(moussa, RECIPIENT_PHONE);

        claim(moussa, "DON-ABCD1234")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DELIVERED"));
    }

    @Test
    void claim_parcelOlderThan90Days_returns403WithTheSameBody() throws Exception {
        ExternalParcelEntity old = saveParcel("DON-OLDD0091", ExternalParcelStatus.WITH_TRAVELER);
        ageBy(old, 91);
        ExternalParcelEntity recent = saveParcel("DON-OLDD0089", ExternalParcelStatus.WITH_TRAVELER);
        ageBy(recent, 89);
        smsPhone(awa, SENDER_PHONE);

        String refused = claim(awa, "DON-OLDD0091").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"))
                .andReturn().getResponse().getContentAsString();
        String unknown = claim(awa, "DON-ZZZZ9999").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();

        assertThat(refused).isEqualTo(unknown);
        assertThat(parcels.findById(old.getId()).orElseThrow().getSenderUserId()).isNull();
        claim(awa, "DON-OLDD0089").andExpect(status().isOk());
    }

    @Test
    void claim_closedParcel_isAllowedFor29DaysAndRefusedAt31Days() throws Exception {
        closedParcel("DON-CLOS0029", ExternalParcelStatus.DELIVERED, ExternalParcelEventType.DELIVERED, 29);
        ExternalParcelEntity late = closedParcel("DON-CLOS0031", ExternalParcelStatus.DELIVERED,
                ExternalParcelEventType.DELIVERED, 31);
        closedParcel("DON-CLOS0032", ExternalParcelStatus.CANCELLED, ExternalParcelEventType.CANCELLED, 31);
        closedParcel("DON-CLOS0033", ExternalParcelStatus.RETURNED, ExternalParcelEventType.RETURNED, 31);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-CLOS0029").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DELIVERED"));
        claim(awa, "DON-CLOS0031").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));
        claim(awa, "DON-CLOS0032").andExpect(status().isForbidden());
        claim(awa, "DON-CLOS0033").andExpect(status().isForbidden());
        assertThat(parcels.findById(late.getId()).orElseThrow().getSenderUserId()).isNull();
    }

    @Test
    void claim_closedParcelWithoutEvent_usesDeliveredAt() throws Exception {
        ExternalParcelEntity p = saveParcel("DON-CLOS0034", ExternalParcelStatus.DELIVERED);
        p.setDeliveredAt(LocalDateTime.now(ZoneOffset.UTC).minusDays(31));
        parcels.saveAndFlush(p);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-CLOS0034").andExpect(status().isForbidden());
    }

    @Test
    void claim_alreadyLinkedAccount_alwaysFindsItsOldParcel() throws Exception {
        ExternalParcelEntity p = saveParcel("DON-MINE0001", ExternalParcelStatus.DELIVERED);
        p.setSenderUserId(awa.getId());
        parcels.saveAndFlush(p);
        ageBy(p, 200);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-MINE0001").andExpect(status().isOk()).andExpect(jsonPath("$.role").value("SENDER"));
    }

    @Test
    void claim_parcelOfNoRelationToThePhone_isRefusedBeforeAnyLinking() throws Exception {
        ExternalParcelEntity p = saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(stranger, "+33699999999");

        claim(stranger, "DON-ABCD1234").andExpect(status().isForbidden());

        ExternalParcelEntity saved = parcels.findById(p.getId()).orElseThrow();
        assertThat(saved.getSenderUserId()).isNull();
        assertThat(saved.getRecipientUserId()).isNull();
    }

    @Test
    void claim_isIdempotent() throws Exception {
        saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-ABCD1234").andExpect(status().isOk());
        claim(awa, "DON-ABCD1234").andExpect(status().isOk()).andExpect(jsonPath("$.role").value("SENDER"));
    }

    @Test
    void claim_wrongPhone_returns403NotYours() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(stranger, "+33699999999");

        claim(stranger, "DON-ABCD1234")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));

        ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
        assertThat(saved.getSenderUserId()).isNull();
        assertThat(saved.getRecipientUserId()).isNull();
    }

    @Test
    void claim_unknownNumber_returnsSame403() throws Exception {
        saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        smsPhone(stranger, "+33699999999");

        String wrongPhone = claim(stranger, "DON-ABCD1234").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();
        String unknown = claim(stranger, "DON-ZZZZ9999").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();
        String malformed = claim(stranger, "pas-un-numero").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();

        assertThat(unknown).isEqualTo(wrongPhone);
        assertThat(malformed).isEqualTo(wrongPhone);
    }

    @Test
    void claim_withoutTrustedPhone_returnsSame403() throws Exception {
        saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        when(firebaseContact.getContact(awa.getFirebaseUid()))
                .thenReturn(new FirebaseContactService.Contact(null, null, SENDER_PHONE));

        claim(awa, "DON-ABCD1234")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));
    }

    @Test
    void claim_sideAlreadyLinkedToAnotherAccount_returns403() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        parcel.setSenderUserId(stranger.getId());
        parcels.saveAndFlush(parcel);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-ABCD1234")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));

        assertThat(parcels.findById(parcel.getId()).orElseThrow().getSenderUserId()).isEqualTo(stranger.getId());
    }

    @Test
    void claim_anonymizedParcel_returns403() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.DELIVERED);
        parcel.setAnonymizedAt(LocalDateTime.now(ZoneOffset.UTC));
        parcels.saveAndFlush(parcel);
        smsPhone(awa, SENDER_PHONE);

        claim(awa, "DON-ABCD1234").andExpect(status().isForbidden());
    }

    // ── « Mes colis » ───────────────────────────────────────────────────────

    @Test
    void mine_neverExposesPhones() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.WITH_TRAVELER);
        events.saveAndFlush(new ExternalParcelEventEntity(parcel.getId(), ExternalParcelEventType.CREATED,
                carrier.getId(), null, LocalDateTime.of(2026, 12, 1, 10, 0)));
        parcel.setSenderUserId(awa.getId());
        parcels.saveAndFlush(parcel);
        saveParcel("DON-OTHER001", ExternalParcelStatus.WITH_TRAVELER); // sans rattachement : jamais listé

        String json = mockMvc.perform(get("/me/external-parcels").with(as(awa)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].trackingNumber").value("DON-ABCD1234"))
                .andExpect(jsonPath("$[0].role").value("SENDER"))
                .andExpect(jsonPath("$[0].status").value("WITH_TRAVELER"))
                .andExpect(jsonPath("$[0].departureCity").value("Paris"))
                .andExpect(jsonPath("$[0].arrivalCity").value("Dakar"))
                .andExpect(jsonPath("$[0].weightKg").value(4.5))
                .andExpect(jsonPath("$[0].contentCategory").value("CLOTHING"))
                .andExpect(jsonPath("$[0].photoUrl").value(PHOTO_URL))
                .andExpect(jsonPath("$[0].counterpartFirstName").value("Moussa"))
                .andExpect(jsonPath("$[0].travelerFirstName").value("Ibrahima"))
                .andExpect(jsonPath("$[0].trackingUrl")
                        .value("https://yadony.com/c/" + parcels.findById(parcel.getId()).orElseThrow().getPublicToken()))
                .andExpect(jsonPath("$[0].steps.length()").value(1))
                .andExpect(jsonPath("$[0].steps[0].type").value("CREATED"))
                .andReturn().getResponse().getContentAsString();

        assertThat(json).doesNotContain("33612345678", "221771234567", "612345678", "771234567")
                .doesNotContain("Diallo", "Traore")
                .doesNotContainIgnoringCase("phone").doesNotContainIgnoringCase("amount")
                .doesNotContainIgnoringCase("price");
    }

    @Test
    void mine_excludesAnonymizedParcels() throws Exception {
        ExternalParcelEntity visible = saveParcel("DON-VISI0001", ExternalParcelStatus.DELIVERED);
        visible.setSenderUserId(awa.getId());
        parcels.saveAndFlush(visible);
        ExternalParcelEntity erased = saveParcel("DON-ERAS0001", ExternalParcelStatus.DELIVERED);
        erased.setSenderUserId(awa.getId());
        erased.setAnonymizedAt(LocalDateTime.now(ZoneOffset.UTC));
        parcels.saveAndFlush(erased);

        mockMvc.perform(get("/me/external-parcels").with(as(awa)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].trackingNumber").value("DON-VISI0001"));
    }

    @Test
    void mine_recipientSeesSenderFirstName_andOtherAccountsSeeNothing() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.ARRIVED);
        parcel.setRecipientUserId(moussa.getId());
        parcels.saveAndFlush(parcel);

        mockMvc.perform(get("/me/external-parcels").with(as(moussa)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].role").value("RECIPIENT"))
                .andExpect(jsonPath("$[0].counterpartFirstName").value("Awa"));
        mockMvc.perform(get("/me/external-parcels").with(as(stranger)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    // ── « Ajouter à mes colis » par le jeton du lien ───────────────────────

    @Test
    void claimByToken_attachesWhenVerifiedPhoneMatches() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.ARRIVED);
        smsPhone(moussa, RECIPIENT_PHONE);

        claimByToken(moussa, parcel.getPublicToken())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(parcel.getId().toString()))
                .andExpect(jsonPath("$.trackingNumber").value("DON-ABCD1234"))
                .andExpect(jsonPath("$.role").value("RECIPIENT"))
                .andExpect(jsonPath("$.counterpartFirstName").value("Awa"));

        ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
        assertThat(saved.getRecipientUserId()).isEqualTo(moussa.getId());
        assertThat(saved.getSenderUserId()).isNull();
        // Idempotent.
        claimByToken(moussa, parcel.getPublicToken()).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("RECIPIENT"));
    }

    @Test
    void claimByToken_unknownToken_is403NotYours() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.ARRIVED);
        smsPhone(moussa, RECIPIENT_PHONE);

        String wrongPhone = claimByToken(stranger, parcel.getPublicToken()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"))
                .andReturn().getResponse().getContentAsString();
        String unknown = claimByToken(moussa, ExternalParcelTokens.newToken()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"))
                .andReturn().getResponse().getContentAsString();
        String malformed = claimByToken(moussa, "trop-court").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();
        String byNumber = claim(moussa, "DON-ZZZZ9999").andExpect(status().isForbidden())
                .andReturn().getResponse().getContentAsString();

        assertThat(unknown).isEqualTo(wrongPhone).isEqualTo(malformed).isEqualTo(byNumber);
        assertThat(parcels.findById(parcel.getId()).orElseThrow().getRecipientUserId()).isNull();
    }

    @Test
    void claimByToken_otherPhone_is403NotYours() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.ARRIVED);
        smsPhone(stranger, "+221779999999");

        claimByToken(stranger, parcel.getPublicToken()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));

        ExternalParcelEntity saved = parcels.findById(parcel.getId()).orElseThrow();
        assertThat(saved.getSenderUserId()).isNull();
        assertThat(saved.getRecipientUserId()).isNull();
    }

    @Test
    void claimByToken_appliesTheSameWindowAsTheNumber() throws Exception {
        ExternalParcelEntity old = saveParcel("DON-OLDD0091", ExternalParcelStatus.ARRIVED);
        ageBy(old, 91);
        smsPhone(moussa, RECIPIENT_PHONE);

        claimByToken(moussa, old.getPublicToken()).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("external-parcel-not-yours"));
    }

    @Test
    void claim_bothFieldsOrNone_isRefusedAsValidation() throws Exception {
        ExternalParcelEntity parcel = saveParcel("DON-ABCD1234", ExternalParcelStatus.ARRIVED);
        smsPhone(moussa, RECIPIENT_PHONE);

        for (java.util.Map<String, String> body : List.of(
                java.util.Map.of("trackingNumber", "DON-ABCD1234", "token", parcel.getPublicToken()),
                java.util.Map.<String, String>of(),
                java.util.Map.of("trackingNumber", "  "),
                java.util.Map.of("token", ""),
                java.util.Map.of("trackingNumber", "", "token", " "))) {
            mockMvc.perform(post("/me/external-parcels/claim").with(as(moussa))
                            .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"));
        }
        assertThat(parcels.findById(parcel.getId()).orElseThrow().getRecipientUserId()).isNull();
    }

    @Test
    void claimByToken_countsInHourlyLimit() throws Exception {
        UserEntity limited = persistUser("uid-link-limited", "linklimited", "Limite");
        // 20 essais par heure et par compte, les deux formes confondues (un seul compteur).
        for (int i = 0; i < 10; i++) {
            claim(limited, "DON-ZZZZ99" + String.format("%02d", i)).andExpect(status().isForbidden());
            claimByToken(limited, ExternalParcelTokens.newToken()).andExpect(status().isForbidden());
        }
        claimByToken(limited, ExternalParcelTokens.newToken()).andExpect(status().isTooManyRequests());
        claim(limited, "DON-ZZZZ9999").andExpect(status().isTooManyRequests());
    }

    // ── Aides ───────────────────────────────────────────────────────────────

    private org.springframework.test.web.servlet.ResultActions claim(UserEntity user, String number) throws Exception {
        return mockMvc.perform(post("/me/external-parcels/claim").with(as(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(java.util.Map.of("trackingNumber", number))));
    }

    private org.springframework.test.web.servlet.ResultActions claimByToken(UserEntity user, String token)
            throws Exception {
        return mockMvc.perform(post("/me/external-parcels/claim").with(as(user))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(java.util.Map.of("token", token))));
    }

    /** Colis clos dont l'étape de clôture date de {@code closedDaysAgo} jours, créé 35 jours avant (sous les 90). */
    private ExternalParcelEntity closedParcel(String number, ExternalParcelStatus status,
                                              ExternalParcelEventType closing, int closedDaysAgo) {
        ExternalParcelEntity p = saveParcel(number, status);
        ageBy(p, 35);
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), closing, carrier.getId(), null,
                LocalDateTime.now(ZoneOffset.UTC).minusDays(closedDaysAgo)));
        return p;
    }

    private void smsPhone(UserEntity user, String phone) {
        when(firebaseContact.getContact(user.getFirebaseUid()))
                .thenReturn(new FirebaseContactService.Contact(phone, null, null));
    }

    private void ageBy(ExternalParcelEntity parcel, int days) {
        jdbc.update("UPDATE external_parcels SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now(ZoneOffset.UTC).minusDays(days)), parcel.getId());
    }

    private ExternalParcelEntity saveParcel(String trackingNumber, ExternalParcelStatus status) {
        String token = ExternalParcelTokens.newToken();
        ExternalParcelEntity p = new ExternalParcelEntity(trip.getId(), carrier.getId(), trip.getTravelerId(), trackingNumber,
                token,
                ExternalParcelTokens.hash(token), "external_parcels/" + trip.getId() + "/1.jpg",
                new BigDecimal("4.50"), "CLOTHING");
        p.setSender("Awa Diallo", SENDER_PHONE, phones.digitsKey(SENDER_PHONE));
        p.setRecipient("Moussa Traore", RECIPIENT_PHONE, phones.digitsKey(RECIPIENT_PHONE));
        p.setStatus(status);
        return parcels.saveAndFlush(p);
    }

    private static RequestPostProcessor as(UserEntity user) {
        return authentication(new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UserEntity persistUser(String uid, String username, String firstName) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid(uid);
        u.setUsername(username);
        u.setFirstName(firstName);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setKycStatus(KycStatus.VERIFIED);
        return userRepository.saveAndFlush(u);
    }

    private AnnouncementEntity persistTrip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(carrier.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureCountryCode("FR");
        a.setArrivalCountryCode("SN");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.saveAndFlush(a);
    }
}

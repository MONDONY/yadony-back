package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.account.AdminRole;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.company.CompanyMemberEntity;
import com.yadony.api.company.CompanyMemberRepository;
import com.yadony.api.company.CompanyMemberRole;
import com.yadony.api.company.CompanyMemberStatus;
import com.yadony.api.company.InviteLinkEntity;
import com.yadony.api.company.InviteLinkRepository;
import com.yadony.api.company.StoreEntity;
import com.yadony.api.company.StoreRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Lecture admin des magasins, de l'équipe et des liens d'une société (fiche utilisateur), et de l'auteur et du
 * magasin de chaque scan (chronologie du colis). Pile de sécurité et base réelles ; seul Firebase est simulé.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
// Drapeau éteint pour toute la classe : l'admin voit quand même ce qui existe.
@org.springframework.test.context.TestPropertySource(properties = "yadony.company.stores.enabled=false")
class AdminCompanyStoresIntegrationTest {

    private static final String ALL_DAYS = "{\"monday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"tuesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"wednesday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"thursday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"friday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"saturday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}],"
            + "\"sunday\":[{\"open\":\"08:00\",\"close\":\"18:00\"}]}";

    /** Empreinte reconnaissable : ne doit jamais apparaître dans une réponse admin. */
    private static final String TOKEN_HASH = "ab".repeat(32);

    private static final AtomicLong NUMBERS = new AtomicLong(Math.floorMod(System.nanoTime(), 500_000_000L));

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired StoreRepository storeRepository;
    @Autowired CompanyMemberRepository memberRepository;
    @Autowired InviteLinkRepository inviteLinkRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired TrackingEventRepository trackingEventRepository;
    @Autowired JdbcTemplate jdbc;
    @Value("${yadony.company.stores.enabled}") boolean storesFlag;
    @MockitoBean FirebaseContactService firebaseContact;

    private UserEntity company;
    private StoreEntity paris;
    private StoreEntity archivedStore;
    private UserEntity keeper;
    private UserEntity carrier;

    @BeforeEach
    void setUp() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
        when(firebaseContact.getContact(any())).thenReturn(FirebaseContactService.Contact.EMPTY);
        company = persistUser("Kone", "Transports");
        paris = storeRepository.saveAndFlush(new StoreEntity(company.getId(), "Paris 18e", "12 rue Marcadet",
                "Paris", "FR", new BigDecimal("48.891200"), new BigDecimal("2.345600"), "+33142000000",
                "Europe/Paris", ALL_DAYS));
        archivedStore = new StoreEntity(company.getId(), "Ancien dépôt", "1 rue Vieille", "Lyon", "FR",
                new BigDecimal("45.750000"), new BigDecimal("4.850000"), null, "Europe/Paris", ALL_DAYS);
        archivedStore.archive();
        archivedStore = storeRepository.saveAndFlush(archivedStore);

        keeper = persistUser("Awa", "Traore");
        link(keeper, CompanyMemberRole.STOREKEEPER, paris.getId(), CompanyMemberStatus.ACCEPTED);
        carrier = persistUser("Moussa", "Sy");
        link(carrier, CompanyMemberRole.TRAVELER, null, CompanyMemberStatus.ACCEPTED);
        // Départ de l'équipe : jamais listé ni compté.
        UserEntity gone = persistUser("Parti", "Loin");
        link(gone, CompanyMemberRole.STOREKEEPER, paris.getId(), CompanyMemberStatus.REMOVED);
    }

    @AfterEach
    void wipe() {
        com.yadony.api.common.CompanyTestData.wipe(jdbc);
    }

    private static RequestPostProcessor admin(AdminRole role) {
        var principal = new AdminPrincipal(UUID.randomUUID(), "admin@yadony.test", role, false, "uid-" + role);
        var authorities = new ArrayList<SimpleGrantedAuthority>();
        authorities.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
        role.permissions().forEach(p -> authorities.add(new SimpleGrantedAuthority(p.name())));
        return authentication(new UsernamePasswordAuthenticationToken(principal, null, authorities));
    }

    private static RequestPostProcessor plainUser() {
        return authentication(new UsernamePasswordAuthenticationToken("uid-plain", null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private UserEntity persistUser(String firstName, String lastName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("admin-company-it-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setLastName(lastName);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        return userRepository.saveAndFlush(user);
    }

    private void link(UserEntity member, CompanyMemberRole role, UUID storeId, CompanyMemberStatus status) {
        CompanyMemberEntity link = new CompanyMemberEntity(company.getId(), member.getId(),
                OffsetDateTime.now(ZoneOffset.UTC), role, storeId);
        link.moveTo(status, OffsetDateTime.now(ZoneOffset.UTC));
        memberRepository.saveAndFlush(link);
    }

    private InviteLinkEntity inviteLink(CompanyMemberRole role, UUID storeId, String hash, OffsetDateTime expiresAt) {
        return inviteLinkRepository.saveAndFlush(new InviteLinkEntity(company.getId(), role, storeId, hash, expiresAt));
    }

    @Test
    void admin_user_detail_lists_stores_members_roles_links_without_token() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        inviteLink(CompanyMemberRole.STOREKEEPER, paris.getId(), TOKEN_HASH, now.plusDays(3));
        // Ni expiré, ni utilisé, ni révoqué ne doit apparaître.
        inviteLink(CompanyMemberRole.TRAVELER, null, "cd".repeat(32), now.minusDays(1));
        InviteLinkEntity used = inviteLink(CompanyMemberRole.TRAVELER, null, "ef".repeat(32), now.plusDays(3));
        used.markUsed(carrier.getId(), now);
        inviteLinkRepository.saveAndFlush(used);
        InviteLinkEntity revoked = inviteLink(CompanyMemberRole.TRAVELER, null, "01".repeat(32), now.plusDays(3));
        revoked.revoke(now);
        inviteLinkRepository.saveAndFlush(revoked);

        String body = mockMvc.perform(get("/admin/users/{id}", company.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isOk())
                // Magasins : statut, ville, nombre de magasiniers ; le téléphone du magasin est visible en admin.
                .andExpect(jsonPath("$.stores.length()").value(2))
                .andExpect(jsonPath("$.stores[?(@.name=='Paris 18e')].city").value("Paris"))
                .andExpect(jsonPath("$.stores[?(@.name=='Paris 18e')].status").value("ACTIVE"))
                .andExpect(jsonPath("$.stores[?(@.name=='Paris 18e')].storekeeperCount").value(1))
                .andExpect(jsonPath("$.stores[?(@.name=='Paris 18e')].phoneE164").value("+33142000000"))
                .andExpect(jsonPath("$.stores[?(@.name=='Ancien dépôt')].status").value("ARCHIVED"))
                .andExpect(jsonPath("$.stores[?(@.name=='Ancien dépôt')].storekeeperCount").value(0))
                // Équipe : rôle et magasin (le membre retiré est absent).
                .andExpect(jsonPath("$.members.length()").value(2))
                .andExpect(jsonPath("$.members[?(@.role=='STOREKEEPER')].storeName").value("Paris 18e"))
                .andExpect(jsonPath("$.members[?(@.role=='STOREKEEPER')].storeId").value(paris.getId().toString()))
                .andExpect(jsonPath("$.members[?(@.role=='STOREKEEPER')].displayName").value("Awa Traore"))
                .andExpect(jsonPath("$.members[?(@.role=='STOREKEEPER')].memberId").value(keeper.getId().toString()))
                .andExpect(jsonPath("$.members[?(@.role=='TRAVELER')].memberId").value(carrier.getId().toString()))
                .andExpect(jsonPath("$.members[?(@.role=='TRAVELER')].storeName").isEmpty())
                // Liens actifs : un seul, avec rôle, magasin, création et expiration.
                .andExpect(jsonPath("$.activeInviteLinks.length()").value(1))
                .andExpect(jsonPath("$.activeInviteLinks[0].role").value("STOREKEEPER"))
                .andExpect(jsonPath("$.activeInviteLinks[0].storeName").value("Paris 18e"))
                .andExpect(jsonPath("$.activeInviteLinks[0].createdAt").exists())
                .andExpect(jsonPath("$.activeInviteLinks[0].expiresAt").exists())
                .andReturn().getResponse().getContentAsString();

        // Jamais le jeton ni son empreinte, sous aucune forme.
        assertThat(body).doesNotContain(TOKEN_HASH).doesNotContainIgnoringCase("tokenHash");
    }

    @Test
    void admin_reads_company_data_regardless_of_the_stores_flag() throws Exception {
        // La classe force le drapeau éteint : l'admin voit quand même ce qui existe.
        assertThat(storesFlag).isFalse();
        mockMvc.perform(get("/admin/users/{id}", company.getId()).with(admin(AdminRole.SUPPORT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stores.length()").value(2));
    }

    @Test
    void user_detail_of_a_plain_user_has_no_company_fields() throws Exception {
        UserEntity plain = persistUser("Solo", "Voyageur");
        mockMvc.perform(get("/admin/users/{id}", plain.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stores").doesNotExist())
                .andExpect(jsonPath("$.members").doesNotExist())
                .andExpect(jsonPath("$.activeInviteLinks").doesNotExist());
    }

    @Test
    void admin_bid_detail_shows_actor_and_store_per_step() throws Exception {
        AnnouncementEntity trip = trip();
        BidEntity bid = bid(trip);
        LocalDateTime t0 = LocalDateTime.of(2026, 11, 20, 9, 0);
        scan(bid, TrackingEventType.DEPART, t0, keeper.getId(), paris.getId());
        scan(bid, TrackingEventType.STORE_ARRIVAL, t0.plusDays(3), keeper.getId(), paris.getId());
        // Étape antérieure à V416 : ni auteur ni magasin, aucun champ ajouté.
        scan(bid, TrackingEventType.ARRIVEE, t0.plusDays(4), null, null);

        var result = mockMvc.perform(get("/admin/bids/{id}/timeline", bid.getId()).with(admin(AdminRole.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='DEPART')].step").value("DEPART"))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='DEPART')].actorId")
                        .value(keeper.getId().toString()))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='DEPART')].actorDisplayName")
                        .value("Awa Traore"))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='DEPART')].storeName")
                        .value("Paris 18e"))
                // Le vrai type reste exposé tel quel côté admin.
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='STORE_ARRIVAL')].step")
                        .value("STORE_ARRIVAL"))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='STORE_ARRIVAL')].storeName")
                        .value("Paris 18e"))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='ARRIVEE')].step").value("ARRIVEE"))
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='ARRIVEE')].actorId").isEmpty())
                .andExpect(jsonPath("$.entries[?(@.kind=='SCAN' && @.label=='ARRIVEE')].storeName").isEmpty())
                .andReturn();

        // Pas de téléphone du magasin dans la chronologie : seulement son nom.
        assertThat(result.getResponse().getContentAsString()).doesNotContain("+33142000000");
    }

    @Test
    void non_admin_is_403() throws Exception {
        BidEntity bid = bid(trip());
        mockMvc.perform(get("/admin/users/{id}", company.getId()).with(plainUser()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/bids/{id}/timeline", bid.getId()).with(plainUser()))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/admin/users/{id}", company.getId())).andExpect(status().is4xxClientError());
    }

    private AnnouncementEntity trip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(company.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Abidjan");
        a.setDepartureDate(java.time.LocalDate.now().plusDays(5));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("12 rue Marcadet");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Cocody");
        a.setDeliveryLat(new BigDecimal("5.350000"));
        a.setDeliveryLng(new BigDecimal("-3.990000"));
        a.setAvailableKg(new BigDecimal("30.00"));
        a.setTotalKg(new BigDecimal("30.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setDepartureStoreId(paris.getId());
        return announcementRepository.saveAndFlush(a);
    }

    private BidEntity bid(AnnouncementEntity trip) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(trip.getId());
        bid.setSenderId(carrier.getId());
        bid.setRecipientName("Fatou Kone");
        bid.setDescription("Tissus wax");
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setNegotiatedNetEur(new BigDecimal("42.00"));
        bid.setStatus(BidStatus.IN_TRANSIT);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", NUMBERS.incrementAndGet()));
        return bidRepository.saveAndFlush(bid);
    }

    private void scan(BidEntity bid, TrackingEventType type, LocalDateTime at, UUID actorId, UUID storeId) {
        TrackingEventEntity e = new TrackingEventEntity();
        e.setBidId(bid.getId());
        e.setEventType(type);
        e.setScannedAt(at);
        e.setActorId(actorId);
        e.setStoreId(storeId);
        trackingEventRepository.saveAndFlush(e);
    }
}

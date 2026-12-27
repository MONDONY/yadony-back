package com.yadony.api.messaging;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserBlockEntity;
import com.yadony.api.auth.UserBlockJpaRepository;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.testsupport.SqlRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.lessThan;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contrat de {@code GET /conversations/presence} : qui voit la présence de qui. Un fil sans
 * présence à montrer est absent de la réponse, sans dire pourquoi. Relu chaque minute par
 * l'app : jamais de Firestore, et un nombre de requêtes SQL indépendant du nombre de fils.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class ConversationPresenceIT {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired UserBlockJpaRepository blockRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired ConversationRepository conversationRepository;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean FirestoreService firestoreService;

    private UserEntity awa;
    private UserEntity moussa;

    @BeforeEach
    void seed() {
        awa = persistUser("Awa");
        moussa = persistUser("Moussa");
    }

    @Test
    void interlocuteurPresent_enLigne() throws Exception {
        ConversationEntity conv = conversation(BidStatus.ACCEPTED, null);
        seen(moussa, 10);

        presence(awa).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].conversationId").value(conv.getId().toString()))
                .andExpect(jsonPath("$.items[0].online").value(true));
    }

    @Test
    void interlocuteurParti_tempsEcoule_etPasLeSien() throws Exception {
        conversation(BidStatus.ACCEPTED, null);
        seen(moussa, 720);
        seen(awa, 5);

        presence(awa)
                .andExpect(jsonPath("$.items[0].online").value(false))
                .andExpect(jsonPath("$.items[0].lastSeenSecondsAgo",
                        allOf(greaterThanOrEqualTo(720), lessThan(780))));
    }

    @Test
    void connexionMasquee_absente() throws Exception {
        conversation(BidStatus.ACCEPTED, null);
        seen(moussa, 10);
        jdbc.update("UPDATE users SET show_last_seen = FALSE WHERE id = ?", moussa.getId());

        presence(awa).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void masquerLaSienne_nEmpechePasDeVoirLesAutres() throws Exception {
        conversation(BidStatus.ACCEPTED, null);
        seen(moussa, 10);
        jdbc.update("UPDATE users SET show_last_seen = FALSE WHERE id = ?", awa.getId());

        presence(awa).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test
    void aucuneConnexionConnue_absente() throws Exception {
        conversation(BidStatus.ACCEPTED, null);

        presence(awa).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void blocageAvecColisEnCours_absentePourLesDeux_etLeFilResteOuvert() throws Exception {
        ConversationEntity conv = conversation(BidStatus.ACCEPTED, null);
        seen(moussa, 10);
        seen(awa, 10);
        UserBlockEntity block = new UserBlockEntity();
        block.setBlockerId(awa.getId());
        block.setBlockedId(moussa.getId());
        blockRepository.saveAndFlush(block);

        for (UserEntity viewer : List.of(awa, moussa)) {
            presence(viewer).andExpect(jsonPath("$.items.length()").value(0));
            presenceOf(viewer, conv.getId()).andExpect(jsonPath("$.items.length()").value(0));
            mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(viewer))))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void lectureSeule_vide_ouFermee_absente() throws Exception {
        seen(moussa, 10);
        ConversationEntity left = conversation(BidStatus.ACCEPTED, null);
        left.deleteForUser(moussa.getId());
        conversationRepository.saveAndFlush(left);
        ConversationEntity purged = conversation(BidStatus.COMPLETED, null);
        purged.markMessagesPurged(LocalDateTime.now(ZoneOffset.UTC));
        conversationRepository.saveAndFlush(purged);
        ConversationEntity noShow = conversation(BidStatus.CANCELLED, BidEntity.REJECTION_SENDER_NO_SHOW);
        ConversationEntity rejected = conversation(BidStatus.REJECTED, null);

        presence(awa).andExpect(jsonPath("$.items.length()").value(0));
        for (ConversationEntity conv : List.of(left, purged, noShow, rejected)) {
            presenceOf(awa, conv.getId()).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(0));
        }
    }

    @Test
    void questionEtDestinataire_servies() throws Exception {
        seen(moussa, 10);
        AnnouncementEntity trip = persistTrip();
        ConversationEntity inquiry = conversationRepository.saveAndFlush(ConversationEntity.forInquiry(
                awa.getId(), trip.getId(), moussa.getId(), "conv_inq_" + UUID.randomUUID()));
        conversationRepository.markInquiryFirstMessage(inquiry.getId(), LocalDateTime.now(ZoneOffset.UTC));
        BidEntity bid = persistBid(BidStatus.IN_TRANSIT, null);
        ConversationEntity recipient = conversationRepository.saveAndFlush(ConversationEntity.forRecipient(
                bid.getId(), awa.getId(), moussa.getId(), "conv_rcp_" + UUID.randomUUID()));

        presence(awa).andExpect(jsonPath("$.items.length()").value(2));
        presenceOf(awa, inquiry.getId()).andExpect(jsonPath("$.items[0].online").value(true));
        presenceOf(awa, recipient.getId()).andExpect(jsonPath("$.items[0].online").value(true));
    }

    /** Le voyageur ne voit pas encore ce fil : il ignorerait qu'on suit sa présence, sans pouvoir bloquer. */
    @Test
    void questionOuverteSansMessage_absente() throws Exception {
        seen(moussa, 10);
        ConversationEntity inquiry = conversationRepository.saveAndFlush(ConversationEntity.forInquiry(
                awa.getId(), persistTrip().getId(), moussa.getId(), "conv_inq_" + UUID.randomUUID()));

        presence(awa).andExpect(jsonPath("$.items.length()").value(0));
        presenceOf(awa, inquiry.getId()).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void filArchive_absentDeLaListe_maisServiSeul() throws Exception {
        seen(moussa, 10);
        ConversationEntity conv = conversation(BidStatus.ACCEPTED, null);
        conv.archiveForUser(awa.getId());
        conversationRepository.saveAndFlush(conv);

        presence(awa).andExpect(jsonPath("$.items.length()").value(0));
        presenceOf(awa, conv.getId()).andExpect(jsonPath("$.items.length()").value(1));
    }

    @Test
    void filDUnAutre_ouInconnu_listeVideSansErreur() throws Exception {
        seen(moussa, 10);
        ConversationEntity conv = conversation(BidStatus.ACCEPTED, null);
        UserEntity stranger = persistUser("Koffi");

        presenceOf(stranger, conv.getId()).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        presenceOf(stranger, UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void sansSession_refuse() throws Exception {
        mockMvc.perform(get("/conversations/presence")).andExpect(status().is4xxClientError());
    }

    @Test
    void memeNombreDeRequetes_quelQueSoitLeNombreDeFils_etJamaisFirestore() throws Exception {
        conversationWithNewContact();
        int withOne = countQueries(1);
        for (int i = 0; i < 5; i++) {
            conversationWithNewContact();
        }

        assertThat(countQueries(6)).isEqualTo(withOne);
        verifyNoInteractions(firestoreService);
    }

    private int countQueries(int expectedItems) throws Exception {
        return SqlRecorder.record(() ->
                presence(awa).andExpect(jsonPath("$.items.length()").value(expectedItems))).size();
    }

    private void conversationWithNewContact() {
        moussa = persistUser("Moussa");
        seen(moussa, 10);
        conversation(BidStatus.ACCEPTED, null);
    }

    private ResultActions presence(UserEntity viewer) throws Exception {
        return mockMvc.perform(get("/conversations/presence").with(authentication(as(viewer))));
    }

    private ResultActions presenceOf(UserEntity viewer, UUID conversationId) throws Exception {
        return mockMvc.perform(get("/conversations/presence").param("conversationId", conversationId.toString())
                .with(authentication(as(viewer))));
    }

    private void seen(UserEntity user, long secondsAgo) {
        // Par le vrai chemin d'écriture : une date posée en JDBC brut est relue décalée du fuseau du poste.
        userRepository.touchLastSeen(user.getId(), LocalDateTime.now(ZoneOffset.UTC).minusSeconds(secondsAgo));
    }

    /** Fil expéditeur (Awa) et voyageur (Moussa) d'un colis au statut donné. */
    private ConversationEntity conversation(BidStatus status, String rejectionReason) {
        BidEntity bid = persistBid(status, rejectionReason);
        return conversationRepository.saveAndFlush(
                new ConversationEntity(bid.getId(), awa.getId(), moussa.getId(), "conv_" + bid.getId()));
    }

    private static UsernamePasswordAuthenticationToken as(UserEntity user) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    private UserEntity persistUser(String firstName) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-conv-presence-" + UUID.randomUUID());
        u.setFirstName(firstName);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.PENDING);
        u.setRoles(Set.of(Role.SENDER, Role.TRAVELER));
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private AnnouncementEntity persistTrip() {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(moussa.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(7));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Centre");
        a.setDeliveryLat(new BigDecimal("14.693000"));
        a.setDeliveryLng(new BigDecimal("-17.447000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("5.00"));
        a.setStatus(AnnouncementStatus.ACTIVE);
        return announcementRepository.save(a);
    }

    private BidEntity persistBid(BidStatus status, String rejectionReason) {
        BidEntity b = new BidEntity();
        b.setAnnouncementId(persistTrip().getId());
        b.setSenderId(awa.getId());
        b.setWeightKg(new BigDecimal("3.00"));
        b.setStatus(status);
        b.setRejectionReason(rejectionReason);
        b.setRecipientName("Fatou Diop");
        b.setRecipientPhone("+221 77 123 45 67");
        b.setTrackingNumber("DON-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase());
        b.setTrackingToken(UUID.randomUUID().toString());
        b.setConfirmationCode("123456");
        return bidRepository.saveAndFlush(b);
    }
}

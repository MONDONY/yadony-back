package com.yadony.api.messaging;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.calls.StreamClient;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shopping lot 3 (C8) : pendant la négociation d'un achat en ligne ({@code NEGOTIATING} +
 * {@code SHOPPING}), expéditeur et voyageur ont photos, vocaux et appels dans la conversation
 * du bid ; le numéro reste caché. Un bid ordinaire en négociation reste fermé, et la fenêtre
 * se referme quand la négociation se termine. Configuration (propriétés et simulacre) identique à
 * {@code CallControllerIntegrationTest} : même contexte Spring en cache, pas un de plus en CI.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "yadony.calls.enabled=true",
        "yadony.calls.api-key=key",
        "yadony.calls.api-secret=s3cr3t-de-test-assez-long-pour-hs256-0123456789"})
@DisplayName("Discussion d'une commande en ligne pendant la négociation")
class ShoppingNegotiationChatIT {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired ConversationRepository conversationRepository;
    @MockitoBean StreamClient streamClient;

    private UserEntity sender;
    private UserEntity traveler;

    @BeforeEach
    void seed() {
        sender = persistUser("Awa");
        traveler = persistUser("Moussa");
    }

    @Test
    void shoppingNegotiationOpensMediaAndCalls_phoneStaysHidden() throws Exception {
        BidEntity bid = persistBid(BidStatus.NEGOTIATING, ParcelKind.SHOPPING);
        ConversationEntity conv = conversationFor(bid);

        for (UserEntity viewer : List.of(sender, traveler)) {
            mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(viewer))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.mediaAllowed").value(true))
                    .andExpect(jsonPath("$.callAvailable").value(true))
                    .andExpect(jsonPath("$.otherParticipant.phoneAvailable").value(false));
            mockMvc.perform(get("/bids/{id}/contact", bid.getId()).with(authentication(as(viewer))))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void ordinaryNegotiationKeepsMediaAndCallsClosed() throws Exception {
        ConversationEntity conv = conversationFor(persistBid(BidStatus.NEGOTIATING, ParcelKind.STANDARD));

        mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(sender))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mediaAllowed").value(false))
                .andExpect(jsonPath("$.callAvailable").value(false));
    }

    /** Achat en ligne PENDING créé hors négociation (aucun prix d'accord) : fermé jusqu'à ACCEPTED, comme un colis ordinaire. */
    @Test
    void pendingShoppingStaysClosed() throws Exception {
        ConversationEntity conv = conversationFor(persistBid(BidStatus.PENDING, ParcelKind.SHOPPING));

        mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(traveler))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.mediaAllowed").value(false))
                .andExpect(jsonPath("$.callAvailable").value(false));
    }

    /**
     * Après l'accord (prix figé, AWAITING_PAYMENT carte ou mobile money, PENDING transitoire) : photos, vocaux et appels
     * restent ouverts jusqu'à ACCEPTED, numéro toujours caché ; un colis ordinaire dans le même état reste fermé.
     */
    @Test
    void shoppingAgreementAwaitingPaymentStaysOpen_ordinaryClosed() throws Exception {
        for (BidStatus status : List.of(BidStatus.AWAITING_PAYMENT, BidStatus.PENDING)) {
            BidEntity shopping = agreed(persistBid(status, ParcelKind.SHOPPING));
            ConversationEntity conv = conversationFor(shopping);
            for (UserEntity viewer : List.of(sender, traveler)) {
                mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(viewer))))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.mediaAllowed").value(true))
                        .andExpect(jsonPath("$.callAvailable").value(true))
                        .andExpect(jsonPath("$.otherParticipant.phoneAvailable").value(false));
                mockMvc.perform(get("/bids/{id}/contact", shopping.getId()).with(authentication(as(viewer))))
                        .andExpect(status().isForbidden());
            }

            ConversationEntity ordinary = conversationFor(agreed(persistBid(status, ParcelKind.STANDARD)));
            mockMvc.perform(get("/conversations/{id}", ordinary.getId()).with(authentication(as(sender))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.mediaAllowed").value(false))
                    .andExpect(jsonPath("$.callAvailable").value(false));
        }
    }

    private BidEntity agreed(BidEntity bid) {
        bid.setNegotiatedGrossEur(new BigDecimal("45.00"));
        bid.setNegotiatedNetEur(new BigDecimal("40.00"));
        return bidRepository.saveAndFlush(bid);
    }

    @Test
    void conversationListUsesParcelKind() throws Exception {
        BidEntity shopping = persistBid(BidStatus.NEGOTIATING, ParcelKind.SHOPPING);
        ConversationEntity shoppingConv = conversationFor(shopping);
        ConversationEntity ordinaryConv = conversationFor(persistBid(BidStatus.NEGOTIATING, ParcelKind.STANDARD));

        mockMvc.perform(get("/conversations").with(authentication(as(sender))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[?(@.id == '%s')].mediaAllowed", shoppingConv.getId()).value(hasItem(true)))
                .andExpect(jsonPath("$.content[?(@.id == '%s')].callAvailable", shoppingConv.getId()).value(hasItem(true)))
                .andExpect(jsonPath("$.content[?(@.id == '%s')].mediaAllowed", ordinaryConv.getId()).value(hasItem(false)))
                .andExpect(jsonPath("$.content[?(@.id == '%s')].callAvailable", ordinaryConv.getId()).value(hasItem(false)));
    }

    @Test
    void expiredOrRejectedShoppingCloses() throws Exception {
        BidEntity bid = persistBid(BidStatus.NEGOTIATING, ParcelKind.SHOPPING);
        ConversationEntity conv = conversationFor(bid);

        for (BidStatus end : List.of(BidStatus.NEGOTIATION_CLOSED, BidStatus.EXPIRED, BidStatus.REJECTED)) {
            BidEntity reloaded = bidRepository.findById(bid.getId()).orElseThrow();
            reloaded.setStatus(end);
            bidRepository.saveAndFlush(reloaded);

            mockMvc.perform(get("/conversations").with(authentication(as(sender))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.content[*].mediaAllowed").value(not(hasItem(true))))
                    .andExpect(jsonPath("$.content[*].callAvailable").value(not(hasItem(true))));
            mockMvc.perform(get("/conversations/{id}", conv.getId()).with(authentication(as(traveler))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.mediaAllowed").value(false))
                    .andExpect(jsonPath("$.callAvailable").value(false));
        }
    }

    private ConversationEntity conversationFor(BidEntity bid) {
        return conversationRepository.saveAndFlush(
                new ConversationEntity(bid.getId(), sender.getId(), traveler.getId(), "conv_shop_" + bid.getId()));
    }

    private static UsernamePasswordAuthenticationToken as(UserEntity user) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER")));
    }

    private UserEntity persistUser(String firstName) {
        UserEntity u = new UserEntity();
        u.setFirebaseUid("uid-shopchat-" + UUID.randomUUID());
        u.setFirstName(firstName);
        u.setLastName("Test");
        u.setStatus(UserStatus.ACTIVE);
        u.setKycStatus(KycStatus.VERIFIED);
        Set<Role> roles = new HashSet<>();
        roles.add(Role.SENDER);
        roles.add(Role.TRAVELER);
        u.setRoles(roles);
        u.setTotalTrips(0);
        return userRepository.save(u);
    }

    private BidEntity persistBid(BidStatus status, ParcelKind kind) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(traveler.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().plusDays(20));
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
        a = announcementRepository.save(a);

        BidEntity b = new BidEntity();
        b.setAnnouncementId(a.getId());
        b.setSenderId(sender.getId());
        b.setWeightKg(new BigDecimal("3.00"));
        b.setStatus(status);
        b.setParcelKind(kind);
        b.setRecipientName("Fatou Diop");
        b.setRecipientPhone("+221 77 123 45 67");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        b.setTrackingNumber("DON-" + suffix);
        b.setTrackingToken(UUID.randomUUID().toString());
        b.setConfirmationCode("123456");
        return bidRepository.saveAndFlush(b);
    }
}

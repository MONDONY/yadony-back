package com.yadony.api.auth;

import com.yadony.api.auth.dto.ProfilePublicResponse;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.ratings.RatingService;
import com.yadony.api.ratings.dto.RatingItemResponse;
import com.yadony.api.ratings.dto.UserRatingsSummaryResponse;
import com.yadony.api.settings.UserBusinessPrefsEntity;
import com.yadony.api.settings.UserBusinessPrefsRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ProfilePublicService — tests unitaires")
class ProfilePublicServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private RatingService ratingService;
    @Mock private UserBusinessPrefsRepository userBusinessPrefsRepository;
    @Mock private StorageService storageService;
    @Mock private BlockVisibility blockVisibility;
    @Mock private FirebaseContactService firebaseContact;

    private ProfilePublicService profilePublicService;

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID VIEWER_ID = UUID.randomUUID();

    private UserEntity user;

    @AfterEach
    void clearRequest() {
        TestMessages.clearRequest();
    }

    @BeforeEach
    void setUp() throws Exception {
        profilePublicService = new ProfilePublicService(userRepository, ratingService,
                userBusinessPrefsRepository, storageService, blockVisibility, TestMessages.resolver(),
                firebaseContact, new DeclaredPhoneResolver(new DeclaredPhoneHasher("")));
        org.mockito.Mockito.lenient().when(firebaseContact.getContact(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new FirebaseContactService.Contact(null, null));
        user = new UserEntity();
        setId(user, USER_ID);
        setField(user, "username", "user1785153600");
        setField(user, "firstName", "Moussa");
        setField(user, "lastName", "Diallo");
        setField(user, "kycStatus", KycStatus.VERIFIED);
        setField(user, "isProAccount", false);
        setField(user, "kiloPro", false);
        setField(user, "totalTrips", 7);
        setField(user, "totalShipments", 5);
        setField(user, "createdAt", LocalDateTime.of(2025, 3, 15, 10, 0));
        // Default: no business prefs row → contactMode and responseDelayHours are null
        // lenient: the "user not found" test never reaches this call
        org.mockito.Mockito.lenient()
                .when(userBusinessPrefsRepository.findById(USER_ID))
                .thenReturn(Optional.empty());
        // Pass-through: return the stored value as-is so assertions on avatarUrl still work
        org.mockito.Mockito.lenient()
                .when(storageService.avatarUrl(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.lenient()
                .when(storageService.avatarUrl(null))
                .thenReturn(null);
    }

    private UserRatingsSummaryResponse stubRatingSummary() {
        return new UserRatingsSummaryResponse(
                new BigDecimal("4.80"), 10,
                Map.of(1, 0L, 2, 0L, 3, 0L, 4, 2L, 5, 8L),
                List.of(new RatingItemResponse(UUID.randomUUID(), 5, "Top", LocalDateTime.now(), false, null, null, null, null)),
                0, 1);
    }

    @Test
    @DisplayName("utilisateur introuvable → 404 NOT_FOUND")
    void getProfilePublic_userNotFound_throws404() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> profilePublicService.getProfilePublic(USER_ID, VIEWER_ID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getErrorCode()).isEqualTo("user-not-found");
                });
    }

    @Test
    @DisplayName("profil masqué par un blocage → 404, sans même lire le profil")
    void getProfilePublic_hiddenByBlock_throws404() {
        doThrow(new YadonyBusinessException(
                HttpStatus.NOT_FOUND, "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(VIEWER_ID, USER_ID);

        assertThatThrownBy(() -> profilePublicService.getProfilePublic(USER_ID, VIEWER_ID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    YadonyBusinessException ex = (YadonyBusinessException) e;
                    // 404 et non 403 : un 403 rendrait le blocage détectable.
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(ex.getErrorCode()).isEqualTo("not-found");
                });

        // Le masquage coupe avant toute lecture : rien du profil n'est chargé.
        verifyNoInteractions(userRepository, ratingService);
    }

    // FLUTTER-4H : vérifications en booléens, pays seulement sur consentement.
    @Test
    @DisplayName("profil public → vérifications téléphone/e-mail, jamais le numéro ni l'e-mail")
    void getProfilePublic_exposesVerificationFlagsOnly() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        setFieldQuiet(user, "firebaseUid", "uid-1");
        when(firebaseContact.getContact("uid-1"))
                .thenReturn(new FirebaseContactService.Contact("+33600000000", "a@b.fr"));

        var response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.phoneVerified()).isTrue();
        assertThat(response.emailVerified()).isTrue();
        assertThat(response.toString()).doesNotContain("+33600000000").doesNotContain("a@b.fr");
    }

    @Test
    @DisplayName("pays de résidence : null sans consentement, code ISO2 avec")
    void getProfilePublic_residenceCountryOnlyWhenShown() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        user.setCountry("FR");

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).residenceCountry()).isNull();

        user.setShowResidenceCountry(true);
        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).residenceCountry()).isEqualTo("FR");
    }

    @Test
    @DisplayName("profil public : trajets réalisés comptés à part des envois")
    void getProfilePublic_exposesCompletedTripsApartFromShipments() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());

        var response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.completedTripsCount()).isEqualTo(7);
        assertThat(response.completedBidsCount()).isEqualTo(12);
        assertThat(response.withStores(List.of()).completedTripsCount()).isEqualTo(7);
    }

    @Test
    @DisplayName("profil public : gpPro suit le compte, kiloPro figé à false")
    void getProfilePublic_exposesGpProAndFreezesKiloPro() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        user.setGpPro(true);
        user.setKiloPro(true);

        var response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.gpPro()).isTrue();
        assertThat(response.isKiloPro()).isFalse();
    }

    @Test
    @DisplayName("profil voyageur public : gpPro suit le compte, kiloPro figé à false")
    void getPublicTravelerProfile_exposesGpProAndFreezesKiloPro() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        user.setGpPro(true);
        user.setKiloPro(true);

        var response = profilePublicService.getPublicTravelerProfile(USER_ID, VIEWER_ID);

        assertThat(response.gpPro()).isTrue();
        assertThat(response.isKiloPro()).isFalse();
    }

    private void proStatus() {
        user.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL);
        user.setBusinessName("Acme Express");
        user.setBusinessRegistrationNumber("SIREN 123 456 789");
        user.setBusinessCountry("FR");
    }

    @Test
    @DisplayName("profil public (connecté) d'un professionnel : statut, raison sociale, numéro et pays")
    void getProfilePublic_professional_exposesBusinessFields() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        proStatus();

        var response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.travelerStatus()).isEqualTo("PROFESSIONAL");
        assertThat(response.businessName()).isEqualTo("Acme Express");
        assertThat(response.businessRegistrationNumber()).isEqualTo("SIREN 123 456 789");
        assertThat(response.businessCountry()).isEqualTo("FR");
    }

    @Test
    @DisplayName("profil public d'un particulier : INDIVIDUAL sans donnée d'entreprise ; non déclaré : tout null")
    void getProfilePublic_individualAndUndeclared() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());

        var undeclared = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);
        assertThat(undeclared.travelerStatus()).isNull();
        assertThat(undeclared.businessName()).isNull();
        assertThat(undeclared.businessRegistrationNumber()).isNull();
        assertThat(undeclared.businessCountry()).isNull();

        user.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.INDIVIDUAL);
        var individual = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);
        assertThat(individual.travelerStatus()).isEqualTo("INDIVIDUAL");
        assertThat(individual.businessName()).isNull();
        assertThat(individual.businessRegistrationNumber()).isNull();
        assertThat(individual.businessCountry()).isNull();
    }

    @Test
    @DisplayName("page publique anonyme : statut et raison sociale, jamais le numéro ni le pays")
    void getPublicTravelerProfile_professional_neverExposesRegistrationNumber() throws Exception {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(null)))
                .thenReturn(stubRatingSummary());
        proStatus();

        var response = profilePublicService.getPublicTravelerProfile(USER_ID, null);

        assertThat(response.travelerStatus()).isEqualTo("PROFESSIONAL");
        assertThat(response.businessName()).isEqualTo("Acme Express");
        // Le type n'a même pas de champ pour le numéro, et le JSON réel n'en contient aucune trace.
        assertThat(java.util.Arrays.stream(response.getClass().getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName))
                .noneMatch(n -> n.toLowerCase().contains("registration"));
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(response);
        assertThat(json).doesNotContain("SIREN").doesNotContain("123 456 789").doesNotContain("registration");
    }

    @Test
    @DisplayName("page publique anonyme d'un particulier : INDIVIDUAL sans raison sociale ; non déclaré : null")
    void getPublicTravelerProfile_individualAndUndeclared() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(null)))
                .thenReturn(stubRatingSummary());

        var undeclared = profilePublicService.getPublicTravelerProfile(USER_ID, null);
        assertThat(undeclared.travelerStatus()).isNull();
        assertThat(undeclared.businessName()).isNull();

        user.setTravelerStatus(com.yadony.api.travelerstatus.TravelerStatus.INDIVIDUAL);
        var individual = profilePublicService.getPublicTravelerProfile(USER_ID, null);
        assertThat(individual.travelerStatus()).isEqualTo("INDIVIDUAL");
        assertThat(individual.businessName()).isNull();
    }

    private static UserRepository.DecisionDelayStats delay(Double median, Long decisions) {
        return new UserRepository.DecisionDelayStats() {
            @Override public Double getMedianMinutes() { return median; }
            @Override public Long getDecisions() { return decisions; }
        };
    }

    @Test
    @DisplayName("temps de réponse mesuré : médiane arrondie à la minute supérieure")
    void getProfilePublic_measuredResponseTime() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        when(userRepository.travelerDecisionDelay(eq(USER_ID), org.mockito.ArgumentMatchers.any()))
                .thenReturn(delay(42.2, 5L));

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).measuredResponseMinutes())
                .isEqualTo(43);
    }

    @Test
    @DisplayName("temps de réponse : rien sous 3 décisions, ni si le calcul échoue")
    void getProfilePublic_measuredResponseTime_needsThreeDecisions() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        when(userRepository.travelerDecisionDelay(eq(USER_ID), org.mockito.ArgumentMatchers.any()))
                .thenReturn(delay(10.0, 2L))
                .thenThrow(new IllegalStateException("percentile_cont indisponible"));

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).measuredResponseMinutes()).isNull();
        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).measuredResponseMinutes()).isNull();
    }

    @Test
    @DisplayName("dernière connexion : au jour près, masquée si l'utilisateur le choisit")
    void getProfilePublic_lastSeenDaysAgo() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).lastSeenDaysAgo())
                .as("jamais vu").isNull();

        setFieldQuiet(user, "lastSeenAt", java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(3));
        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).lastSeenDaysAgo()).isEqualTo(3);

        user.setShowLastSeen(false);
        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).lastSeenDaysAgo()).isNull();
    }

    /** Colis en cours : le profil reste ouvert, mais « Actif aujourd'hui » trahirait un blocage que la messagerie tait. */
    @Test
    @DisplayName("dernière connexion : tue en cas de blocage, même quand un colis en cours garde le profil visible")
    void getProfilePublic_lastSeenDaysAgo_blocked() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        setFieldQuiet(user, "lastSeenAt", java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        when(blockVisibility.blockedRelationIdsFor(VIEWER_ID)).thenReturn(Set.of(USER_ID));

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).lastSeenDaysAgo()).isNull();
    }

    @Test
    @DisplayName("fiabilité expéditeur : le compteur d'incidents n'est plus servi, mais reste compté sur l'utilisateur")
    void getProfilePublic_senderIncidentCount_notExposed() throws Exception {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID)))
                .thenReturn(stubRatingSummary());
        user.setSenderCancellationCount(2);
        user.setSenderHandoverIncidentCount(1);

        var profile = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        // Signal interne conservé (classement), jamais sérialisé vers les clients.
        assertThat((user.getSenderCancellationCount() + user.getSenderHandoverIncidentCount())).isEqualTo(3);
        var json = com.fasterxml.jackson.databind.json.JsonMapper.builder().findAndAddModules().build().valueToTree(profile);
        assertThat(json.has("senderIncidentCount")).isFalse();
    }

    private static void setFieldQuiet(Object target, String name, Object value) {
        try {
            var f = UserEntity.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("profil partageable masqué par un blocage → 404")
    void getPublicTravelerProfile_hiddenByBlock_throws404() {
        doThrow(new YadonyBusinessException(
                HttpStatus.NOT_FOUND, "not-found", "Not Found", "Ressource introuvable"))
                .when(blockVisibility).assertVisible(VIEWER_ID, USER_ID);

        assertThatThrownBy(() -> profilePublicService.getPublicTravelerProfile(USER_ID, VIEWER_ID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus())
                        .isEqualTo(HttpStatus.NOT_FOUND));

        verifyNoInteractions(userRepository, ratingService);
    }

    @Test
    @DisplayName("profil partageable, viewer anonyme → aucun masquage, profil rendu")
    void getPublicTravelerProfile_anonymousViewer_returnsProfile() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), isNull()))
                .thenReturn(stubRatingSummary());

        var response = profilePublicService.getPublicTravelerProfile(USER_ID, null);

        assertThat(response.displayName()).isEqualTo("Moussa D.");
        assertThat(response.ratingCount()).isEqualTo(10);
    }

    @Test
    @DisplayName("utilisateur trouvé → retourne profil public complet")
    void getProfilePublic_validUser_returnsFullProfile() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.userId()).isEqualTo(USER_ID.toString());
        assertThat(response.displayName()).isEqualTo("Moussa D.");
        assertThat(response.avatarUrl()).isNull();
        assertThat(response.kycVerified()).isTrue();
        assertThat(response.completedBidsCount()).isEqualTo(12); // 7 trips + 5 shipments
        assertThat(response.averageRating()).isEqualByComparingTo(new BigDecimal("4.80"));
        assertThat(response.ratingCount()).isEqualTo(10);
        assertThat(response.memberSince()).isEqualTo("Membre depuis mars 2025");
        assertThat(response.badges()).isEmpty();
    }

    @Test
    @DisplayName("memberSince — requête anglaise avec une date connue")
    void getProfilePublic_englishRequest_knownDate_returnsEnglishMemberSince() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());
        TestMessages.requestWithAcceptLanguage("en");

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.memberSince()).isEqualTo("Member since March 2025");
    }

    @Test
    @DisplayName("memberSince — requête anglaise sans date de création")
    void getProfilePublic_englishRequest_noDate_returnsRecentlyJoined() throws Exception {
        setField(user, "createdAt", null);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());
        TestMessages.requestWithAcceptLanguage("en");

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.memberSince()).isEqualTo("Recently joined");
    }

    @Test
    @DisplayName("getPublicTravelerProfile → profil minimal, sans préférences de contact")
    void getPublicTravelerProfile_returnsMinimalProfile() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        var response = profilePublicService.getPublicTravelerProfile(USER_ID, VIEWER_ID);

        assertThat(response.displayName()).isEqualTo("Moussa D.");
        assertThat(response.kycVerified()).isTrue();
        assertThat(response.completedBidsCount()).isEqualTo(12);
        assertThat(response.averageRating()).isEqualByComparingTo(new BigDecimal("4.80"));
        assertThat(response.ratingCount()).isEqualTo(10);
        assertThat(response.memberSince()).isEqualTo("Membre depuis mars 2025");

        var fields = java.util.Arrays.stream(
                com.yadony.api.auth.dto.PublicTravelerProfileResponse.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toList();
        assertThat(fields).doesNotContain("contactMode", "responseDelayHours", "phoneNumber");
    }

    @Test
    @DisplayName("getPublicTravelerProfile → 404 si utilisateur introuvable")
    void getPublicTravelerProfile_userNotFound_throws404() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> profilePublicService.getPublicTravelerProfile(USER_ID, VIEWER_ID))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    @DisplayName("kycStatus != VERIFIED → kycVerified false")
    void getProfilePublic_kycNotVerified_kycVerifiedFalse() throws Exception {
        setField(user, "kycStatus", KycStatus.PENDING);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.kycVerified()).isFalse();
    }

    @Test
    @DisplayName("displayName — prénom seul si pas de nom de famille")
    void getProfilePublic_noLastName_displayNameIsFirstNameOnly() throws Exception {
        setField(user, "lastName", null);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.displayName()).isEqualTo("Moussa");
    }

    @Test
    @DisplayName("displayName — 'Utilisateur' si ni prénom ni nom")
    void getProfilePublic_noName_displayNameIsGeneric() throws Exception {
        setField(user, "firstName", null);
        setField(user, "lastName", null);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        // Le repli n'est plus « Utilisateur » mais le username du compte : deux profils sans
        // prénom restaient sinon indiscernables l'un de l'autre.
        assertThat(response.displayName()).isEqualTo("user1785153600");
    }

    @Test
    @DisplayName("response ne contient jamais phoneNumber")
    void getProfilePublic_neverContainsPhoneNumber() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        // ProfilePublicResponse record fields must not include phone
        assertThat(response).isNotNull();
        // Verify by introspection that no field named "phone" or "phoneNumber" exists in the record
        var fields = java.util.Arrays.stream(ProfilePublicResponse.class.getRecordComponents())
                .map(rc -> rc.getName())
                .toList();
        assertThat(fields).doesNotContain("phone", "phoneNumber");
    }

    @Test
    @DisplayName("pas de prefs → contactMode et responseDelayHours sont null")
    void getProfilePublic_noPrefs_contactModeAndDelayAreNull() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());
        // userBusinessPrefsRepository already stubbed to return empty in setUp()

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.contactMode()).isNull();
        assertThat(response.responseDelayHours()).isNull();
    }

    @Test
    @DisplayName("prefs présentes → contactMode et responseDelayHours exposés")
    void getProfilePublic_withPrefs_exposesBothFields() throws Exception {
        UserBusinessPrefsEntity prefs = new UserBusinessPrefsEntity();
        setField(prefs, "userId", USER_ID);
        setField(prefs, "contactMode", "WHATSAPP");
        setField(prefs, "responseDelayHours", 24);

        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(eq(USER_ID), eq(0), eq(3), eq(VIEWER_ID))).thenReturn(stubRatingSummary());
        when(userBusinessPrefsRepository.findById(USER_ID)).thenReturn(Optional.of(prefs));

        ProfilePublicResponse response = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(response.contactMode()).isEqualTo("WHATSAPP");
        assertThat(response.responseDelayHours()).isEqualTo(24);
    }

    @Test
    @DisplayName("profil public expose bio, avatar, langues et mode de transport")
    void getProfilePublic_includesBioLanguagesTransportAvatar() throws Exception {
        UserEntity u = new UserEntity();
        setId(u, USER_ID);
        setField(u, "firstName", "Moussa");
        setField(u, "lastName", "Diallo");
        setField(u, "kycStatus", KycStatus.VERIFIED);
        setField(u, "isProAccount", false);
        setField(u, "kiloPro", false);
        setField(u, "totalTrips", 0);
        setField(u, "totalShipments", 0);
        setField(u, "createdAt", LocalDateTime.of(2025, 3, 15, 10, 0));
        u.setBio("Hello");
        u.setAvatarUrl("https://cdn/a.jpg");
        u.setLanguages(Set.of("FR"));

        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(u));
        when(ratingService.getUserRatings(USER_ID, 0, 3, VIEWER_ID))
                .thenReturn(new UserRatingsSummaryResponse(
                        BigDecimal.ZERO, 0, Map.of(), List.of(), 0, 0));
        when(userBusinessPrefsRepository.findById(USER_ID)).thenReturn(Optional.empty());

        ProfilePublicResponse r = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);

        assertThat(r.bio()).isEqualTo("Hello");
        assertThat(r.avatarUrl()).isEqualTo("https://cdn/a.jpg");
        assertThat(r.languages()).containsExactly("FR");
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private static void setId(Object obj, UUID id) throws Exception {
        Field f = obj.getClass().getSuperclass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(obj, id);
    }

    private static void setField(Object obj, String name, Object value) throws Exception {
        Field f;
        try {
            f = obj.getClass().getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            f = obj.getClass().getSuperclass().getDeclaredField(name);
        }
        f.setAccessible(true);
        f.set(obj, value);
    }

    @Test
    @DisplayName("phrase d'accroche : seulement pour un GP Pro")
    void getProfilePublic_taglineOnlyForAGpPro() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        when(ratingService.getUserRatings(USER_ID, 0, 3, VIEWER_ID)).thenReturn(stubRatingSummary());
        user.setTagline("Paris Dakar chaque semaine");

        assertThat(profilePublicService.getProfilePublic(USER_ID, VIEWER_ID).tagline()).isNull();

        user.setGpPro(true);
        ProfilePublicResponse gpPro = profilePublicService.getProfilePublic(USER_ID, VIEWER_ID);
        assertThat(gpPro.tagline()).isEqualTo("Paris Dakar chaque semaine");
        // L'affiche est posée par le contrôleur (PublicPosterPort), jamais par le service.
        assertThat(gpPro.posterUrl()).isNull();
        assertThat(gpPro.posterFocalY()).isNull();
    }
}

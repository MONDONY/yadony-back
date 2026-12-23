package com.yadony.api.export;

import com.yadony.api.addressbook.delivery.DeliveryAddressEntity;
import com.yadony.api.addressbook.delivery.DeliveryAddressRepository;
import com.yadony.api.addressbook.pickup.PickupAddressEntity;
import com.yadony.api.addressbook.pickup.PickupAddressRepository;
import com.yadony.api.addressbook.recipient.RecipientEntity;
import com.yadony.api.addressbook.recipient.RecipientRepository;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.export.dto.UserDataExportDto;
import com.yadony.api.favorites.FavoriteEntity;
import com.yadony.api.favorites.FavoriteRepository;
import com.yadony.api.favorites.FavoriteTargetType;
import com.yadony.api.kyc.KycRepository;
import com.yadony.api.kyc.KycVerificationEntity;
import com.yadony.api.kyc.KycVerificationStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("UserDataExportService")
class UserDataExportServiceTest {

    @Mock private RecipientRepository recipientRepository;
    @Mock private PickupAddressRepository pickupAddressRepository;
    @Mock private DeliveryAddressRepository deliveryAddressRepository;
    @Mock private FavoriteRepository favoriteRepository;
    @Mock private com.yadony.api.likes.TripLikeRepository tripLikeRepository;
    @Mock private KycRepository kycRepository;
    @Mock private com.yadony.api.auth.FirebaseContactService firebaseContact;
    @Mock private com.yadony.api.alerts.SearchInterestRepository searchInterestRepository;

    @Mock private com.yadony.api.common.rewards.WheelPersonalDataSource wheelData;

    private UserDataExportService service() {
        // L'export RGPD lit les coordonnées dans Firebase, elles ne sont plus en base
        org.mockito.Mockito.lenient()
                .when(firebaseContact.getContact(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new com.yadony.api.auth.FirebaseContactService.Contact(
                        "+221771234567", "aissatou@example.com"));
        return new UserDataExportService(
                recipientRepository, pickupAddressRepository, deliveryAddressRepository,
                favoriteRepository, kycRepository, firebaseContact, searchInterestRepository,
                tripLikeRepository, wheelData);
    }

    private static void setId(Object entity, UUID id) {
        try {
            Class<?> c = entity.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField("id");
                    f.setAccessible(true);
                    f.set(entity, id);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private UserEntity makeUser(UUID id) {
        UserEntity u = new UserEntity();
        setId(u, id);
        u.setFirstName("Aïssatou");
        u.setLastName("Ba");
        u.setFirebaseUid("uid-aissatou");
        u.setCity("Dakar");
        u.setCountry("SN");
        u.setResidenceStreet("10 avenue Bourguiba");
        u.setResidenceLine2("Villa 3");
        u.setResidencePostalCode("11000");
        u.setRoles(new HashSet<>(List.of(Role.SENDER)));
        return u;
    }

    @Test
    @DisplayName("agrège profil, KYC, destinataires, adresses et favoris de l'utilisateur")
    void aggregatesAllCategories() {
        UUID userId = UUID.randomUUID();
        UserEntity user = makeUser(userId);

        RecipientEntity recipient = new RecipientEntity();
        recipient.setUserId(userId);
        recipient.setFullName("Maman");
        recipient.setPhoneE164("+221771111111");
        recipient.setCity("Dakar");
        recipient.setCountry("SN");
        when(recipientRepository.findByUserIdOrderByUpdatedAtDesc(userId)).thenReturn(List.of(recipient));

        PickupAddressEntity pickup = new PickupAddressEntity();
        pickup.setUserId(userId);
        pickup.setLabel("Domicile");
        pickup.setStreet("1 rue de Paris");
        pickup.setCity("Paris");
        pickup.setCountry("FR");
        when(pickupAddressRepository.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(userId))
                .thenReturn(List.of(pickup));

        DeliveryAddressEntity delivery = new DeliveryAddressEntity();
        delivery.setUserId(userId);
        delivery.setLabel("Bureau");
        delivery.setStreet("2 avenue Cheikh Anta Diop");
        delivery.setCity("Dakar");
        delivery.setCountry("SN");
        when(deliveryAddressRepository.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(userId))
                .thenReturn(List.of(delivery));

        FavoriteEntity favorite = new FavoriteEntity(userId, FavoriteTargetType.TRIP, UUID.randomUUID());
        when(favoriteRepository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(favorite));

        KycVerificationEntity kyc = new KycVerificationEntity();
        kyc.setStatus(KycVerificationStatus.VERIFIED);
        when(kycRepository.findByUserId(userId)).thenReturn(Optional.of(kyc));

        com.yadony.api.alerts.SearchInterestEntity search = new com.yadony.api.alerts.SearchInterestEntity();
        search.setUserId(userId);
        search.setDepartureCity("Paris");
        search.setArrivalCity("Abidjan");
        search.setLastSearchedAt(java.time.LocalDateTime.of(2026, 11, 5, 10, 0));
        when(searchInterestRepository.findAllByUserIdOrderByLastSearchedAtDesc(userId)).thenReturn(List.of(search));

        var wheel = new com.yadony.api.common.rewards.WheelPersonalData(null, null, List.of(), List.of(), List.of(),
                List.of(), List.of(), 1, null);
        when(wheelData.export(userId)).thenReturn(wheel);

        UserDataExportDto export = service().export(user);

        assertThat(export.rewardWheel()).isSameAs(wheel);

        assertThat(export.profile().id()).isEqualTo(userId);
        assertThat(export.profile().firstName()).isEqualTo("Aïssatou");
        assertThat(export.profile().roles()).containsExactly("SENDER");
        assertThat(export.profile().residenceStreet()).isEqualTo("10 avenue Bourguiba");
        assertThat(export.profile().residenceLine2()).isEqualTo("Villa 3");
        assertThat(export.profile().residencePostalCode()).isEqualTo("11000");
        assertThat(export.kyc().status()).isEqualTo("VERIFIED");
        assertThat(export.recipients()).hasSize(1);
        assertThat(export.recipients().get(0).fullName()).isEqualTo("Maman");
        assertThat(export.pickupAddresses()).hasSize(1);
        assertThat(export.pickupAddresses().get(0).label()).isEqualTo("Domicile");
        assertThat(export.deliveryAddresses()).hasSize(1);
        assertThat(export.deliveryAddresses().get(0).label()).isEqualTo("Bureau");
        assertThat(export.favorites()).hasSize(1);
        assertThat(export.favorites().get(0).targetType()).isEqualTo("TRIP");
        assertThat(export.searchInterests()).singleElement().satisfies(si -> {
            assertThat(si.departureCity()).isEqualTo("Paris");
            assertThat(si.arrivalCity()).isEqualTo("Abidjan");
            assertThat(si.lastSearchedAt()).isEqualTo(java.time.LocalDateTime.of(2026, 11, 5, 10, 0));
        });
        assertThat(export.generatedAt()).isNotNull();
    }

    @Test
    @DisplayName("kyc est null quand l'utilisateur n'a pas de vérification KYC")
    void kycNullWhenNoVerification() {
        UUID userId = UUID.randomUUID();
        UserEntity user = makeUser(userId);
        when(recipientRepository.findByUserIdOrderByUpdatedAtDesc(userId)).thenReturn(List.of());
        when(pickupAddressRepository.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(userId)).thenReturn(List.of());
        when(deliveryAddressRepository.findByUserIdOrderByIsDefaultDescUpdatedAtDesc(userId)).thenReturn(List.of());
        when(favoriteRepository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of());
        when(kycRepository.findByUserId(userId)).thenReturn(Optional.empty());

        UserDataExportDto export = service().export(user);

        assertThat(export.kyc()).isNull();
        assertThat(export.recipients()).isEmpty();
        assertThat(export.searchInterests()).isEmpty();
    }

    @Test
    @DisplayName("export_kyc_porteRelancesEtDesinscription")
    void export_kyc_porteRelancesEtDesinscription() {
        UUID userId = UUID.randomUUID();
        UserEntity user = makeUser(userId);
        user.setKycReminderCount(2);
        java.time.Instant desinscrit = java.time.Instant.parse("2026-11-09T08:30:00Z");
        user.setKycRemindersOptedOutAt(desinscrit);
        KycVerificationEntity kyc = new KycVerificationEntity();
        kyc.setStatus(KycVerificationStatus.REJECTED);
        kyc.setRejectionReason("DOCUMENT_EXPIRED");
        when(kycRepository.findByUserId(userId)).thenReturn(Optional.of(kyc));

        UserDataExportDto export = service().export(user);

        assertThat(export.kyc().status()).isEqualTo("REJECTED");
        assertThat(export.kyc().rejectionReason()).isEqualTo("DOCUMENT_EXPIRED");
        assertThat(export.kyc().verificationRemindersSent()).isEqualTo(2);
        assertThat(export.kyc().verificationRemindersOptedOutAt()).isEqualTo(desinscrit);
    }

    @Test
    @DisplayName("exporte les j'aime de l'utilisateur, du plus récent au plus ancien")
    void export_includesOwnTripLikes() {
        UUID userId = UUID.randomUUID();
        UserEntity user = makeUser(userId);
        UUID recentTrip = UUID.randomUUID();
        UUID oldTrip = UUID.randomUUID();
        var recent = new com.yadony.api.likes.TripLikeEntity(userId, recentTrip);
        var old = new com.yadony.api.likes.TripLikeEntity(userId, oldTrip);
        java.time.LocalDateTime t1 = java.time.LocalDateTime.of(2026, 11, 20, 9, 0);
        java.time.LocalDateTime t0 = java.time.LocalDateTime.of(2026, 11, 1, 9, 0);
        setField(recent, "createdAt", t1);
        setField(old, "createdAt", t0);
        when(tripLikeRepository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(recent, old));

        UserDataExportDto export = service().export(user);

        assertThat(export.tripLikes()).extracting(UserDataExportDto.TripLikeExport::tripId)
                .containsExactly(recentTrip, oldTrip);
        assertThat(export.tripLikes().get(0).createdAt()).isEqualTo(t1);
        assertThat(export.tripLikes().get(1).createdAt()).isEqualTo(t0);
    }

    @Test
    @DisplayName("sans j'aime, la liste est vide")
    void export_noTripLikes_emptyList() {
        UUID userId = UUID.randomUUID();
        when(tripLikeRepository.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of());

        assertThat(service().export(makeUser(userId)).tripLikes()).isEmpty();
    }

    @Test
    @DisplayName("ne lit que les j'aime de l'utilisateur exporté")
    void export_readsOnlyOwnLikes() {
        UUID userId = UUID.randomUUID();
        service().export(makeUser(userId));

        org.mockito.Mockito.verify(tripLikeRepository).findByUserIdOrderByCreatedAtDesc(userId);
        org.mockito.Mockito.verifyNoMoreInteractions(tripLikeRepository);
    }

    @Test
    @DisplayName("exporte le numéro déclaré sans SMS (claim Firebase), son niveau et sa date de validation")
    void export_includesDeclaredPhoneLevelAndValidationDate() {
        UUID userId = UUID.randomUUID();
        UserEntity user = makeUser(userId);
        java.time.LocalDateTime validatedAt = java.time.LocalDateTime.of(2026, 11, 21, 15, 30);
        user.setDeclaredPhoneHash("empreinte");
        user.setDeclaredPhoneLevel(com.yadony.api.auth.DeclaredPhoneLevel.YADONY_VERIFIED);
        user.setDeclaredPhoneVerifiedAt(validatedAt);
        user.setDeclaredPhoneVerifiedBy(UUID.randomUUID());
        when(firebaseContact.getContact("uid-aissatou")).thenReturn(
                new com.yadony.api.auth.FirebaseContactService.Contact(null, "aissatou@example.com", "+224621234567"));

        UserDataExportDto.ProfileExport profile = new UserDataExportService(
                recipientRepository, pickupAddressRepository, deliveryAddressRepository,
                favoriteRepository, kycRepository, firebaseContact, searchInterestRepository,
                tripLikeRepository, wheelData).export(user).profile();

        assertThat(profile.phoneNumber()).isNull();
        assertThat(profile.declaredPhoneNumber()).isEqualTo("+224621234567");
        assertThat(profile.declaredPhoneLevel()).isEqualTo("YADONY_VERIFIED");
        assertThat(profile.declaredPhoneVerifiedAt()).isEqualTo(validatedAt);
        // Ni l'empreinte (donnée technique dérivée) ni l'identifiant de l'administrateur (donnée d'un tiers).
        assertThat(profile.toString()).doesNotContain("empreinte")
                .doesNotContain(user.getDeclaredPhoneVerifiedBy().toString());
    }

    @Test
    @DisplayName("sans numéro déclaré, les trois champs sont nuls")
    void export_withoutDeclaredPhone_fieldsNull() {
        UserDataExportDto.ProfileExport profile = service().export(makeUser(UUID.randomUUID())).profile();

        assertThat(profile.phoneNumber()).isEqualTo("+221771234567");
        assertThat(profile.declaredPhoneNumber()).isNull();
        assertThat(profile.declaredPhoneLevel()).isNull();
        assertThat(profile.declaredPhoneVerifiedAt()).isNull();
    }

    private static void setField(Object entity, String name, Object value) {
        Class<?> c = entity.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(entity, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        throw new IllegalStateException(name);
    }
}

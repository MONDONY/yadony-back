package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Period;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Qui a le droit de jouer : roue active, compte actif, pays ouvert selon l'indicatif du numéro vérifié, âge.
 * Le numéro vérifié suit la règle du projet : celui validé par SMS, sinon celui validé par Yadony
 * ({@link PhoneLookupService#trustedDeclaredPhone}). Un numéro seulement déclaré ne compte pas.
 */
@Component
public class WheelEligibility {

    /** Âge que garantit la déclaration de majorité. */
    private static final int DECLARED_AGE = 18;

    private final UserRepository userRepository;
    private final FirebaseContactService firebaseContact;
    private final PhoneLookupService phoneLookup;
    private final WheelConfigService config;
    private final WheelAgeConfirmationRepository ageConfirmations;
    private final WheelClock clock;

    public WheelEligibility(UserRepository userRepository, FirebaseContactService firebaseContact,
                            PhoneLookupService phoneLookup, WheelConfigService config,
                            WheelAgeConfirmationRepository ageConfirmations, WheelClock clock) {
        this.userRepository = userRepository;
        this.firebaseContact = firebaseContact;
        this.phoneLookup = phoneLookup;
        this.config = config;
        this.ageConfirmations = ageConfirmations;
        this.clock = clock;
    }

    public UserEntity user(String firebaseUid) {
        return userRepository.findByFirebaseUid(firebaseUid)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found",
                        "problem.user-not-found.firebase-uid"));
    }

    /** Peut appeler Firebase : à faire hors transaction. Aucun appel quand les deux roues sont éteintes. */
    public WheelPlayer player(UserEntity user) {
        return player(user, false);
    }

    /**
     * Comme {@link #player}, mais un contact Firebase vide est relu sans repli : une panne ne ferme pas la roue.
     *
     * @throws YadonyBusinessException 503 {@code wheel-contact-unavailable} si Firebase ne répond pas
     */
    public WheelPlayer playerStrict(UserEntity user) {
        return player(user, true);
    }

    private WheelPlayer player(UserEntity user, boolean strict) {
        boolean anyActive = active(config.wheel(WheelKind.NORMAL)) || active(config.wheel(WheelKind.GOLD));
        boolean allowed = anyActive && user.getStatus() == UserStatus.ACTIVE
                && verifiedPhone(user, strict).filter(phone -> countryOpen(phone, config.countries())).isPresent();
        boolean adultConfirmed = allowed && user.getBirthDate() == null && ageConfirmations.existsById(user.getId());
        return new WheelPlayer(user.getId(), user.getFirstName(), user.getBirthDate(), adultConfirmed, allowed);
    }

    /**
     * {@code READY} si la personne peut jouer à cette roue, sinon {@code CLOSED} ou {@code AGE_REQUIRED}. Une
     * date de naissance connue décide toujours. Sans elle, la majorité déclarée suffit, mais ne vaut que 18 ans :
     * une roue réglée au-delà reste fermée.
     */
    static WheelStatus gate(WheelPlayer player, WheelSettings settings, LocalDateTime now) {
        if (!active(settings) || !player.allowed()) {
            return WheelStatus.CLOSED;
        }
        if (player.birthDate() == null) {
            if (settings.minAge() > DECLARED_AGE) {
                return WheelStatus.CLOSED;
            }
            return player.adultConfirmed() ? WheelStatus.READY : WheelStatus.AGE_REQUIRED;
        }
        return oldEnough(player.birthDate(), settings, now) ? WheelStatus.READY : WheelStatus.CLOSED;
    }

    /**
     * Peut recevoir des chances : compte actif, et pas trop jeune d'après une date de naissance connue. Le pays
     * n'est pas regardé (il demande Firebase) : il l'est à chaque tour, et des chances injouables expirent.
     */
    static boolean mayEarn(UserEntity user, WheelSettings settings, LocalDateTime now) {
        return user.getStatus() == UserStatus.ACTIVE
                && (user.getBirthDate() == null || oldEnough(user.getBirthDate(), settings, now));
    }

    /** Prend le verrou du compte, puis le lit : suspendu ou supprimé entre-temps, il ne reçoit rien. */
    boolean lockIfMayEarn(UUID userId, WheelKind kind) {
        return userRepository.lockForUpdate(userId) == 1 && userRepository.findById(userId)
                .filter(u -> mayEarn(u, config.wheel(kind), clock.now())).isPresent();
    }

    private static boolean oldEnough(LocalDate birthDate, WheelSettings settings, LocalDateTime now) {
        return Period.between(birthDate, WheelClock.parisDate(now)).getYears() >= settings.minAge();
    }

    /** Pays de l'indicatif du numéro vérifié ; vide sans numéro ou hors des pays réglés. Peut appeler Firebase. */
    Optional<CountryConfig> country(UserEntity user) {
        return verifiedPhone(user, false).flatMap(phone -> country(phone, config.countries()));
    }

    /** Aucun indicatif connu : fermé. */
    static boolean countryOpen(String phone, List<CountryConfig> countries) {
        return country(phone, countries).map(c -> Boolean.TRUE.equals(c.open())).orElse(false);
    }

    /** Le plus long indicatif réglé qui commence le numéro décide. */
    private static Optional<CountryConfig> country(String phone, List<CountryConfig> countries) {
        String digits = phone.replaceAll("\\D", "");
        return countries.stream()
                .filter(c -> digits.startsWith(c.callingCode()))
                .max(Comparator.comparingInt(c -> c.callingCode().length()));
    }

    private static boolean active(WheelSettings settings) {
        return Boolean.TRUE.equals(settings.active());
    }

    private Optional<String> verifiedPhone(UserEntity user, boolean strict) {
        FirebaseContactService.Contact contact = firebaseContact.getContact(user.getFirebaseUid());
        if (strict && (contact == null || FirebaseContactService.Contact.EMPTY.equals(contact))) {
            contact = firebaseContact.readContactStrict(user.getFirebaseUid())
                    .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.SERVICE_UNAVAILABLE,
                            "wheel-contact-unavailable", "problem.wheel-contact-unavailable"));
        }
        if (contact != null && contact.phoneNumber() != null && !contact.phoneNumber().isBlank()) {
            return Optional.of(contact.phoneNumber());
        }
        return phoneLookup.trustedDeclaredPhone(user, contact);
    }
}

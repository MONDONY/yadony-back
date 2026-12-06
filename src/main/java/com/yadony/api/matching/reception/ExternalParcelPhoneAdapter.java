package com.yadony.api.matching.reception;

import com.yadony.api.auth.DeclaredPhoneHasher;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.externalparcels.port.PhonePort;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Les numéros vus depuis {@code externalparcels/} ({@link PhonePort}), avec les règles du destinataire d'un colis :
 * normalisation de {@link ReceptionPhones}, clé de comparaison = HMAC ({@link DeclaredPhoneHasher}) des chiffres seuls
 * (le numéro en clair n'est jamais stocké hors des colonnes chiffrées), confiance de {@link PhoneLookupService} (numéro
 * vérifié par SMS, sinon numéro déclaré validé par Yadony, jamais un simple déclaré).
 */
@Component
public class ExternalParcelPhoneAdapter implements PhonePort {

    /** Indicatifs des pays du corridor, pour lire un numéro saisi sans indicatif. */
    private static final Map<String, String> CALLING_CODES = Map.of(
            "FR", "33", "SN", "221", "CI", "225", "ML", "223", "CM", "237");

    /** France : le « 0 » de tête du numéro national tombe devant l'indicatif ; les pays d'Afrique gardent le leur. */
    private static final String TRUNK_PREFIX_COUNTRY = "FR";

    private static final Pattern SEPARATORS = Pattern.compile("[\\s\\-.()]");

    private final UserRepository users;
    private final FirebaseContactService firebaseContact;
    private final PhoneLookupService phoneLookup;
    private final DeclaredPhoneHasher hasher;

    public ExternalParcelPhoneAdapter(UserRepository users, FirebaseContactService firebaseContact,
                                      PhoneLookupService phoneLookup, DeclaredPhoneHasher hasher) {
        this.users = users;
        this.firebaseContact = firebaseContact;
        this.phoneLookup = phoneLookup;
        this.hasher = hasher;
    }

    @Override
    public Optional<String> toE164(String raw, String defaultCountryIso) {
        Optional<String> international = ReceptionPhones.toE164(raw);
        if (international.isPresent() || raw == null) {
            return international;
        }
        String compact = SEPARATORS.matcher(raw).replaceAll("");
        // Numéro international mal formé (« + » ou « 00 » en tête) : jamais complété avec le pays par défaut.
        if (compact.startsWith("+") || compact.startsWith("00") || !compact.matches("\\d+")) {
            return Optional.empty();
        }
        String code = defaultCountryIso == null ? null : CALLING_CODES.get(defaultCountryIso.toUpperCase());
        if (code == null) {
            return Optional.empty();
        }
        String national = TRUNK_PREFIX_COUNTRY.equalsIgnoreCase(defaultCountryIso) && compact.startsWith("0")
                ? compact.substring(1) : compact;
        return ReceptionPhones.toE164("+" + code + national);
    }

    /**
     * HMAC-SHA256 (64 caractères hexadécimaux) des chiffres seuls du numéro : la même fonction côté colis et côté numéro
     * de confiance du compte, donc le rattachement compare deux empreintes sans jamais stocker le numéro en clair.
     */
    @Override
    public String digitsKey(String e164) {
        return hasher.hash(ReceptionPhones.digitsKey(e164));
    }

    @Override
    public Optional<String> trustedPhoneOf(UUID userId) {
        if (userId == null) {
            return Optional.empty();
        }
        Optional<UserEntity> user = users.findById(userId);
        if (user.isEmpty()) {
            return Optional.empty();
        }
        FirebaseContactService.Contact contact = firebaseContact.getContact(user.get().getFirebaseUid());
        if (contact != null && contact.phoneNumber() != null && !contact.phoneNumber().isBlank()) {
            return Optional.of(contact.phoneNumber());
        }
        return phoneLookup.trustedDeclaredPhone(user.get(), contact);
    }
}

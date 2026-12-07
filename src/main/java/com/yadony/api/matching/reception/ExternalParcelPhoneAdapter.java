package com.yadony.api.matching.reception;

import com.yadony.api.auth.DeclaredPhoneHasher;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.externalparcels.port.PhonePort;
import org.springframework.stereotype.Component;

import java.util.Locale;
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

    /**
     * Plan de numérotation d'un pays : indicatif, et forme NATIONALE d'un numéro tel qu'on le saisit sans indicatif
     * (séparateurs retirés), avec le préfixe national à retirer devant l'indicatif (« 0 » en France et en Belgique,
     * aucun en Afrique de l'Ouest et centrale, où le numéro garde tous ses chiffres).
     *
     * <p>Le motif est strict (longueur et premiers chiffres) : un numéro local qui ne le suit pas est refusé plutôt
     * que complété au hasard. Ainsi « 77 123 45 67 » (Sénégal) saisi sur un trajet au départ de la France n'est jamais
     * lu « +33 7 71 23 45 67 » : le numéro français s'écrit avec son « 0 » de tête ; et « 0771234567 » n'est jamais
     * lu « +221 0771234567 ».
     */
    private record NumberingPlan(String callingCode, Pattern national, String trunkPrefix) {

        Optional<String> e164(String compact) {
            if (!national.matcher(compact).matches()) {
                return Optional.empty();
            }
            String significant = compact.startsWith(trunkPrefix) ? compact.substring(trunkPrefix.length()) : compact;
            return ReceptionPhones.toE164("+" + callingCode + significant);
        }
    }

    /**
     * Pays du corridor et de la diaspora servis par Yadony. Un pays absent : numéro local refusé (422
     * {@code invalid-phone}), le numéro international (« + » ou « 00 ») reste toujours accepté.
     */
    private static final Map<String, NumberingPlan> PLANS = Map.ofEntries(
            Map.entry("FR", new NumberingPlan("33", Pattern.compile("0[1-9]\\d{8}"), "0")),
            Map.entry("BE", new NumberingPlan("32", Pattern.compile("0[1-9]\\d{7,8}"), "0")),
            Map.entry("SN", new NumberingPlan("221", Pattern.compile("[37]\\d{8}"), "")),
            Map.entry("CI", new NumberingPlan("225", Pattern.compile("(0[157]|2[157])\\d{8}"), "")),
            Map.entry("ML", new NumberingPlan("223", Pattern.compile("[2-9]\\d{7}"), "")),
            Map.entry("CM", new NumberingPlan("237", Pattern.compile("[26]\\d{8}"), "")),
            Map.entry("GN", new NumberingPlan("224", Pattern.compile("[36]\\d{8}"), "")),
            Map.entry("BF", new NumberingPlan("226", Pattern.compile("[2-7]\\d{7}"), "")),
            Map.entry("TG", new NumberingPlan("228", Pattern.compile("[279]\\d{7}"), "")),
            // Bénin : numéros à 10 chiffres commençant par « 01 » depuis novembre 2024.
            Map.entry("BJ", new NumberingPlan("229", Pattern.compile("01\\d{8}"), "")),
            Map.entry("NE", new NumberingPlan("227", Pattern.compile("[2-9]\\d{7}"), "")));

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
        NumberingPlan plan = defaultCountryIso == null ? null
                : PLANS.get(defaultCountryIso.trim().toUpperCase(Locale.ROOT));
        return plan == null ? Optional.empty() : plan.e164(compact);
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

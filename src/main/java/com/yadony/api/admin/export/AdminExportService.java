package com.yadony.api.admin.export;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.payments.PaymentEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.payments.PaymentRepository;
import com.yadony.api.requests.entity.PackageRequestEntity;
import com.yadony.api.requests.entity.PackageRequestStatus;
import com.yadony.api.requests.repository.PackageRequestRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Génération des exports CSV du back-office admin.
 * Types : transactions (payments), users, disputes, payouts (fonds de garantie),
 * announcements (trajets), package-requests (demandes d'envoi).
 */
@Service
public class AdminExportService {

    /** Borne basse par défaut quand `from` est absent — antérieure au lancement de la plateforme. */
    private static final LocalDate DEFAULT_FROM = LocalDate.of(2020, 1, 1);

    /** Bornes ouvertes sur la date de départ des annonces quand `from` ou `to` est absent. */
    private static final LocalDate DEPARTURE_MIN = LocalDate.of(2000, 1, 1);
    private static final LocalDate DEPARTURE_MAX = LocalDate.of(2100, 12, 31);

    private final PaymentRepository paymentRepository;
    private final UserRepository userRepository;
    private final DisputeRepository disputeRepository;
    private final FirebaseContactService firebaseContact;
    private final AnnouncementRepository announcementRepository;
    private final PackageRequestRepository packageRequestRepository;

    public AdminExportService(PaymentRepository paymentRepository,
                              UserRepository userRepository,
                              DisputeRepository disputeRepository,
                              FirebaseContactService firebaseContact,
                              AnnouncementRepository announcementRepository,
                              PackageRequestRepository packageRequestRepository) {
        this.paymentRepository = paymentRepository;
        this.userRepository = userRepository;
        this.disputeRepository = disputeRepository;
        this.firebaseContact = firebaseContact;
        this.announcementRepository = announcementRepository;
        this.packageRequestRepository = packageRequestRepository;
    }

    public byte[] exportTransactions(LocalDate from, LocalDate to) {
        List<PaymentEntity> payments = paymentRepository
                .findAllByCreatedAtBetweenOrderByCreatedAtAsc(lower(from), upper(to));
        // Chaque ligne porte sa devise et son rail : les colonnes « montantEur » mêlaient des
        // XOF, des USD et des EUR sous un même nom, et un paiement mobile money n'a pas de
        // PaymentIntent Stripe.
        CsvWriter sb = new CsvWriter("id,bidId,statut,rail,devise,montant,commission,rembourse,stripePaymentIntentId,creeLe,escrowLibereLe");
        for (PaymentEntity p : payments) {
            sb.row(
                str(p.getId()),
                str(p.getBidId()),
                p.getStatus().name(),
                p.getRail() != null ? p.getRail().name() : "",
                p.getCurrency() != null ? p.getCurrency().toUpperCase(java.util.Locale.ROOT) : "",
                money(p.getAmount()),
                money(p.getCommissionAmount()),
                money(p.getRefundedAmount()),
                p.getStripePaymentIntentId(),
                str(p.getCreatedAt()),
                str(p.getEscrowReleasedAt()));
        }
        return sb.bytes();
    }

    public byte[] exportUsers(LocalDate from, LocalDate to) {
        List<UserEntity> users = userRepository
                .findAllByCreatedAtBetweenOrderByCreatedAtAsc(lower(from), upper(to));
        // Coordonnées récupérées en un lot depuis Firebase (source de vérité) plutôt
        // qu'un appel par ligne exportée.
        var contacts = firebaseContact.getContacts(
                users.stream().map(UserEntity::getFirebaseUid).toList());
        CsvWriter sb = new CsvWriter("id,prenom,nom,telephone,email,roles,statut,kyc,pro,ville,creeLe");
        for (UserEntity u : users) {
            var contact = contacts.getOrDefault(
                    u.getFirebaseUid(), FirebaseContactService.Contact.EMPTY);
            sb.row(
                str(u.getId()),
                u.getFirstName(),
                u.getLastName(),
                contact.phoneNumber(),
                contact.email(),
                u.getRoles().stream().map(Role::name).sorted().collect(Collectors.joining("|")),
                u.getStatus().name(),
                u.getKycStatus().name(),
                String.valueOf(u.isProAccount()),
                u.getCity(),
                str(u.getCreatedAt()));
        }
        return sb.bytes();
    }

    public byte[] exportDisputes(LocalDate from, LocalDate to) {
        List<DisputeEntity> disputes = disputeRepository
                .findAllByCreatedAtBetweenOrderByCreatedAtAsc(lower(from), upper(to));
        CsvWriter sb = new CsvWriter("id,bidId,type,statut,resolution,noteResolution,creeLe,resoluLe");
        for (DisputeEntity d : disputes) {
            sb.row(
                str(d.getId()),
                str(d.getBidId()),
                d.getType(),
                d.getStatus(),
                d.getResolutionType(),
                d.getResolutionNote(),
                str(d.getCreatedAt()),
                str(d.getResolvedAt()));
        }
        return sb.bytes();
    }

    /** Versements du fonds de garantie = litiges résolus en GUARANTEE_PAID sur la période. */
    public byte[] exportPayouts(LocalDate from, LocalDate to) {
        List<DisputeEntity> payouts = disputeRepository
                .findAllByResolutionTypeAndResolvedAtBetweenOrderByResolvedAtAsc(
                        "GUARANTEE_PAID", lowerOffset(from), upperOffset(to));
        CsvWriter sb = new CsvWriter("disputeId,bidId,beneficiaireUserId,montantCents,motif,verseLe");
        for (DisputeEntity d : payouts) {
            sb.row(
                str(d.getId()),
                str(d.getBidId()),
                str(d.getBeneficiaryUserId()),
                d.getGuaranteeAmountCents() != null ? String.valueOf(d.getGuaranteeAmountCents()) : "",
                d.getResolutionNote(),
                str(d.getResolvedAt()));
        }
        return sb.bytes();
    }

    /**
     * Annonces (trajets) créées sur la période. Aucune donnée personnelle : le voyageur n'est
     * identifié que par son id (nom et téléphone restent dans l'export users).
     */
    public byte[] exportAnnouncements(LocalDate from, LocalDate to, List<String> statuses) {
        // `from`/`to` portent ici sur la date de DÉPART (un trajet futur ou passé), pas sur sa création.
        List<AnnouncementEntity> announcements = announcementRepository
                .findAllByDepartureDateBetweenAndStatusInOrderByDepartureDateAscCreatedAtAsc(
                        from != null ? from : DEPARTURE_MIN, to != null ? to : DEPARTURE_MAX,
                        parseStatuses(statuses, AnnouncementStatus.class));
        CsvWriter sb = new CsvWriter("id,voyageurId,modeTransport,villeDepart,paysDepart,villeArrivee,paysArrivee,"
                + "dateDepart,dateArrivee,statut,capaciteKg,kgDisponibles,kgReserves,prixParKg,devise,"
                + "negociable,voyageurPro,voyageurGpPro,masquee,vues,creeLe");
        for (AnnouncementEntity a : announcements) {
            sb.row(
                str(a.getId()),
                str(a.getTravelerId()),
                str(a.getTransportMode()),
                a.getDepartureCity(),
                a.getDepartureCountryCode(),
                a.getArrivalCity(),
                a.getArrivalCountryCode(),
                str(a.getDepartureDate()),
                str(a.getArrivalDate()),
                str(a.getStatus()),
                money(a.getTotalKg()),
                money(a.getAvailableKg()),
                money(a.getReservedKg()),
                money(a.getPricePerKg()),
                a.getCurrency() != null ? a.getCurrency().toUpperCase(java.util.Locale.ROOT) : "",
                String.valueOf(a.isNegotiable()),
                String.valueOf(a.isTravelerIsPro()),
                String.valueOf(a.isTravelerIsGpPro()),
                String.valueOf(a.isHidden()),
                String.valueOf(a.getShareViewCount()),
                str(a.getCreatedAt()));
        }
        return sb.bytes();
    }

    /**
     * Demandes d'envoi créées sur la période. Pas de destinataire ni d'adresse : l'expéditeur
     * n'est identifié que par son id.
     */
    public byte[] exportPackageRequests(LocalDate from, LocalDate to, List<String> statuses) {
        List<PackageRequestEntity> requests = packageRequestRepository
                .findAllByCreatedAtBetweenAndStatusInOrderByCreatedAtAsc(
                        lower(from), upper(to), parseStatuses(statuses, PackageRequestStatus.class));
        CsvWriter sb = new CsvWriter("id,expediteurId,villeDepart,villeArrivee,dateSouhaitee,poidsKg,taille,"
                + "modeTransport,categorieContenu,prixCible,devise,negociable,statut,valeurColis,"
                + "deviseValeurColis,vues,creeLe");
        for (PackageRequestEntity r : requests) {
            sb.row(
                str(r.getId()),
                str(r.getSenderId()),
                r.getDepartureCity(),
                r.getArrivalCity(),
                str(r.getDesiredDate()),
                money(r.getWeightKg()),
                str(r.getParcelSize()),
                str(r.getTransportMode()),
                r.getContentCategory(),
                money(r.getTargetPriceEur()),
                r.getCurrency() != null ? r.getCurrency().toUpperCase(java.util.Locale.ROOT) : "",
                String.valueOf(r.isNegotiable()),
                str(r.getStatus()),
                money(r.getParcelValueAmount()),
                r.getParcelValueCurrency(),
                String.valueOf(r.getViewCount()),
                str(r.getCreatedAt()));
        }
        return sb.bytes();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Statuts demandés (valeurs de l'enum, casse libre) ; absents ou vides : tous. Une valeur inconnue
     * est refusée plutôt qu'ignorée : un export « tous » à la place du filtre voulu serait trompeur.
     */
    private static <E extends Enum<E>> java.util.Set<E> parseStatuses(List<String> raw, Class<E> type) {
        java.util.Set<E> parsed = java.util.EnumSet.noneOf(type);
        if (raw != null) {
            for (String value : raw) {
                if (value == null || value.isBlank()) continue;
                try {
                    parsed.add(Enum.valueOf(type, value.trim().toUpperCase(java.util.Locale.ROOT)));
                } catch (IllegalArgumentException e) {
                    throw YadonyBusinessException.localized(
                            HttpStatus.BAD_REQUEST, "invalid-export-status", "problem.admin.invalid-export-status");
                }
            }
        }
        return parsed.isEmpty() ? java.util.EnumSet.allOf(type) : parsed;
    }

    private static LocalDateTime lower(LocalDate from) {
        return (from != null ? from : DEFAULT_FROM).atStartOfDay();
    }

    private static LocalDateTime upper(LocalDate to) {
        return to != null ? to.plusDays(1).atStartOfDay() : LocalDateTime.now(ZoneOffset.UTC);
    }

    private static OffsetDateTime lowerOffset(LocalDate from) {
        return lower(from).atOffset(ZoneOffset.UTC);
    }

    private static OffsetDateTime upperOffset(LocalDate to) {
        return upper(to).atOffset(ZoneOffset.UTC);
    }

    private static String str(Object value) {
        return value != null ? value.toString() : "";
    }

    private static String money(BigDecimal value) {
        return value != null ? value.toPlainString() : "";
    }
}

package com.yadony.api.auth;

import com.yadony.api.auth.events.AccountDeletionRequestedEvent;
import com.yadony.api.auth.events.IdentitySessionsErasureRequestedEvent;
import com.yadony.api.auth.events.UserFinalizedEvent;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.stripe.AdminAlertService;
import com.yadony.api.kyc.KycRepository;
import com.yadony.api.kyc.provider.VerificationProviderKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class AccountFinalizationService {

    private static final Logger log = LoggerFactory.getLogger(AccountFinalizationService.class);

    private final UserRepository userRepository;
    private final KycRepository kycRepository;
    private final StorageService storageService;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditService auditService;
    private final FirebaseContactService firebaseContact;
    private final AdminAlertService adminAlertService;
    /** Réalisé par le paquet dac7 ; nul (tests) = aucune conservation, effacement comme avant. */
    private final TaxInfoRetentionPort taxInfoRetention;
    private final ReleasedUsernameRepository releasedUsernameRepository;
    private final UsernameGenerator usernameGenerator;
    private final Clock clock;

    public AccountFinalizationService(UserRepository userRepository,
                                      KycRepository kycRepository,
                                      StorageService storageService,
                                      ApplicationEventPublisher eventPublisher,
                                      AuditService auditService,
                                      FirebaseContactService firebaseContact,
                                      AdminAlertService adminAlertService,
                                      TaxInfoRetentionPort taxInfoRetention,
                                      ReleasedUsernameRepository releasedUsernameRepository,
                                      UsernameGenerator usernameGenerator,
                                      Clock clock) {
        this.userRepository = userRepository;
        this.kycRepository = kycRepository;
        this.storageService = storageService;
        this.eventPublisher = eventPublisher;
        this.auditService = auditService;
        this.firebaseContact = firebaseContact;
        this.adminAlertService = adminAlertService;
        this.taxInfoRetention = taxInfoRetention;
        this.releasedUsernameRepository = releasedUsernameRepository;
        this.usernameGenerator = usernameGenerator;
        this.clock = clock;
    }

    /**
     * Filet : la réalisation du port ne lève pas (sa lecture vit dans sa propre transaction). Si elle levait quand
     * même, la suppression continue et garde le NIF par prudence (purge mensuelle ensuite), sans aucune donnée au
     * journal ; la résidence figée reprend la règle DAC7 (pays de l'entreprise pour un professionnel).
     */
    private java.util.Optional<TaxInfoRetentionPort.Retention> decideTaxRetention(UserEntity user) {
        if (taxInfoRetention == null) {
            return java.util.Optional.empty();
        }
        try {
            return taxInfoRetention.retention(user);
        } catch (RuntimeException e) {
            log.warn("DAC7 : décision de conservation en échec pour le compte {} ({}) : NIF gardé par prudence",
                    user.getId(), e.getClass().getSimpleName());
            if (user.getTaxIdentificationNumber() == null) {
                return java.util.Optional.empty();
            }
            boolean pro = user.getTravelerStatus() == com.yadony.api.travelerstatus.TravelerStatus.PROFESSIONAL
                    && user.getBusinessCountry() != null;
            return java.util.Optional.of(new TaxInfoRetentionPort.Retention(
                    pro ? user.getBusinessCountry() : user.getCountry(), user.getTravelerStatus()));
        }
    }

    @Transactional
    public void finalize(UserEntity user, FinalizationReason reason) {
        UUID userId = user.getId();
        String uid = userId.toString();
        // Capturé avant toute pseudonymisation : sert au préfixe R2 de l'avatar.
        String firebaseUid = user.getFirebaseUid();

        // 0. DAC7 : décidé AVANT tout effacement (le pays de l'entreprise d'un professionnel compte encore). Ne lève
        // jamais : la suppression ne dépend pas de DAC7.
        java.util.Optional<TaxInfoRetentionPort.Retention> taxRetention = decideTaxRetention(user);
        boolean retainTaxInfo = taxRetention.isPresent();

        // 1. Pseudonymise personal data
        // Téléphone et email ne sont plus stockés ici : ils disparaissent avec le
        // compte Firebase supprimé à l'étape 5.
        releaseUsername(user);
        user.setFirstName("Utilisateur");
        user.setLastName("supprimé");
        user.setBirthDate(null);
        user.setCity(null);
        user.setResidenceStreet(null);
        user.setResidenceLine2(null);
        user.setResidencePostalCode(null);
        user.setFcmToken(null);
        // Filet : si la purge R2 de l'avatar échoue après commit, l'objet devient orphelin
        // (plus référencé) et le rapprochement quotidien R2 <-> base le supprimera.
        user.setAvatarUrl(null);
        // Phrase d'accroche de la vitrine (V427) : texte libre écrit par l'utilisateur. Les affiches, elles, partent
        // avec VitrineAccountFinalizedListener.
        user.setTagline(null);
        // Lot C — le SIRET est un identifiant d'entreprise reel : chiffre au repos, mais
        // parfaitement re-identifiant tant qu'il subsiste. Le laisser vidait l'anonymisation
        // de son sens pour tout compte PRO.
        user.setProSiret(null);
        // Statut légal du voyageur (lot 2) : la raison sociale et le numéro d'immatriculation
        // identifient une entreprise ou son gérant ; on efface aussi le statut déclaré.
        user.setTravelerStatus(null);
        user.setTravelerStatusDeclaredAt(null);
        user.setTravelerStatusTermsVersion(null);
        user.setBusinessName(null);
        user.setBusinessRegistrationNumber(null);
        user.setBusinessCountry(null);
        // Numéro déclaré sans SMS (V397) : le claim part avec le compte Firebase, mais l'empreinte HMAC
        // restait sur la ligne. Avec la base et la clé, HMAC(numéro) retrouvait le compte supprimé et son
        // historique, comme le SIRET plus haut. On efface aussi le niveau et la trace de validation.
        user.setDeclaredPhoneHash(null);
        user.setDeclaredPhoneLevel(null);
        user.setDeclaredPhoneVerifiedAt(null);
        user.setDeclaredPhoneVerifiedBy(null);
        // DAC7 : le NIF et le numéro de TVA identifient la personne comme le SIRET. Gardés seulement si DAC7 est allumé
        // et qu'une opération déclarable de l'année courante ou précédente reste à déclarer (yadony.dac7.retention-
        // years, obligation légale, RGPD art. 17-3-b), puis purgés chaque mois hors fenêtre
        // (Dac7TaxInfoPurgeScheduler) ; sinon effacés avec le reste de l'identité. Plus aucun rappel dans tous les cas.
        if (retainTaxInfo) {
            // Le statut et le pays de l'entreprise s'effacent juste au-dessus : la résidence DAC7 est figée à part.
            user.setTaxResidenceCountry(taxRetention.get().residenceCountry());
            user.setTaxSellerStatus(taxRetention.get().sellerStatus());
        } else {
            user.setTaxIdentificationNumber(null);
            user.setTaxCountry(null);
            user.setVatNumber(null);
            user.setTaxInfoProvidedAt(null);
            user.setTaxResidenceCountry(null);
            user.setTaxSellerStatus(null);
        }
        // Lieu de naissance DAC7 (V378) : n'existe que sans NIF, donc jamais gardé (la conservation suit le NIF).
        user.setTaxBirthPlace(null);
        // Pays déclaré pour DAC7 (V378) : la résidence retenue est figée juste au-dessus si le NIF est gardé.
        user.setTaxDeclaredResidenceCountry(null);
        user.setTaxInfoRequestedAt(null);
        user.setTaxReminderCount(0);
        // Lot C — un statut KYC VERIFIED survivant a la suppression rattache le compte
        // anonymise a une verification d'identite reelle.
        user.setKycStatus(KycStatus.NOT_STARTED);
        // Lot C — la demande est traitee : la conserver garde une trace datee de l'acte,
        // et fausse toute file de demandes RGPD en attente (cf. reactivateAccount qui, lui,
        // l'efface deja).
        user.setDeletionRequestedAt(null);
        user.setStatus(UserStatus.BANNED);
        user.setDeletedAt(LocalDateTime.now(ZoneOffset.UTC));
        userRepository.save(user);

        // 2. Soft-delete KYC
        // La session Didit est capturée AVANT d'être vidée : c'est la seule référence à la session
        // qui détient les pièces d'identité chez Didit (rétention illimitée par défaut). Elle part
        // à l'effacement chez Didit après commit (étape 4, package kyc).
        List<String> diditSessionIds = new ArrayList<>();
        kycRepository.findByUserId(userId).ifPresent(kyc -> {
            String sessionId = kyc.getVerificationSessionId();
            if (kyc.getProvider() == VerificationProviderKind.DIDIT && sessionId != null && !sessionId.isBlank()) {
                diditSessionIds.add(sessionId);
            }
            // Lot C — le soft-delete seul laissait intact le pointeur de session Stripe, qui
            // mene aux pieces d'identite detenues par Stripe : la suppression du compte
            // laissait donc un chemin d'acces vivant vers les documents de l'utilisateur.
            kyc.setVerificationSessionId(null);
            kyc.setRejectionReason(null);
            kyc.setRejectionCode(null);
            kyc.softDelete();
            kycRepository.save(kyc);
        });

        // 3. Fichiers R2 : supprimés APRÈS le commit, pour ne rien perdre si une étape
        // ultérieure lève et que la base est restaurée (compte resté actif).
        // bids/, package_requests/ et reports/ ne sont volontairement PAS purgés ici : des bids
        // en cours (HANDED_OVER/IN_TRANSIT/ARRIVED) ou un litige/signalement ouvert ont besoin de
        // leurs preuves. Ces photos suivent la purge normale (BidPhotoCleanupScheduler, participants
        // requests/ et signalements/, qui respectent les retenues) et le rapprochement quotidien
        // R2 <-> base rattrape les restes.
        List<String> prefixes = new ArrayList<>();
        prefixes.add("support/" + userId + "/");
        if (firebaseUid != null && !firebaseUid.isBlank()) {
            prefixes.add("users/" + firebaseUid + "/");
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    purgePrefixes(prefixes);
                }
            });
        } else {
            purgePrefixes(prefixes);
        }

        // 4. Publish events → cross-package cleanup
        // AccountDeletionRequestedEvent : nécessaire ici car les chemins HARD_IMMEDIATE et
        // SOFT_GRACE_EXPIRED n'ont jamais forcément transité par requestDeletion() (seul autre
        // émetteur de cet event). Idempotent par construction : matching.AccountDeletionListener
        // (bids où ce user est sender) et cancellation.AccountDeletionCancellationListener (ses
        // annonces de voyageur) ne cancel-lent que ce qui est encore ACTIVE/FULL/ouvert — un
        // second déclenchement (ex. déjà traité via requestDeletion) ne trouve plus rien à faire.
        eventPublisher.publishEvent(new AccountDeletionRequestedEvent(userId));
        eventPublisher.publishEvent(new UserFinalizedEvent(userId, reason));
        // Toujours publié, même sans session sur la ligne KYC : le package kyc y ajoute les
        // sessions refusées ou révoquées de l'utilisateur, restées elles aussi chez Didit.
        eventPublisher.publishEvent(new IdentitySessionsErasureRequestedEvent(userId, diditSessionIds));

        // 5. Delete Firebase user (porteur du téléphone et de l'email)
        // Un échec laisse numéro et email dans Firebase Auth (RGPD), et le numéro y reste
        // bloqué tant qu'aucun rattachement ne le libère (PhoneOwnershipService) : on alerte.
        if (firebaseContact.deleteAccount(firebaseUid) == FirebaseContactService.DeletionOutcome.FAILED) {
            adminAlertService.raise("FIREBASE_USER_DELETE_FAILED",
                    "Compte finalisé mais utilisateur Firebase non supprimé : numéro et email "
                            + "restent dans Firebase Auth. Le supprimer depuis la console Firebase.",
                    Map.of("userId", userId, "firebaseUid", firebaseUid, "reason", reason.name()));
        }

        // 6. Immutable audit entry
        auditService.log("USER", userId, "USER_GDPR_DELETION", userId,
                Map.of("reason", reason.name(), "pseudonymized", true, "taxInfoRetained", retainTaxInfo));
        log.info("Account finalized for user {} (reason: {})", uid, reason);
    }

    /**
     * L'identifiant est choisi par l'utilisateur (ex. awa.diallo) : donnée personnelle à effacer. L'ancien est
     * réservé 30 jours (comme après un changement) et la ligne reçoit un identifiant généré, ce qui libère aussi
     * l'index unique. Sans effet sur un compte déjà finalisé (second appel).
     */
    private void releaseUsername(UserEntity user) {
        String previous = user.getUsername();
        if (user.getDeletedAt() != null || previous == null || previous.isBlank()) {
            return;
        }
        String lower = previous.toLowerCase(Locale.ROOT);
        if (!releasedUsernameRepository.existsById(lower)) {
            releasedUsernameRepository.save(new ReleasedUsernameEntity(lower, OffsetDateTime.now(clock), user.getId()));
        }
        user.setUsername(usernameGenerator.generate());
    }

    private void purgePrefixes(List<String> prefixes) {
        for (String prefix : prefixes) {
            try {
                storageService.deleteByPrefix(prefix);
            } catch (RuntimeException e) {
                log.warn("Purge R2 du préfixe {} échouée : {}", prefix, e.getMessage());
            }
        }
    }
}

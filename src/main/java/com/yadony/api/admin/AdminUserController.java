package com.yadony.api.admin;

import com.yadony.api.admin.account.AdminPermission;
import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.admin.dto.AdminDeleteUserRequest;
import com.yadony.api.admin.dto.AdminUserDetailResponse;
import com.yadony.api.admin.userview.AdminWalletBalances;
import com.yadony.api.admin.userview.dto.AdminUserOverviewResponse.MoneyAmount;
import com.yadony.api.payments.hold.PayoutHoldService;
import com.yadony.api.admin.dto.AdminUserListItemResponse;
import com.yadony.api.admin.dto.DeletionImpactResponse;
import com.yadony.api.admin.dto.MuteMessagingRequest;
import com.yadony.api.admin.dto.ProGrantRequest;
import com.yadony.api.admin.dto.RestoreRequest;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.PhoneLookupService;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserService;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.billing.ProSubscriptionRepository;
import com.yadony.api.billing.ProSubscriptionService;
import com.yadony.api.common.YadonyBusinessException;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/admin/users")
@PreAuthorize("hasRole('ADMIN')")
public class AdminUserController {

    private final UserService userService;
    private final UserRepository userRepository;
    private final FirebaseContactService firebaseContact;
    private final PhoneLookupService phoneLookup;
    private final UserDeletionImpactService deletionImpactService;
    private final AdminUserDeletionService deletionService;
    private final ProSubscriptionService proSubscriptionService;
    private final ProSubscriptionRepository proSubscriptionRepository;
    private final PayoutHoldService payoutHoldService;

    /** Compteur « trajets publiés ce mois-ci » de la fiche ; injecté par setter (constructeur inchangé). */
    private com.yadony.api.travelerstatus.PublishingEligibilityService publishingEligibilityService;

    @org.springframework.beans.factory.annotation.Autowired
    void setPublishingEligibilityService(
            com.yadony.api.travelerstatus.PublishingEligibilityService publishingEligibilityService) {
        this.publishingEligibilityService = publishingEligibilityService;
    }

    /** Soldes de la liste ; injecté par setter (constructeur inchangé). */
    private AdminWalletBalances walletBalances;

    @org.springframework.beans.factory.annotation.Autowired
    void setWalletBalances(AdminWalletBalances walletBalances) {
        this.walletBalances = walletBalances;
    }

    /** Parcours KYC abandonnés de la liste ; injecté par setter (constructeur inchangé). */
    private com.yadony.api.kyc.KycRepository kycRepository;

    @org.springframework.beans.factory.annotation.Autowired
    void setKycRepository(com.yadony.api.kyc.KycRepository kycRepository) {
        this.kycRepository = kycRepository;
    }

    /** Bandeau « particulier à confirmer » de la fiche (lot 4) ; injecté par setter (constructeur inchangé). */
    private com.yadony.api.travelerstatus.IndividualFrequencyAdminService individualFrequencyAdminService;

    @org.springframework.beans.factory.annotation.Autowired
    void setIndividualFrequencyAdminService(
            com.yadony.api.travelerstatus.IndividualFrequencyAdminService individualFrequencyAdminService) {
        this.individualFrequencyAdminService = individualFrequencyAdminService;
    }

    /** Validation d'un numéro déclaré et niveau exposé ; injectés par setter (constructeur inchangé). */
    private AdminDeclaredPhoneService declaredPhoneService;
    private com.yadony.api.auth.DeclaredPhoneResolver declaredPhoneResolver;

    @org.springframework.beans.factory.annotation.Autowired
    void setDeclaredPhone(AdminDeclaredPhoneService declaredPhoneService,
                          com.yadony.api.auth.DeclaredPhoneResolver declaredPhoneResolver) {
        this.declaredPhoneService = declaredPhoneService;
        this.declaredPhoneResolver = declaredPhoneResolver;
    }

    /** Magasins, équipe et liens d'une société sur la fiche ; injecté par setter (constructeur inchangé). */
    private AdminCompanyViewService companyViewService;

    @org.springframework.beans.factory.annotation.Autowired
    void setCompanyViewService(AdminCompanyViewService companyViewService) {
        this.companyViewService = companyViewService;
    }

    public AdminUserController(UserService userService,
                               UserRepository userRepository,
                               FirebaseContactService firebaseContact,
                               UserDeletionImpactService deletionImpactService,
                               AdminUserDeletionService deletionService,
                               ProSubscriptionService proSubscriptionService,
                               ProSubscriptionRepository proSubscriptionRepository,
                               PayoutHoldService payoutHoldService,
                               PhoneLookupService phoneLookup) {
        this.phoneLookup = phoneLookup;
        this.payoutHoldService = payoutHoldService;
        this.userService = userService;
        this.userRepository = userRepository;
        this.firebaseContact = firebaseContact;
        this.deletionImpactService = deletionImpactService;
        this.deletionService = deletionService;
        this.proSubscriptionService = proSubscriptionService;
        this.proSubscriptionRepository = proSubscriptionRepository;
    }

    @PreAuthorize("hasAuthority('USER_VIEW')")
    @GetMapping
    public Page<AdminUserListItemResponse> listUsers(
            @RequestParam(required = false) UserStatus status,
            @RequestParam(required = false) Role role,
            @RequestParam(required = false) KycStatus kyc,
            @RequestParam(required = false) Boolean pro,
            @RequestParam(required = false) String city,
            @RequestParam(required = false) String query,
            @RequestParam(required = false) Boolean recetteTester,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {

        String normalizedQuery = (query != null && !query.isBlank()) ? query.trim() : null;
        String queryLike = normalizedQuery != null ? "%" + normalizedQuery + "%" : null;
        String normalizedCity = (city != null && !city.isBlank()) ? city.trim() : null;

        Page<UserEntity> users = userRepository.findAdminFiltered(
                status != null ? status.name() : null,
                kyc != null ? kyc.name() : null,
                pro,
                normalizedCity,
                queryLike,
                resolveQueryToFirebaseUids(normalizedQuery),
                normalizedQuery,
                parseCanonicalUuid(normalizedQuery),
                role != null ? role.name() : null,
                recetteTester,
                PageRequest.of(page, size)
        );

        Map<String, FirebaseContactService.Contact> contacts = firebaseContact.getContacts(
                users.getContent().stream().map(UserEntity::getFirebaseUid).toList());
        java.util.Set<UUID> abandoned = abandonedKyc(users.getContent());
        Map<UUID, List<MoneyAmount>> balances = canViewPayments(authentication)
                ? walletBalances.ofAll(users.getContent().stream().map(UserEntity::getId).toList()) : null;
        return users.map(u -> AdminUserListItemResponse.from(
                u, contacts.getOrDefault(u.getFirebaseUid(), FirebaseContactService.Contact.EMPTY),
                abandoned.contains(u.getId()),
                balances == null ? null : balances.getOrDefault(u.getId(), List.of())));
    }

    /** Les soldes relèvent de {@code PAYMENT_VIEW} : sans ce droit, la liste reste lisible, sans eux. */
    private boolean canViewPayments(Authentication authentication) {
        return walletBalances != null && authentication != null && authentication.getAuthorities().stream()
                .anyMatch(a -> AdminPermission.PAYMENT_VIEW.name().equals(a.getAuthority()));
    }

    /** Une seule requête pour la page : seuls les comptes à NOT_STARTED peuvent être « abandonnés ». */
    private java.util.Set<UUID> abandonedKyc(List<UserEntity> page) {
        if (kycRepository == null) {
            return java.util.Collections.emptySet();
        }
        List<UUID> candidates = page.stream()
                .filter(u -> u.getKycStatus() == KycStatus.NOT_STARTED)
                .map(UserEntity::getId).toList();
        return candidates.isEmpty() ? java.util.Collections.emptySet()
                : new java.util.HashSet<>(kycRepository.findAbandonedUserIds(candidates));
    }

    /**
     * Téléphone et email ne sont plus en base : une recherche qui en vise un est résolue
     * par Firebase en UID, puis appariée exactement. Les noms restent en recherche
     * partielle SQL.
     *
     * <p>La forme du terme choisit le lookup, sinon toute recherche par nom, le cas
     * dominant, paierait deux appels réseau voués à échouer avant même que le SQL parte.
     */
    private List<String> resolveQueryToFirebaseUids(String normalizedQuery) {
        if (normalizedQuery == null) {
            return List.of();
        }
        if (normalizedQuery.contains("@")) {
            return firebaseContact.findUidByEmail(normalizedQuery).map(List::of).orElse(List.of());
        }
        // Les numéros sont stockés en E.164 côté Firebase, donc préfixés de « + ».
        if (normalizedQuery.startsWith("+")) {
            // Plusieurs comptes déclarant le même numéro : tous remontent.
            return phoneLookup.findAllByPhone(normalizedQuery).stream()
                    .map(UserEntity::getFirebaseUid).toList();
        }
        return List.of();
    }

    /**
     * UUID de la base collé tel quel par un admin. {@link UUID#fromString} accepte des formes
     * abrégées (« 1-1-1-1-1 ») : seule la forme canonique à 36 caractères est retenue.
     */
    private static UUID parseCanonicalUuid(String normalizedQuery) {
        if (normalizedQuery == null || !CANONICAL_UUID.matcher(normalizedQuery).matches()) {
            return null;
        }
        return UUID.fromString(normalizedQuery);
    }

    private static final java.util.regex.Pattern CANONICAL_UUID = java.util.regex.Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    @PreAuthorize("hasAuthority('USER_VIEW')")
    @GetMapping("/{userId}")
    public AdminUserDetailResponse getUser(@PathVariable UUID userId) {
        return detail(requireUser(userId));
    }

    @PreAuthorize("hasAuthority('USER_SUSPEND')")
    @PostMapping("/{userId}/suspend")
    public AdminUserDetailResponse suspendUser(@PathVariable UUID userId,
            @RequestBody SuspendBanRequest request, Authentication authentication) {
        return detail(userService.suspendUser(userId, request.reason(), adminId(authentication)));
    }

    @PreAuthorize("hasAuthority('USER_BAN')")
    @PostMapping("/{userId}/ban")
    public AdminUserDetailResponse banUser(@PathVariable UUID userId,
            @RequestBody SuspendBanRequest request, Authentication authentication) {
        return detail(userService.banUser(userId, request.reason(), adminId(authentication)));
    }

    @PreAuthorize("hasAuthority('USER_SUSPEND')")
    @PostMapping("/{userId}/unsuspend")
    public AdminUserDetailResponse unsuspendUser(@PathVariable UUID userId,
            Authentication authentication) {
        return detail(userService.unsuspendUser(userId, adminId(authentication)));
    }

    @PreAuthorize("hasAuthority('USER_SUSPEND')")
    @PostMapping("/{userId}/suspend-publishing")
    public ResponseEntity<Void> suspendPublishing(@PathVariable UUID userId,
            @RequestParam(required = false) String reason, Authentication authentication) {
        userService.suspendPublishing(userId, reason, adminId(authentication));
        return ResponseEntity.noContent().build();
    }

    @PreAuthorize("hasAuthority('USER_SUSPEND')")
    @PostMapping("/{userId}/lift-publishing-suspension")
    public ResponseEntity<Void> liftPublishingSuspension(@PathVariable UUID userId,
            Authentication authentication) {
        userService.liftPublishingSuspension(userId, adminId(authentication));
        return ResponseEntity.noContent().build();
    }

    @PreAuthorize("hasAuthority('USER_COMMISSION')")
    @PutMapping("/{userId}/commission-rate")
    public AdminUserDetailResponse setCommissionRate(
            @PathVariable UUID userId,
            @RequestBody @jakarta.validation.Valid CommissionRateOverrideRequest request,
            Authentication authentication) {
        return detail(userService.setCommissionRateOverride(userId, request.rate(),
                adminId(authentication)));
    }

    /** Limite mensuelle de trajets publiés (null = aucune limite) ; même droit que la surcharge de commission. */
    @PreAuthorize("hasAuthority('USER_COMMISSION')")
    @PutMapping("/{userId}/monthly-trip-limit")
    public AdminUserDetailResponse setMonthlyTripLimit(
            @PathVariable UUID userId,
            @RequestBody @jakarta.validation.Valid MonthlyTripLimitRequest request,
            Authentication authentication) {
        return detail(userService.setMonthlyTripLimit(userId, request.limit(), adminId(authentication)));
    }

    /** Valide à la main le numéro déclaré du compte (« Vérifié par Yadony ») ; jamais le numéro Firebase officiel. */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_PHONE_VERIFY')")
    @PostMapping("/{userId}/declared-phone/verify")
    public AdminUserDetailResponse verifyDeclaredPhone(@PathVariable UUID userId,
            @RequestBody @Valid com.yadony.api.admin.dto.VerifyDeclaredPhoneRequest request,
            Authentication authentication) {
        return detail(declaredPhoneService.verify(userId, adminId(authentication), request.declaredPhone()));
    }

    // Lot B — Coupure de messagerie. SUPPORT ne détient plus USER_SUSPEND, USER_BAN ni
    // USER_MESSAGE_MUTE (retirés pour la fiche utilisateur de l'admin) : ces gestes sont réservés
    // à ADMIN. Voir AdminRole.SUPPORT.
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_MESSAGE_MUTE')")
    @PostMapping("/{userId}/mute-messaging")
    public AdminUserDetailResponse muteMessaging(@PathVariable UUID userId,
            @RequestBody @jakarta.validation.Valid MuteMessagingRequest request,
            Authentication authentication) {
        return detail(userService.muteMessaging(userId, request.durationHours(), request.reason(),
                adminId(authentication)));
    }

    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_MESSAGE_MUTE')")
    @PostMapping("/{userId}/unmute-messaging")
    public AdminUserDetailResponse unmuteMessaging(@PathVariable UUID userId,
            Authentication authentication) {
        return detail(userService.unmuteMessaging(userId, adminId(authentication)));
    }

    /** Consultation seule : aucun effet de bord, l'administrateur peut l'ouvrir à volonté. */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_DELETE')")
    @GetMapping("/{userId}/deletion-impact")
    public DeletionImpactResponse deletionImpact(@PathVariable UUID userId) {
        requireUser(userId);
        return deletionImpactService.report(userId);
    }

    /**
     * {@code POST} et non {@code DELETE} : un corps de requête est nécessaire pour le motif, et
     * tous les endpoints admin existants suivent déjà cette forme.
     */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_DELETE')")
    @PostMapping("/{userId}/delete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteUser(@PathVariable UUID userId,
                           @Valid @RequestBody AdminDeleteUserRequest request,
                           Authentication authentication) {
        deletionService.delete(userId, adminId(authentication), request.reasonCode(), request.reason());
    }

    /**
     * Annule une demande de suppression encore en délai de grâce (PENDING_DELETION). Un compte
     * finalisé (anonymisé) n'est pas restaurable : 409 {@code user-deletion-not-cancellable}.
     * Même permission que la suppression elle-même : c'est le geste inverse.
     */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_DELETE')")
    @PostMapping("/{userId}/cancel-deletion")
    public AdminUserDetailResponse cancelDeletion(@PathVariable UUID userId,
                                                  @Valid @RequestBody RestoreRequest request,
                                                  Authentication authentication) {
        return detail(userService.cancelDeletionByAdmin(userId, adminId(authentication),
                request.normalizedReason()));
    }

    /**
     * Offre un accès PRO gratuit : partenariat, geste commercial.
     *
     * <p>{@code POST} et non {@code PUT} : un corps est nécessaire pour le motif, et
     * c'est la forme retenue par les endpoints admin du dépôt.
     */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_PRO_GRANT')")
    @PostMapping("/{userId}/pro-grant")
    public AdminUserDetailResponse grantPro(@PathVariable UUID userId,
                                            @Valid @RequestBody ProGrantRequest request,
                                            Authentication authentication) {
        // Résolu avant toute mutation : grantByAdmin est transactionnelle et commite au
        // retour. Sur un utilisateur soft-deleted, la FK passerait quand même — la ligne
        // users reste physiquement présente — et laisserait une ligne pro_subscriptions
        // ACTIVE fantôme, jamais balayée par aucune tâche planifiée.
        //
        // Reste ici plutôt que de descendre dans ProSubscriptionService (contrairement à
        // revokePro juste en dessous) : le déplacer romprait le contrat couvert par
        // AdminUserControllerTest#grantPro_userNotFound_throws404_beforeCallingService,
        // qui exige explicitement que grantByAdmin ne soit jamais appelée sur un
        // utilisateur inconnu.
        requireUser(userId);
        proSubscriptionService.grantByAdmin(userId, adminId(authentication), request.reason());
        return detail(requireUser(userId));
    }

    /**
     * Révoque un accès offert.
     *
     * <p>La garde-fou et la journalisation vivent dans
     * {@link ProSubscriptionService#revokeAdminGrant} : elle journalise l'administrateur
     * comme acteur, jamais la cible.
     */
    @PreAuthorize("hasRole('ADMIN') and hasAuthority('USER_PRO_GRANT')")
    @DeleteMapping("/{userId}/pro-grant")
    public AdminUserDetailResponse revokePro(@PathVariable UUID userId,
                                             Authentication authentication) {
        proSubscriptionService.revokeAdminGrant(userId, adminId(authentication));
        return detail(requireUser(userId));
    }

    private AdminUserDetailResponse detail(UserEntity user) {
        FirebaseContactService.Contact contact = firebaseContact.getContact(user.getFirebaseUid());
        return AdminUserDetailResponse.from(
                user,
                contact,
                proSubscriptionRepository.findByUserId(user.getId()).orElse(null),
                payoutHoldService.summaryOf(user.getId()),
                publishingEligibilityService == null ? 0 : publishingEligibilityService.usedThisMonth(user),
                individualFrequencyAdminService == null ? null
                        : individualFrequencyAdminService.openAlertFor(user.getId()),
                declaredPhoneResolver == null ? null : declaredPhoneResolver.resolve(user, contact),
                companyViewService == null ? null : companyViewService.viewOf(user.getId()));
    }

    /** Résout l'utilisateur ou lève le 404 métier standard — réutilisé partout où
     *  ce contrôleur a besoin de l'entité complète avant de construire une réponse. */
    private UserEntity requireUser(UUID userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.not-found.user"));
    }

    /**
     * Identifiant de l'administrateur qui agit, pour la trace d'audit.
     *
     * <p>{@code audit_log} est immuable : une trace qui designe la CIBLE comme acteur — ce
     * qui etait le cas ici — ne pourra jamais etre corrigee, et l'administrateur responsable
     * resterait introuvable.
     */
    private UUID adminId(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof AdminPrincipal principal) {
            return principal.adminId();
        }
        throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "admin-principal-required", "problem.admin.admin-principal-required");
    }

    record SuspendBanRequest(String reason) {}
}

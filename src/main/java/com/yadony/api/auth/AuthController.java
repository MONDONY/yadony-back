package com.yadony.api.auth;

import com.yadony.api.admin.account.AdminPrincipal;
import com.yadony.api.auth.dto.DeleteImmediatelyRequest;
import com.yadony.api.auth.dto.DeletionEligibilityResponse;
import com.yadony.api.auth.dto.FcmTokenRequest;
import com.yadony.api.auth.dto.GuestClaimRequest;
import com.yadony.api.auth.dto.RegisterRequest;
import com.yadony.api.auth.dto.UpdateProfileRequest;
import com.yadony.api.auth.dto.UpgradeToProRequest;
import com.yadony.api.auth.dto.UserResponse;
import com.yadony.api.auth.dto.ChangeUsernameRequest;
import com.yadony.api.auth.dto.UsernameAvailabilityResponse;
import com.yadony.api.auth.dto.WalletRefundRequestResponse;
import com.yadony.api.common.YadonyBusinessException;
import com.google.firebase.auth.FirebaseToken;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;


@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AuthService authService;
    private final GuestClaimService guestClaimService;

    private final UsernameService usernameService;
    private final UserActivityService userActivityService;

    public AuthController(AuthService authService, GuestClaimService guestClaimService,
                          UsernameService usernameService, UserActivityService userActivityService) {
        this.authService = authService;
        this.guestClaimService = guestClaimService;
        this.usernameService = usernameService;
        this.userActivityService = userActivityService;
    }

    /**
     * Rattache au compte de l'appelant les favoris posés pendant une session visiteur.
     *
     * <p>Appelé quand l'inscription a échoué parce que le numéro appartenait déjà à un compte :
     * l'app bascule sur ce compte et présente ici le jeton anonyme encore valide. Réservé à un
     * appelant NON invité — la règle est portée par {@code SecurityConfig}, déclarée avant le
     * {@code permitAll} sur {@code /auth/**}, et non par une garde écrite ici.
     */
    @PostMapping("/guest/claim")
    public ResponseEntity<Void> claimGuestData(@Valid @RequestBody GuestClaimRequest request) {
        guestClaimService.claim(requireFirebaseUid(), request.guestIdToken());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/register")
    public ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        String firebaseUid = requireFirebaseUid();
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        FirebaseToken decodedToken = auth.getCredentials() instanceof FirebaseToken t ? t : null;
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(registerRetryingOnRace(firebaseUid, decodedToken, request));
    }

    /**
     * {@code AuthService.register} lit la ligne active, puis la ligne supprimée, puis insère.
     * Deux inscriptions simultanées du même compte Firebase passent toutes deux les lectures :
     * la seconde heurte {@code uq_users_firebase_uid} et ressortait en 500
     * (Sentry YADONY-BACK-STAGING-B, vu après un redémarrage du serveur, quand l'app rejoue
     * un appel pendant que la personne retape).
     *
     * <p>Le rejeu est ici et non dans le service : {@code register} est {@code @Transactional},
     * la violation ne surgit qu'au commit et la transaction Postgres est alors avortée, donc
     * toute relecture depuis l'intérieur est impossible (même piège que documenté sur
     * {@code WalletService.getOrCreate}). Un appel depuis le service vers lui-même ne
     * traverserait pas le proxy et resterait dans la même transaction. Depuis le contrôleur,
     * la seconde tentative ouvre une transaction saine, retrouve la ligne insérée par la
     * requête gagnante et la renvoie telle quelle — l'inscription est idempotente.
     *
     * <p>Une seconde violation se propage : elle ne vient plus d'une course.
     */
    private UserResponse registerRetryingOnRace(String firebaseUid, FirebaseToken decodedToken,
                                                RegisterRequest request) {
        try {
            return authService.register(firebaseUid, decodedToken, request);
        } catch (DataIntegrityViolationException race) {
            return authService.register(firebaseUid, decodedToken, request);
        }
    }

    @GetMapping("/me")
    public ResponseEntity<UserResponse> getProfile() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.getProfile(firebaseUid));
    }

    /**
     * Signal de présence, envoyé toutes les 50 secondes par l'app au premier plan et par l'onglet
     * visible du site Pro. Toujours 204 pour une session valide.
     */
    @PostMapping("/me/presence")
    public ResponseEntity<Void> recordPresence() {
        userActivityService.recordPresence(requireFirebaseUid());
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/me")
    public ResponseEntity<UserResponse> updateProfile(@Valid @RequestBody UpdateProfileRequest request) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.updateProfile(firebaseUid, request));
    }

    /**
     * Disponibilité d'un identifiant pour l'appelant. Bornes réelles : 120 vérifications par heure et par
     * utilisateur (429 {@code username-availability-quota}, seau propre), en plus de la zone Nginx
     * {@code api_general} par IP (600 req/min, burst 200) qui couvre {@code /auth/me}, et non la zone
     * sensible {@code /auth}. Nginx seul ne borne donc pas l'énumération.
     */
    @GetMapping("/me/username/availability")
    public ResponseEntity<UsernameAvailabilityResponse> checkUsername(
            @RequestParam("value") String value) {
        return ResponseEntity.ok(usernameService.check(requireFirebaseUid(), value));
    }

    @PutMapping("/me/username")
    public ResponseEntity<UserResponse> changeUsername(
            @Valid @RequestBody ChangeUsernameRequest request) {
        return ResponseEntity.ok(usernameService.change(requireFirebaseUid(), request.username()));
    }

    @PutMapping("/me/fcm-token")
    public ResponseEntity<Void> updateFcmToken(@Valid @RequestBody FcmTokenRequest request) {
        String firebaseUid = requireFirebaseUid();
        authService.updateFcmToken(firebaseUid, request.fcmToken(),
                request.deviceId(), request.deviceName(), request.platform());
        return ResponseEntity.noContent().build();
    }

    /**
     * Déconnexion : l'app l'appelle avant {@code signOut}, tant que la session est encore
     * authentifiée, pour que ce téléphone cesse de recevoir les pushs du compte. Idempotent.
     */
    @DeleteMapping("/me/fcm-token")
    public ResponseEntity<Void> forgetFcmToken(@RequestParam(required = false) String deviceId) {
        authService.forgetFcmToken(requireFirebaseUid(), deviceId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me/privacy-settings")
    public ResponseEntity<com.yadony.api.auth.dto.PrivacySettingsResponse> getPrivacySettings() {
        return ResponseEntity.ok(authService.getPrivacySettings(requireFirebaseUid()));
    }

    @PutMapping("/me/privacy-settings")
    public ResponseEntity<Void> updatePrivacySettings(
            @Valid @RequestBody com.yadony.api.auth.dto.PrivacySettingsRequest request) {
        authService.updatePrivacySettings(requireFirebaseUid(), request.contactKycOnly(),
                request.hidePhoneNumber(), request.showResidenceCountry(), request.showLastSeen());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me/analytics-consent")
    public ResponseEntity<com.yadony.api.auth.dto.AnalyticsConsentResponse> getAnalyticsConsent() {
        return ResponseEntity.ok(authService.getAnalyticsConsent(requireFirebaseUid()));
    }

    @PutMapping("/me/analytics-consent")
    public ResponseEntity<Void> updateAnalyticsConsent(
            @Valid @RequestBody com.yadony.api.auth.dto.AnalyticsConsentRequest request) {
        authService.updateAnalyticsConsent(requireFirebaseUid(),
                request.granted(), request.policyVersion(), request.source());
        return ResponseEntity.noContent().build();
    }

    /**
     * Plus aucun client actif n'appelle cet endpoint : l'application a cesse de collecter
     * l'adresse de residence (Stripe Connect la demande lui-meme dans son formulaire, et le
     * double envoi provoquait des refus d'activation). Il est garde volontairement, pas par
     * oubli, le temps que le parc installe bascule sur une version qui ne l'appelle plus —
     * un binaire anterieur qui le perdrait echouerait a l'etape « Vos informations » de son
     * onboarding.
     *
     * <p>A supprimer avec {@code AuthService.updateResidenceAddress}, {@code
     * ResidenceAddressRequest}, son entree dans {@code SecurityConfig} et {@code
     * AuthControllerResidenceAddressIT} des que la version minimale supportee de
     * l'application est posterieure a ce changement (regle « pas de code mort », CLAUDE.md).
     * Les colonnes {@code residence_*} de {@code users}, elles, restent : l'export RGPD les
     * lit et l'anonymisation les efface.
     */
    @PutMapping("/me/residence-address")
    public ResponseEntity<Void> updateResidenceAddress(
            @Valid @RequestBody com.yadony.api.auth.dto.ResidenceAddressRequest request) {
        authService.updateResidenceAddress(requireFirebaseUid(), request);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/me/onboarding-seen")
    public ResponseEntity<Void> markOnboardingSeen() {
        authService.markOnboardingSeen(requireFirebaseUid());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me/deletion-eligibility")
    public ResponseEntity<DeletionEligibilityResponse> checkDeletionEligibility() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.checkDeletionEligibility(firebaseUid));
    }

    /** Demande autonome de remboursement du solde wallet, sans supprimer le compte —
     *  remboursement Stripe automatique, ticket manuel en repli (cf.
     *  {@code UserService#settleWalletsForDeletion}). La suppression de compte ouvre déjà ce
     *  même règlement automatiquement en cas de solde positif ; cet endpoint reste utile pour
     *  qui veut être remboursé sans supprimer son compte. */
    @PostMapping("/me/wallet-refund-request")
    public ResponseEntity<java.util.List<WalletRefundRequestResponse>> requestWalletRefund() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.requestWalletRefund(firebaseUid));
    }

    @DeleteMapping("/me")
    public ResponseEntity<Void> deleteAccount() {
        String firebaseUid = requireFirebaseUid();
        authService.deleteAccount(firebaseUid);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/me/reactivate")
    public ResponseEntity<UserResponse> reactivateAccount() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.reactivateAccount(firebaseUid));
    }

    @PostMapping("/me/upgrade-to-pro")
    public ResponseEntity<UserResponse> upgradeToPro(@Valid @RequestBody UpgradeToProRequest request) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.upgradeToPro(firebaseUid, request));
    }

    @DeleteMapping("/me/upgrade-to-pro")
    public ResponseEntity<UserResponse> downgradePro() {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.downgradePro(firebaseUid));
    }

    @PostMapping("/me/delete-immediately")
    public ResponseEntity<Void> deleteImmediately(@Valid @RequestBody DeleteImmediatelyRequest request) {
        String firebaseUid = requireFirebaseUid();
        authService.deleteImmediately(firebaseUid, request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/me/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<UserResponse> uploadAvatar(@RequestParam("file") MultipartFile file) {
        String firebaseUid = requireFirebaseUid();
        return ResponseEntity.ok(authService.updateAvatar(firebaseUid, file));
    }

    private String requireFirebaseUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw YadonyBusinessException.localized(HttpStatus.UNAUTHORIZED, "unauthorized", "problem.auth.token-required");
        }
        if (auth.getPrincipal() instanceof AdminPrincipal ap) {
            return ap.firebaseUid();
        }
        return (String) auth.getPrincipal();
    }
}

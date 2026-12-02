package com.yadony.api.company;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.company.dto.ActiveInviteLinkResponse;
import com.yadony.api.company.dto.InviteLinkPreview;
import com.yadony.api.company.dto.InviteLinkResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Liens d'invitation d'une société, envoyés par WhatsApp depuis le téléphone de la société (spec §3, règle 11).
 *
 * <p>Jeton : 32 octets {@link SecureRandom} en base64url sans remplissage (43 caractères). Seule son empreinte SHA-256
 * est stockée ; la recherche se fait par empreinte (aucune comparaison de chaîne secrète, donc pas de fuite par le
 * temps de réponse). Le jeton n'apparaît que dans l'URL renvoyée une fois à la création : jamais dans un journal, un
 * audit (on y met l'identifiant du lien) ni un message d'erreur.
 *
 * <p>Un lien inconnu, mal formé, expiré, utilisé, révoqué, dont le magasin est archivé ou dont la société n'en est
 * plus une donne la même réponse 410 {@code invite-link-invalid}, sans aucune propriété : rien ne permet de les
 * distinguer. Accepter verrouille la ligne du lien ({@code SELECT … FOR UPDATE}) : usage unique même sous
 * concurrence. Un refus métier (KYC, déjà membre, propre société) laisse le lien utilisable.
 *
 * <p>L'URL publique suit la base des autres pages publiques du back ({@code app.public-base-url}, comme
 * {@code /annonce/{id}}) : {@code {base}/i/{token}}, servie sans compte par {@link InviteLinkPageController}.
 */
@Service
public class InviteLinkService {

    static final String ENTITY = "COMPANY_INVITE_LINK";

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 32;
    private static final Pattern TOKEN_FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final InviteLinkRepository repository;
    private final UserRepository users;
    private final CompanyPolicy policy;
    private final CompanyMemberService members;
    private final StoreService stores;
    private final StoreRepository storeRepository;
    private final AuditService audit;
    private final CompanyProperties properties;
    private final BlockVisibility blocks;
    private final Clock clock;
    private final String publicBaseUrl;

    public InviteLinkService(InviteLinkRepository repository, UserRepository users, CompanyPolicy policy,
                             CompanyMemberService members, StoreService stores, StoreRepository storeRepository,
                             AuditService audit, CompanyProperties properties, BlockVisibility blocks, Clock clock,
                             @Value("${app.public-base-url:}") String publicBaseUrl,
                             @Value("${app.base-url:}") String appBaseUrl) {
        this.repository = repository;
        this.users = users;
        this.policy = policy;
        this.members = members;
        this.stores = stores;
        this.storeRepository = storeRepository;
        this.audit = audit;
        this.properties = properties;
        this.blocks = blocks;
        this.clock = clock;
        this.publicBaseUrl = resolveBase(publicBaseUrl, appBaseUrl);
    }

    /**
     * Crée un lien (rôle {@code null} = voyageur). Société seulement (403), magasin selon le rôle (422 / 404), au plus
     * {@link CompanyProperties#maxActiveInviteLinks()} liens actifs (409). La ligne de la société est verrouillée
     * pendant le comptage : deux créations simultanées ne dépassent pas le plafond.
     */
    @Transactional
    public InviteLinkResponse create(UUID companyId, CompanyMemberRole roleOrNull, UUID storeIdOrNull) {
        CompanyMemberRole role = roleOrNull == null ? CompanyMemberRole.TRAVELER : roleOrNull;
        requireCompanyLocked(companyId);
        StoreEntity store = CompanyMemberService.storeMatchingRole(stores, companyId, role, storeIdOrNull);
        OffsetDateTime now = now();
        if (repository.countByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(companyId, now)
                >= properties.maxActiveInviteLinks()) {
            throw YadonyBusinessException.localized(HttpStatus.CONFLICT, "invite-link-limit-reached",
                    "problem.invite-link-limit-reached", properties.maxActiveInviteLinks());
        }
        String token = newToken();
        OffsetDateTime expiresAt = now.plusDays(properties.inviteLinkTtlDays());
        InviteLinkEntity link = repository.save(new InviteLinkEntity(companyId, role,
                store == null ? null : store.getId(), hash(token), expiresAt));
        Map<String, Object> payload = new HashMap<>();
        payload.put("role", role.name());
        payload.put("expiresAt", expiresAt.toString());
        if (store != null) {
            payload.put("storeId", store.getId().toString());
        }
        audit.log(ENTITY, link.getId(), "INVITE_LINK_CREATED", companyId, payload);
        return new InviteLinkResponse(publicBaseUrl + "/i/" + token, expiresAt, link.getId());
    }

    /** Aperçu d'un lien valide (connecté) ; 410 {@code invite-link-invalid} sinon, toujours la même réponse. */
    @Transactional(readOnly = true)
    public InviteLinkPreview preview(String token) {
        return findPreview(token).orElseThrow(InviteLinkService::invalid);
    }

    /** Aperçu d'un lien valide, vide sinon (page publique). */
    @Transactional(readOnly = true)
    public Optional<InviteLinkPreview> findPreview(String token) {
        if (!wellFormed(token)) {
            return Optional.empty();
        }
        return repository.findByTokenHash(hash(token)).flatMap(this::valid)
                .map(v -> new InviteLinkPreview(companyName(v.company()), v.link().getRole(),
                        v.store() == null ? null : v.store().getName()));
    }

    /**
     * Accepte un lien : verrou de la ligne, lien valide (410), pas sa propre société (422 {@code invite-self}), KYC
     * VERIFIED (422 {@code kyc-required}), pas déjà dans l'équipe avec ce rôle (409 {@code company-member-exists}).
     * Crée le lien d'équipe en {@code PENDING_CONFIRMATION} (la société est prévenue) puis consomme le lien.
     */
    @Transactional
    public void accept(UUID userId, String token) {
        if (!wellFormed(token)) {
            throw invalid();
        }
        InviteLinkEntity link = repository.findByTokenHashForUpdate(hash(token)).orElseThrow(InviteLinkService::invalid);
        valid(link).orElseThrow(InviteLinkService::invalid);
        UUID companyId = link.getCompanyId();
        if (companyId.equals(userId)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invite-self",
                    "problem.invite-self");
        }
        // Un blocage, dans un sens ou dans l'autre : le lien ne mène à rien pour cette personne.
        if (CompanyMemberService.blockedEitherWay(blocks, userId, companyId)) {
            throw invalid();
        }
        UserEntity user = users.findById(userId).orElseThrow(InviteLinkService::invalid);
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "kyc-required",
                    "problem.invite-link-kyc-required");
        }
        CompanyMemberEntity member = members.createPendingFromInviteLink(companyId, userId, link.getRole(),
                link.getStoreId(), link.getId());
        link.markUsed(userId, now());
        repository.save(link);
        Map<String, Object> payload = new HashMap<>();
        payload.put("companyId", companyId.toString());
        payload.put("role", link.getRole().name());
        if (member != null && member.getId() != null) {
            payload.put("memberLinkId", member.getId().toString());
        }
        audit.log(ENTITY, link.getId(), "INVITE_LINK_ACCEPTED", userId, payload);
    }

    /**
     * Refus par la personne invitée (correctifs app, point j). Un lien sert une seule fois : le refuser le révoque,
     * comme la révocation par la société ({@link #revokeIfOpen}, atomique face à une acceptation concurrente).
     * Idempotent et muet : un jeton mal formé, inconnu, ou un lien déjà utilisé, révoqué ou expiré ne change rien et
     * ne dit rien (204). Audit {@code INVITE_LINK_REFUSED} seulement quand le lien vient d'être révoqué, avec
     * l'identifiant du lien, jamais le jeton.
     */
    @Transactional
    public void refuse(UUID userId, String token) {
        if (!wellFormed(token)) {
            return;
        }
        repository.findByTokenHashForUpdate(hash(token))
                .filter(link -> link.isActive(now()))
                .filter(link -> revokeIfOpen(link, link.getCompanyId()))
                .ifPresent(link -> audit.log(ENTITY, link.getId(), "INVITE_LINK_REFUSED", userId,
                        Map.of("companyId", link.getCompanyId().toString(), "role", link.getRole().name())));
    }

    /** Révoque un lien de la société (404 {@code invite-link-not-found} sinon). Sans effet s'il n'est plus ouvert. */
    @Transactional
    public void revoke(UUID companyId, UUID linkId) {
        InviteLinkEntity link = repository.findByIdAndCompanyId(linkId, companyId)
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "invite-link-not-found",
                        "problem.invite-link-not-found"));
        // Déjà utilisé ou révoqué (y compris par une acceptation concurrente) : 204 sans effet, sans audit.
        if (revokeIfOpen(link, companyId)) {
            audit.log(ENTITY, link.getId(), "INVITE_LINK_REVOKED", companyId, Map.of("role", link.getRole().name()));
        }
    }

    /** Liens actifs de la société, du plus récent au plus ancien : rôle, magasin, dates. Jamais le jeton. */
    @Transactional(readOnly = true)
    public List<ActiveInviteLinkResponse> listActive(UUID companyId) {
        if (!policy.isCompany(companyId)) {
            throw companyRequired();
        }
        List<InviteLinkEntity> links = repository
                .findByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(companyId, now());
        Map<UUID, StoreEntity> stores = CompanyMemberService.storesById(storeRepository,
                links.stream().map(InviteLinkEntity::getStoreId).toList());
        return links.stream()
                .map(l -> new ActiveInviteLinkResponse(l.getId(), l.getRole().name(), l.getStoreId(),
                        CompanyMemberService.storeName(stores, l.getStoreId()),
                        l.getCreatedAt() == null ? null : l.getCreatedAt().atOffset(ZoneOffset.UTC),
                        l.getExpiresAt()))
                .toList();
    }

    /** Le magasin est archivé : ses liens encore ouverts sont révoqués (audités, cause STORE_ARCHIVED). */
    @Transactional
    public void revokeLinksOfArchivedStore(UUID companyId, UUID storeId) {
        for (InviteLinkEntity link : repository.findByStoreIdAndUsedAtIsNullAndRevokedAtIsNull(storeId)) {
            if (!link.getCompanyId().equals(companyId) || !revokeIfOpen(link, companyId)) {
                continue;
            }
            audit.log(ENTITY, link.getId(), "INVITE_LINK_REVOKED", companyId,
                    Map.of("role", link.getRole().name(), "storeId", storeId.toString(), "cause", "STORE_ARCHIVED"));
        }
    }

    /** Révocation atomique (voir {@link InviteLinkRepository#revokeIfOpen}) ; vrai si elle a eu lieu. */
    private boolean revokeIfOpen(InviteLinkEntity link, UUID companyId) {
        OffsetDateTime now = now();
        return repository.revokeIfOpen(link.getId(), companyId, now, now.toLocalDateTime()) == 1;
    }

    // ── Validité ────────────────────────────────────────────────────────────────

    private record Valid(InviteLinkEntity link, UserEntity company, StoreEntity store) {}

    /**
     * Lien actif d'une société qui en est toujours une ; pour un magasinier, magasin ACTIVE de cette société.
     * Sinon vide : l'appelant répond comme pour un lien inconnu.
     */
    private Optional<Valid> valid(InviteLinkEntity link) {
        if (!link.isActive(now())) {
            return Optional.empty();
        }
        Optional<UserEntity> company = users.findById(link.getCompanyId()).filter(policy::isCompany);
        if (company.isEmpty()) {
            return Optional.empty();
        }
        StoreEntity store = null;
        if (link.getRole() == CompanyMemberRole.STOREKEEPER) {
            store = link.getStoreId() == null ? null : storeRepository.findById(link.getStoreId())
                    .filter(s -> s.getStatus() == StoreStatus.ACTIVE)
                    .filter(s -> s.getCompanyId().equals(link.getCompanyId()))
                    .orElse(null);
            if (store == null) {
                return Optional.empty();
            }
        }
        return Optional.of(new Valid(link, company.get(), store));
    }

    private void requireCompanyLocked(UUID companyId) {
        users.lockForUpdate(companyId);
        UserEntity company = users.findById(companyId).orElseThrow(InviteLinkService::companyRequired);
        if (!policy.isCompany(company)) {
            throw companyRequired();
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }

    // ── Jeton ───────────────────────────────────────────────────────────────────

    private static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean wellFormed(String token) {
        return token != null && TOKEN_FORMAT.matcher(token).matches();
    }

    /** SHA-256 du jeton, en hexadécimal minuscule (64 caractères). */
    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
    }

    // ── Divers ──────────────────────────────────────────────────────────────────

    private static String companyName(UserEntity company) {
        return CompanyPolicy.companyName(company, company.getUsername());
    }

    /**
     * Base publique : {@code app.public-base-url}, sinon {@code app.base-url} + {@code /api/v1}, sinon l'origine
     * locale. Même repli que {@code PublicAnnouncementPageController} : une variable d'environnement définie mais
     * vide n'active pas le défaut YAML.
     */
    static String resolveBase(String publicBaseUrl, String appBaseUrl) {
        String base;
        if (publicBaseUrl != null && !publicBaseUrl.isBlank()) {
            base = publicBaseUrl.trim();
        } else if (appBaseUrl != null && !appBaseUrl.isBlank()) {
            base = stripSlash(appBaseUrl.trim()) + "/api/v1";
        } else {
            base = "http://localhost:8080/api/v1";
        }
        return stripSlash(base);
    }

    private static String stripSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    static YadonyBusinessException invalid() {
        return YadonyBusinessException.localized(HttpStatus.GONE, "invite-link-invalid", "problem.invite-link-invalid");
    }

    private static YadonyBusinessException companyRequired() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "company-required",
                "problem.company-required");
    }
}

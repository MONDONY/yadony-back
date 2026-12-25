package com.yadony.api.promo;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Validation et rachat des codes promo.
 * Appelé par {@link com.yadony.api.common.CommissionRateResolver} (source unique du taux effectif).
 */
@Service
public class PromoService {

    private static final Logger log = LoggerFactory.getLogger(PromoService.class);
    /** Sans 0/O ni 1/I : le code se recopie à la main. */
    private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int PERSONAL_SUFFIX_LENGTH = 4;
    private static final int PERSONAL_PREFIX_LETTERS = 4;
    private static final int MAX_CODE_ATTEMPTS = 10;
    private static final int WELCOME_MIN_LETTERS = 2;
    private static final int WELCOME_MAX_LETTERS = 10;
    private static final String WELCOME_FALLBACK_PREFIX = "YADO";

    private final SecureRandom random = new SecureRandom();

    private final PromoCodeRepository promoCodeRepository;
    private final PromoRedemptionRepository redemptionRepository;
    private final AuditService auditService;
    private final PromoCodeWriter promoCodeWriter;

    public PromoService(PromoCodeRepository promoCodeRepository,
                        PromoRedemptionRepository redemptionRepository,
                        AuditService auditService,
                        PromoCodeWriter promoCodeWriter) {
        this.promoCodeWriter = promoCodeWriter;
        this.promoCodeRepository = promoCodeRepository;
        this.redemptionRepository = redemptionRepository;
        this.auditService = auditService;
    }

    /**
     * Valide un code promo et retourne la remise qu'il porte.
     * Lève une {@link YadonyBusinessException} si le code est invalide pour l'utilisateur donné.
     * Un code personnel ({@code owner_user_id} renseigné) n'est valable que pour son
     * propriétaire : {@code promo-not-owner} (422) pour tout autre compte.
     *
     * @param code   Code promo brut (insensible à la casse).
     * @param userId ID de l'utilisateur qui soumet le code (expéditeur au checkout).
     * @param target Rôle de l'utilisateur (SENDER ou TRAVELER) pour vérifier la cible du promo.
     */
    public PromoDiscount validateAndGetDiscount(String code, UUID userId, PromoCodeTarget target) {
        if (code == null || code.isBlank()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-not-found", "problem.promo-not-found");
        }
        PromoCodeEntity promo = promoCodeRepository.findByCode(code.toUpperCase())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "promo-not-found", "problem.promo-not-found.with-code", code.toUpperCase()));

        assertOwner(promo, userId);

        if (promo.getStatus() != PromoCodeStatus.ACTIVE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-expired", "problem.promo-expired.inactive");
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (promo.getValidFrom() != null && now.isBefore(promo.getValidFrom())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-expired", "problem.promo-expired.not-yet-valid");
        }
        if (promo.getValidTo() != null && now.isAfter(promo.getValidTo())) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-expired", "problem.promo-expired");
        }

        if (promo.getMaxRedemptions() != null && promo.getRedeemedCount() >= promo.getMaxRedemptions()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-limit-reached", "problem.promo-limit-reached.exhausted");
        }

        if (promo.getTarget() != PromoCodeTarget.ANY && promo.getTarget() != target) {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "promo-not-eligible", "problem.promo-not-eligible");
        }

        long userRedemptions = redemptionRepository.countByPromoCodeIdAndUserIdAndReleasedAtIsNull(
                promo.getId(), userId);
        if (userRedemptions >= promo.getPerUserLimit()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-limit-reached", "problem.promo-limit-reached");
        }

        return promo.toDiscount();
    }

    /**
     * Remise d'un code DÉJÀ racheté (id figé sur le bid), lue sans aucun contrôle de statut, de
     * dates ni de limites : ce code est consommé, le revalider échouerait sur sa propre
     * utilisation ({@code promo-limit-reached}) et ferait perdre la remise accordée. Lecture
     * seule. Vide si le code n'existe plus (supprimé logiquement depuis).
     */
    @Transactional(readOnly = true)
    public java.util.Optional<PromoDiscount> discountOfRedeemed(UUID promoCodeId) {
        return promoCodeRepository.findById(promoCodeId).map(PromoCodeEntity::toDiscount);
    }

    /**
     * Enregistre l'utilisation du promo et incrémente le compteur global.
     * Idempotent : si la rédemption (promoCodeId, bidId) existe déjà, retourne sans double-décompte.
     *
     * <p>Les limites {@code per_user_limit} et {@code max_redemptions} sont REVÉRIFIÉES sous le
     * verrou pessimiste de la ligne {@code promo_codes} : {@link #validateAndGetDiscount} les lit
     * sans verrou, si bien que deux paiements concurrents du même code pouvaient tous deux
     * passer la validation puis tous deux racheter. Si la limite est atteinte à ce moment,
     * lève {@code promo-limit-reached} (422), et {@code promo-expired} (422) s'il a été désactivé
     * depuis sa validation — à appeler AVANT que l'argent ne bouge (carte :
     * avant la création du PaymentIntent ; mobile money : avant le dépôt).
     */
    @Transactional
    public PromoRedemptionEntity redeem(String code, UUID userId, UUID bidId, BigDecimal appliedRate) {
        return doRedeem(code, userId, bidId, appliedRate, true);
    }

    /**
     * Enregistre le rachat d'une remise DÉJÀ accordée — l'argent a été prélevé au taux réduit
     * (commission espèces débitée, séquestre de négociation capturé) : refuser à ce stade
     * laisserait la remise accordée sans trace, ou annulerait une transaction dont l'effet
     * externe (Stripe) ne s'annule pas. Les limites sont relues sous verrou mais un
     * dépassement est journalisé (log + audit {@code overLimit}) au lieu d'être levé.
     * L'appelant qui le peut contrôle les limites AVANT de prélever via
     * {@link #lockForRedemption}.
     *
     * @return la rédemption, ou {@code null} si le code n'existe plus (supprimé entre-temps).
     */
    @Transactional
    public PromoRedemptionEntity recordGrantedRedemption(String code, UUID userId, UUID bidId,
                                                         BigDecimal appliedRate) {
        return doRedeem(code, userId, bidId, appliedRate, false);
    }

    /**
     * Verrouille la ligne du code (jusqu'à la fin de la transaction appelante) et vérifie que
     * {@code userId} peut encore le racheter pour {@code bidId}, sans rien écrire. Permet de
     * refuser proprement AVANT tout prélèvement, puis d'enregistrer le rachat après le
     * prélèvement dans la même transaction sans qu'un rachat concurrent ne s'intercale.
     *
     * <p>Un code déjà rattaché à CE colis par un essai resté sans prélèvement (portefeuille insuffisant, carte
     * refusée, 3DS abandonnée) reste admis même désactivé depuis : sa remise est dans le prix annoncé, et la refuser
     * rendrait le colis inacceptable pour toujours. Les limites, elles, valent toujours.
     *
     * @return l'identifiant du code promo.
     * @throws YadonyBusinessException {@code promo-limit-reached} (422) si une limite est atteinte,
     *                                 {@code promo-expired} (422) si le code vient d'être désactivé,
     *                                 {@code promo-not-found} (404) si le code n'existe plus.
     */
    @Transactional
    public UUID lockForRedemption(String code, UUID userId, UUID bidId) {
        PromoCodeEntity promo = findOrThrow(code);
        assertOwner(promo, userId);
        PromoCodeEntity locked = promoCodeRepository.findByIdForUpdate(promo.getId()).orElseThrow();
        PromoCodeStatus status = refreshStatus(locked);
        if (!redemptionRepository.existsByPromoCodeIdAndBidIdAndReleasedAtIsNull(locked.getId(), bidId)) {
            if (!redemptionRepository.isAttachedToBid(locked.getId(), bidId)) {
                requireActive(status);
            }
            String exceeded = exceededLimit(locked, userId);
            if (exceeded != null) {
                throw limitReached(exceeded);
            }
        }
        return locked.getId();
    }

    private PromoRedemptionEntity doRedeem(String code, UUID userId, UUID bidId, BigDecimal appliedRate,
                                           boolean enforceLimits) {
        PromoCodeEntity promo;
        if (enforceLimits) {
            promo = promoCodeRepository.findByCode(code.toUpperCase()).orElseThrow();
            assertOwner(promo, userId);
        } else {
            promo = promoCodeRepository.findByCode(code.toUpperCase()).orElse(null);
            if (promo == null) {
                log.error("Promo code {} introuvable : rachat du bid {} non enregistré (remise déjà accordée)",
                        code, bidId);
                return null;
            }
        }

        if (redemptionRepository.existsByPromoCodeIdAndBidIdAndReleasedAtIsNull(promo.getId(), bidId)) {
            log.info("Promo code {} already redeemed for bid {} (idempotent skip)", code, bidId);
            return redemptionRepository.findByPromoCodeIdAndBidId(promo.getId(), bidId).orElseThrow();
        }

        // Verrou pessimiste : sérialise les rachats d'un même code. Tout ce qui suit relit la
        // base sous ce verrou (READ COMMITTED : chaque requête voit ce qui a été validé avant).
        PromoCodeEntity locked = promoCodeRepository.findByIdForUpdate(promo.getId()).orElseThrow();
        // Double acceptation concurrente du même bid : la première a pu valider entre-temps.
        // Lu en base (requête scalaire) : une ligne libérée chargée avant le verrou serait périmée.
        if (redemptionRepository.existsByPromoCodeIdAndBidIdAndReleasedAtIsNull(locked.getId(), bidId)) {
            log.info("Promo code {} redeemed concurrently for bid {} (idempotent skip)", code, bidId);
            return redemptionRepository.findByPromoCodeIdAndBidId(locked.getId(), bidId).orElseThrow();
        }

        PromoCodeStatus status = refreshStatus(locked);
        if (enforceLimits) {
            requireActive(status);
        }
        String exceeded = exceededLimit(locked, userId);
        if (exceeded != null) {
            if (enforceLimits) {
                throw limitReached(exceeded);
            }
            log.warn("Promo code {} : limite {} dépassée pour le bid {} — remise déjà accordée, rachat enregistré",
                    code, exceeded, bidId);
        }

        // Compteur relu en base sous verrou : l'entité gérée peut être celle chargée AVANT
        // le verrou (findByCode, validateAndGetDiscount) et porter un compteur périmé.
        int freshCount = promoCodeRepository.findRedeemedCountById(locked.getId());
        locked.setRedeemedCount(freshCount + 1);
        promoCodeRepository.save(locked);

        // Une ligne libérée pour ce bid est réactivée : UNIQUE(promo_code_id, bid_id) interdit
        // d'en créer une seconde, et la ligne d'origine garde son identifiant.
        PromoRedemptionEntity released = redemptionRepository
                .findByPromoCodeIdAndBidId(locked.getId(), bidId).orElse(null);
        PromoRedemptionEntity redemption = released != null ? released : new PromoRedemptionEntity();
        redemption.setPromoCodeId(promo.getId());
        redemption.setUserId(userId);
        redemption.setBidId(bidId);
        redemption.setAppliedRate(appliedRate);
        redemption.setRedeemedAt(LocalDateTime.now(ZoneOffset.UTC));
        redemption.setReleasedAt(null);
        redemption.setReleaseReason(null);
        PromoRedemptionEntity saved = redemptionRepository.save(redemption);

        Map<String, Object> details = new java.util.LinkedHashMap<>();
        details.put("code", code.toUpperCase());
        details.put("bidId", bidId.toString());
        details.put("rate", appliedRate.toPlainString());
        if (exceeded != null) {
            details.put("overLimit", exceeded);
        }
        if (released != null) {
            details.put("reactivated", true);
        }
        auditService.log("PROMO", promo.getId(), "PROMO_CODE_REDEEMED", userId, details);

        return saved;
    }

    /**
     * Rend le(s) code(s) promo utilisé(s) pour {@code bidId} : l'envoi s'est terminé sans
     * livraison et Yadony ne conserve pas la commission remisée (la décision appartient à
     * l'appelant, {@link PromoReleaseListener}). Chaque rachat actif du bid est marqué libéré,
     * ne compte plus dans {@code per_user_limit}, et {@code redeemed_count} est décrémenté
     * (plancher 0) sous le même verrou pessimiste que {@link #redeem}.
     *
     * <p>Idempotent : la libération passe par une mise à jour conditionnelle
     * ({@code released_at IS NULL}) ; un événement rejoué ou concurrent ne décrémente pas deux
     * fois. Sans rachat actif (bid sans code, jamais racheté, déjà libéré) : no-op.
     *
     * <p>{@code REQUIRES_NEW} : appelé depuis un écouteur {@code AFTER_COMMIT}, où une
     * transaction {@code REQUIRED} rejoindrait celle, déjà validée, de l'émetteur et
     * n'écrirait rien.
     *
     * @return le nombre de rachats libérés par CET appel.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int releaseForBid(UUID bidId, String reason) {
        return doRelease(bidId, reason);
    }

    /**
     * Même libération, dans la transaction de l'appelant : l'expéditeur change ou retire son code avant de payer.
     * Si le nouveau prix échoue (Stripe, code refusé), l'ancien rachat est rétabli avec le reste.
     */
    @Transactional
    public int releaseForPromoChange(UUID bidId) {
        return doRelease(bidId, "PROMO_CHANGED");
    }

    private int doRelease(UUID bidId, String reason) {
        int releasedCount = 0;
        for (PromoRedemptionEntity redemption : redemptionRepository.findByBidIdAndReleasedAtIsNull(bidId)) {
            PromoCodeEntity locked = promoCodeRepository.findByIdForUpdate(redemption.getPromoCodeId())
                    .orElse(null);
            if (locked == null) {
                // Code supprimé (soft delete) entre-temps : plus de limite à rendre.
                log.warn("Promo code {} introuvable : rachat du bid {} non libéré",
                        redemption.getPromoCodeId(), bidId);
                continue;
            }
            if (redemptionRepository.markReleasedIfActive(redemption.getId(),
                    OffsetDateTime.now(ZoneOffset.UTC), reason) == 0) {
                log.info("Rachat promo {} du bid {} déjà libéré (idempotent skip)", redemption.getId(), bidId);
                continue;
            }
            int freshCount = promoCodeRepository.findRedeemedCountById(locked.getId());
            locked.setRedeemedCount(Math.max(0, freshCount - 1));
            promoCodeRepository.save(locked);

            Map<String, Object> details = new java.util.LinkedHashMap<>();
            details.put("code", locked.getCode());
            details.put("bidId", bidId.toString());
            details.put("redemptionId", redemption.getId().toString());
            details.put("reason", reason);
            if (freshCount <= 0) {
                details.put("counterFloor", true);
            }
            auditService.log("PROMO", locked.getId(), "PROMO_CODE_RELEASED", redemption.getUserId(), details);
            log.info("Promo code {} libéré pour le bid {} ({})", locked.getCode(), bidId, reason);
            releasedCount++;
        }
        return releasedCount;
    }

    /**
     * Désactive un code pour de bon, qu'il ait servi ou non. Un envoi qui l'utilise déjà garde sa remise
     * ({@link #discountOfRedeemed} et le rachat enregistré ne lisent pas le statut) ; si cet envoi est annulé plus
     * tard, {@link #releaseForBid} rend le rachat sans ranimer le code. Sans effet s'il n'est plus actif.
     *
     * <p>Compte comme un usage : un rachat écrit, ou un rattachement à un colis non terminé. Un colis espèces en
     * attente peut en effet encore s'accepter avec la remise de son code ({@link #lockForRedemption}). Rattaché
     * seulement à des colis terminés (annulés, refusés, livrés), le code n'a plus rien à servir : inutilisé.
     *
     * @return vrai si le code vient d'être désactivé ET ne servait, ni ne pouvait encore servir, à aucun envoi
     */
    @Transactional
    public boolean disable(UUID promoCodeId, String reason) {
        PromoCodeEntity locked = promoCodeRepository.findByIdForUpdate(promoCodeId).orElse(null);
        if (locked == null || refreshStatus(locked) != PromoCodeStatus.ACTIVE) {
            return false;
        }
        boolean inUse = promoCodeRepository.findRedeemedCountById(promoCodeId) > 0
                || redemptionRepository.isAttachedToUnfinishedBid(promoCodeId);
        locked.setStatus(PromoCodeStatus.DISABLED);
        promoCodeRepository.save(locked);
        auditService.log("PROMO", promoCodeId, "PROMO_CODE_DISABLED", locked.getOwnerUserId(),
                Map.of("code", locked.getCode(), "reason", reason, "inUse", inUse));
        return !inUse;
    }

    /**
     * Remet sur l'entité le statut relu en base, à appeler sous le verrou : elle a pu être chargée avant lui, et
     * l'enregistrer telle quelle ranimerait un code désactivé entre-temps.
     */
    private PromoCodeStatus refreshStatus(PromoCodeEntity locked) {
        PromoCodeStatus fresh = promoCodeRepository.findStatusById(locked.getId()).orElse(locked.getStatus());
        locked.setStatus(fresh);
        return fresh;
    }

    /** Refus d'un NOUVEAU rachat sur un code désactivé après sa validation. */
    private static void requireActive(PromoCodeStatus status) {
        if (status != PromoCodeStatus.ACTIVE) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-expired",
                    "problem.promo-expired.inactive");
        }
    }

    /**
     * Limite atteinte pour un NOUVEAU rachat de {@code userId}, lue en base sous le verrou
     * déjà pris par l'appelant : {@code "max_redemptions"}, {@code "per_user_limit"} ou
     * {@code null} si le rachat est permis.
     */
    private String exceededLimit(PromoCodeEntity locked, UUID userId) {
        if (locked.getMaxRedemptions() != null
                && promoCodeRepository.findRedeemedCountById(locked.getId()) >= locked.getMaxRedemptions()) {
            return "max_redemptions";
        }
        if (redemptionRepository.countByPromoCodeIdAndUserIdAndReleasedAtIsNull(locked.getId(), userId)
                >= locked.getPerUserLimit()) {
            return "per_user_limit";
        }
        return null;
    }

    /**
     * Crée un code promo personnel, réservé à {@code ownerUserId} : usage unique, côté
     * expéditeur, remise en pourcentage du prix payé ({@link PromoDiscountKind#PRICE_PERCENT})
     * ou des frais Yadony ({@link PromoDiscountKind#COMMISSION_PERCENT}).
     *
     * @param codePrefix préfixe lisible (ex. {@code MERCI-ABOU}) ; un suffixe aléatoire de
     *                   4 caractères garantit l'unicité ({@code MERCI-ABOU-7K2F}).
     * @param discount   remise et son sens ; {@code value()} en fraction (0.05 = 5 %).
     * @param validTo    fin de validité (UTC).
     * @param origin     origine du code (récompense de parrainage, bienvenue du filleul…).
     */
    @Transactional
    public PromoCodeEntity createPersonalCode(UUID ownerUserId, String codePrefix, PromoDiscount discount,
                                              LocalDateTime validTo, PromoCodeOrigin origin) {
        return savePersonalCode(ownerUserId, uniquePersonalCode(codePrefix), discount, validTo, origin);
    }

    /** Préfixe d'un code personnel : {@code MERCI-ABOU}, jusqu'à 4 lettres du prénom sans accents, {@code YADO} sans prénom. */
    public static String personalCodePrefix(String label, String firstName) {
        String letters = lettersOf(firstName);
        if (letters.isEmpty()) {
            letters = WELCOME_FALLBACK_PREFIX;
        }
        return label + "-" + letters.substring(0, Math.min(PERSONAL_PREFIX_LETTERS, letters.length()));
    }

    /** Lettres A-Z du prénom, sans accents. */
    private static String lettersOf(String firstName) {
        return Normalizer.normalize(firstName == null ? "" : firstName, Normalizer.Form.NFD)
                .replaceAll("[^A-Za-z]", "")
                .toUpperCase(Locale.ROOT);
    }

    /**
     * Code de bienvenue du filleul : {@code PRENOM05} (lettres A-Z du prénom sans accents,
     * 10 maximum, suffixe = la remise en points de pourcentage sur au moins 2 chiffres :
     * {@code 05}, {@code 80}, {@code 100}). Repli sur {@code YADO-XXXX} quand le prénom donne moins
     * de 2 lettres ou que le code est déjà pris (lignes supprimées comprises).
     */
    @Transactional
    public PromoCodeEntity createReferralWelcomeCode(UUID refereeUserId, String firstName, PromoDiscount discount,
                                                     LocalDateTime validTo) {
        String letters = lettersOf(firstName);
        if (letters.length() >= WELCOME_MIN_LETTERS) {
            String candidate = letters.substring(0, Math.min(WELCOME_MAX_LETTERS, letters.length())) + welcomeSuffix(discount);
            if (!promoCodeRepository.existsByCodeIncludingDeleted(candidate)) {
                PromoCodeEntity promo = newPersonalCode(refereeUserId, candidate, discount, validTo,
                        PromoCodeOrigin.REFERRAL_WELCOME);
                try {
                    // Transaction à part : un doublon concurrent (UNIQUE sur code) ne doit pas
                    // abîmer la transaction du rachat.
                    return audited(promoCodeWriter.insertNow(promo), refereeUserId, discount, validTo);
                } catch (DataIntegrityViolationException e) {
                    log.info("Code de bienvenue {} déjà pris, repli sur un code aléatoire", candidate);
                }
            }
        }
        return savePersonalCode(refereeUserId, uniquePersonalCode(WELCOME_FALLBACK_PREFIX), discount, validTo,
                PromoCodeOrigin.REFERRAL_WELCOME);
    }

    /** Remise en points de pourcentage, sur au moins 2 chiffres ({@code 0.05} donne {@code 05}). */
    private static String welcomeSuffix(PromoDiscount discount) {
        int points = discount.value().movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValueExact();
        return String.format("%02d", points);
    }

    private PromoCodeEntity newPersonalCode(UUID ownerUserId, String code, PromoDiscount discount,
                                            LocalDateTime validTo, PromoCodeOrigin origin) {
        PromoCodeEntity promo = new PromoCodeEntity();
        promo.setCode(code);
        promo.setRate(discount.value());
        promo.setDiscountKind(discount.kind());
        promo.setOwnerUserId(ownerUserId);
        promo.setTarget(PromoCodeTarget.SENDER);
        promo.setValidFrom(LocalDateTime.now(ZoneOffset.UTC));
        promo.setValidTo(validTo);
        promo.setMaxRedemptions(1);
        promo.setPerUserLimit(1);
        promo.setStatus(PromoCodeStatus.ACTIVE);
        promo.setOrigin(origin);
        return promo;
    }

    private PromoCodeEntity savePersonalCode(UUID ownerUserId, String code, PromoDiscount discount,
                                             LocalDateTime validTo, PromoCodeOrigin origin) {
        return audited(promoCodeRepository.save(newPersonalCode(ownerUserId, code, discount, validTo, origin)),
                ownerUserId, discount, validTo);
    }

    private PromoCodeEntity audited(PromoCodeEntity saved, UUID ownerUserId, PromoDiscount discount,
                                    LocalDateTime validTo) {
        Map<String, Object> details = new java.util.LinkedHashMap<>();
        details.put("code", saved.getCode());
        details.put("origin", saved.getOrigin().name());
        details.put("percent", discount.value().toPlainString());
        details.put("discountKind", discount.kind().name());
        details.put("validTo", validTo.toString());
        auditService.log("PROMO", saved.getId(), "PROMO_PERSONAL_CODE_CREATED", ownerUserId, details);
        return saved;
    }

    /** Codes promo par identifiant (codes supprimés exclus). */
    @Transactional(readOnly = true)
    public List<PromoCodeEntity> findAllByIds(Collection<UUID> ids) {
        return ids.isEmpty() ? List.of() : promoCodeRepository.findAllById(ids);
    }

    private String uniquePersonalCode(String codePrefix) {
        for (int attempt = 0; attempt < MAX_CODE_ATTEMPTS; attempt++) {
            StringBuilder candidate = new StringBuilder(codePrefix).append('-');
            for (int i = 0; i < PERSONAL_SUFFIX_LENGTH; i++) {
                candidate.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
            }
            String code = candidate.toString();
            if (!promoCodeRepository.existsByCodeIncludingDeleted(code)) {
                return code;
            }
        }
        throw new IllegalStateException("Impossible de générer un code promo personnel unique pour " + codePrefix);
    }

    /** Un code personnel ne sert qu'à son propriétaire. */
    private static void assertOwner(PromoCodeEntity promo, UUID userId) {
        if (promo.getOwnerUserId() != null && !promo.getOwnerUserId().equals(userId)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-not-owner", "problem.promo-not-owner");
        }
    }

    private PromoCodeEntity findOrThrow(String code) {
        return promoCodeRepository.findByCode(code.toUpperCase())
                .orElseThrow(() -> YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "promo-not-found", "problem.promo-not-found.with-code", code.toUpperCase()));
    }

    private static YadonyBusinessException limitReached(String exceeded) {
        String key = "per_user_limit".equals(exceeded)
                ? "problem.promo-limit-reached"
                : "problem.promo-limit-reached.exhausted";
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "promo-limit-reached", key);
    }
}

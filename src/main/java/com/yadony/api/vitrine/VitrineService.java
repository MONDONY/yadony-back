package com.yadony.api.vitrine;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.media.MediaPurpose;
import com.yadony.api.vitrine.dto.VitrineResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

/**
 * Vitrine du GP Pro, côté propriétaire : lecture, envoi d'une affiche (vérifiée par l'équipe avant publication) et
 * phrase d'accroche. Réservé aux GP Pro (403 {@code vitrine-gp-pro-only}).
 */
@Service
public class VitrineService {

    public static final String POSTER_PREFIX = "posters/";
    static final long MAX_FILE_SIZE = 5L * 1024 * 1024;
    static final BigDecimal DEFAULT_FOCAL_Y = new BigDecimal("0.500");

    private final UserRepository users;
    private final VitrinePosterRepository posters;
    private final StorageService storage;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public VitrineService(UserRepository users, VitrinePosterRepository posters, StorageService storage,
                          AuditService audit, TransactionTemplate tx) {
        this.users = users;
        this.posters = posters;
        this.storage = storage;
        this.audit = audit;
        this.tx = tx;
    }

    @Transactional(readOnly = true)
    public VitrineResponse view(String firebaseUid) {
        return viewOf(gpProUser(firebaseUid));
    }

    /**
     * Volontairement NON transactionnelle, comme l'avatar : {@code storeImage} réserve le quota par un
     * {@code saveAndFlush} qui doit être commité tout de suite. L'enregistrement de l'affiche passe ensuite dans
     * sa propre transaction ; s'il échoue, l'image tout juste stockée est supprimée.
     */
    public VitrineResponse submitPoster(String firebaseUid, MultipartFile file, Double focalY) {
        UserEntity user = gpProUser(firebaseUid);
        if (file == null || file.isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.BAD_REQUEST, "file-missing", "problem.file-missing");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw YadonyBusinessException.localized(HttpStatus.PAYLOAD_TOO_LARGE, "file-too-large",
                    "problem.file-too-large.upload");
        }
        BigDecimal focal = focal(focalY);
        UUID userId = user.getId();
        String key = storage.storeImage(file, StorageService.MediaUpload.of(
                POSTER_PREFIX + userId + "/", userId, MediaPurpose.VITRINE_POSTER));
        String replacedKey;
        try {
            replacedKey = tx.execute(status -> savePending(userId, key, focal));
        } catch (RuntimeException e) {
            storage.deleteQuietly(key);
            throw e;
        }
        // L'ancienne affiche en attente n'est plus montrée à personne : son image part une fois la nouvelle commitée.
        if (replacedKey != null && !replacedKey.equals(key)) {
            storage.deleteQuietly(replacedKey);
        }
        return view(firebaseUid);
    }

    @Transactional
    public VitrineResponse updateTagline(String firebaseUid, String rawTagline) {
        UserEntity user = gpProUser(firebaseUid);
        String tagline = TaglinePolicy.normalize(rawTagline);
        user.setTagline(tagline);
        users.save(user);
        // La phrase est publique, mais le journal est immuable : on n'y garde que le fait.
        audit.log("USER", user.getId(), "VITRINE_TAGLINE_UPDATED", user.getId(), Map.of("cleared", tagline == null));
        return viewOf(user);
    }

    /** Pose la nouvelle affiche en attente. Renvoie la clé de l'affiche en attente qu'elle remplace, ou null. */
    private String savePending(UUID userId, String key, BigDecimal focal) {
        UserEntity locked = users.findByIdForUpdate(userId).orElseThrow(VitrineService::notFound);
        // Le badge a pu être retiré pendant l'envoi de l'image.
        if (!locked.isGpPro()) {
            throw gpProOnly();
        }
        String replacedKey = posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.PENDING)
                .map(VitrinePosterEntity::getStorageKey).orElse(null);
        // Avant l'insertion : l'index unique partiel refuse deux affiches en attente.
        posters.replace(userId, VitrinePosterStatus.PENDING, LocalDateTime.now(ZoneOffset.UTC));
        VitrinePosterEntity poster = new VitrinePosterEntity();
        poster.setUserId(userId);
        poster.setStorageKey(key);
        poster.setFocalY(focal);
        poster.setStatus(VitrinePosterStatus.PENDING);
        poster = posters.save(poster);
        audit.log("VITRINE_POSTER", poster.getId(), "VITRINE_POSTER_SUBMITTED", userId,
                Map.of("focalY", focal.toPlainString()));
        return replacedKey;
    }

    private VitrineResponse viewOf(UserEntity user) {
        UUID userId = user.getId();
        VitrinePosterEntity live = posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.APPROVED)
                .orElse(null);
        VitrinePosterEntity pending = posters.findFirstByUserIdAndStatus(userId, VitrinePosterStatus.PENDING)
                .orElse(null);
        VitrinePosterEntity rejected = pending != null ? null
                : posters.findFirstByUserIdAndStatusOrderByReviewedAtDesc(userId, VitrinePosterStatus.REJECTED)
                        .filter(r -> isNewerThan(r, live))
                        .orElse(null);
        return new VitrineResponse(
                user.getTagline(),
                live == null ? null : new VitrineResponse.LivePoster(url(live), live.getFocalY().doubleValue()),
                pending == null ? null : new VitrineResponse.PendingPoster(url(pending),
                        pending.getFocalY().doubleValue(), pending.getCreatedAt()),
                rejected == null ? null : new VitrineResponse.RejectedPoster(rejected.getRejectReason(),
                        rejected.getReviewedAt()));
    }

    /** Un refus ne se montre que s'il est plus récent que l'affiche en ligne. */
    private static boolean isNewerThan(VitrinePosterEntity rejected, VitrinePosterEntity live) {
        if (live == null || live.getReviewedAt() == null) {
            return true;
        }
        return rejected.getReviewedAt() != null && rejected.getReviewedAt().isAfter(live.getReviewedAt());
    }

    private String url(VitrinePosterEntity poster) {
        return storage.avatarUrl(poster.getStorageKey());
    }

    /** Cadrage vertical entre 0 (haut) et 1 (bas), au millième ; centré s'il n'est pas donné. */
    private static BigDecimal focal(Double focalY) {
        if (focalY == null) {
            return DEFAULT_FOCAL_Y;
        }
        if (focalY.isNaN() || focalY < 0 || focalY > 1) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "vitrine-focal-y-invalid",
                    "problem.vitrine-focal-y-invalid");
        }
        return BigDecimal.valueOf(focalY).setScale(3, RoundingMode.HALF_UP);
    }

    private UserEntity gpProUser(String firebaseUid) {
        UserEntity user = users.findByFirebaseUid(firebaseUid).orElseThrow(VitrineService::notFound);
        if (!user.isGpPro()) {
            throw gpProOnly();
        }
        return user;
    }

    private static YadonyBusinessException gpProOnly() {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "vitrine-gp-pro-only",
                "problem.vitrine-gp-pro-only");
    }

    private static YadonyBusinessException notFound() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "user-not-found", "problem.user-not-found");
    }
}

package com.yadony.api.rewards.wheel;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.rewards.WheelPersonalData;
import com.yadony.api.common.rewards.WheelPersonalDataSource;
import com.yadony.api.common.rewards.WheelReminderPreference;
import com.yadony.api.promo.PromoCodeEntity;
import com.yadony.api.promo.PromoService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Ce que la roue garde sur une personne : export et effacement à la suppression du compte.
 *
 * <p>{@link PromoService} est injecté directement, même exception que {@link WheelObjectiveService} : les codes et les
 * séries doivent changer ensemble. Chaque date est relue par le chemin qui l'a écrite :
 * JDBC pour les fenêtres ({@link WheelDisplayService}), Hibernate pour le reste.
 */
@Service
public class WheelPersonalDataService implements WheelPersonalDataSource {

    /** Motif au journal du code désactivé. */
    private static final String ACCOUNT_DELETED = "ACCOUNT_DELETED";

    private record DisplayState(int laterStreak, LocalDateTime pausedUntil) {
    }

    private final WheelSeriesRepository seriesRepository;
    private final WheelSpinRepository spinRepository;
    private final RewardGrantRepository grantRepository;
    private final WheelAgeConfirmationRepository ageConfirmations;
    private final WheelReminderRepository reminderRepository;
    private final WheelReminderPreference reminder;
    private final PromoService promoService;
    private final AuditService auditService;
    private final WheelTransactions transactions;
    private final WheelClock clock;
    private final JdbcTemplate jdbc;

    public WheelPersonalDataService(WheelSeriesRepository seriesRepository, WheelSpinRepository spinRepository,
                                    RewardGrantRepository grantRepository,
                                    WheelAgeConfirmationRepository ageConfirmations,
                                    WheelReminderRepository reminderRepository, WheelReminderPreference reminder,
                                    PromoService promoService, AuditService auditService,
                                    WheelTransactions transactions, WheelClock clock, JdbcTemplate jdbc) {
        this.seriesRepository = seriesRepository;
        this.spinRepository = spinRepository;
        this.grantRepository = grantRepository;
        this.ageConfirmations = ageConfirmations;
        this.reminderRepository = reminderRepository;
        this.reminder = reminder;
        this.promoService = promoService;
        this.auditService = auditService;
        this.transactions = transactions;
        this.clock = clock;
        this.jdbc = jdbc;
    }

    // ── Export ───────────────────────────────────────────────────────────────────

    @Override
    @Transactional(readOnly = true)
    public WheelPersonalData export(UUID userId) {
        List<RewardGrantEntity> grants = grantRepository.findByUserIdOrderByObtainedAt(userId);
        Map<UUID, String> codes = promoService.findAllByIds(grants.stream().map(RewardGrantEntity::getPromoCodeId)
                .filter(Objects::nonNull).toList()).stream()
                .collect(Collectors.toMap(PromoCodeEntity::getId, PromoCodeEntity::getCode));
        Optional<DisplayState> state = jdbc.query("SELECT later_streak, paused_until FROM reward_wheel_display_states "
                + "WHERE user_id = ?", (rs, i) -> new DisplayState(rs.getInt(1),
                rs.getObject(2, LocalDateTime.class)), userId).stream().findFirst();
        return new WheelPersonalData(
                ageConfirmations.findById(userId).map(WheelAgeConfirmationEntity::getConfirmedAt).orElse(null),
                reminder.wheelReminderSince(userId).orElse(null),
                seriesRepository.findByUserIdOrderByCreatedAt(userId).stream().map(WheelPersonalDataService::series)
                        .toList(),
                spinRepository.findByUserIdOrderByPlayedAt(userId).stream().map(s -> new WheelPersonalData.Spin(
                        s.getId(), s.getSeriesId(), s.getWheel().name(), s.isWon(), s.getPlayedAt())).toList(),
                grants.stream().map(g -> new WheelPersonalData.Gain(g.getId(), UUID.fromString(g.getReference()),
                        g.getSource().name(), g.getType().name(), g.getFeePercent(),
                        g.getPromoCodeId() == null ? null : codes.get(g.getPromoCodeId()), g.getAmount(),
                        g.getCurrency(), g.getObtainedAt(), g.getExpiresAt())).toList(),
                reminderRepository.findByUserIdOrderByClaimedAt(userId).stream()
                        .map(r -> new WheelPersonalData.Reminder(r.getSeriesId(), r.getClaimedAt())).toList(),
                displays(userId),
                state.map(DisplayState::laterStreak).orElse(0),
                state.map(DisplayState::pausedUntil).orElse(null));
    }

    private static WheelPersonalData.Series series(WheelSeriesEntity s) {
        String reference = s.getSource() == WheelSeriesSource.REFEREE_DELIVERED ? null : s.getReference();
        return new WheelPersonalData.Series(s.getId(), s.getWheel().name(), s.getSource().name(), reference,
                s.getAudience().name(), s.getChancesTotal(), s.getChancesLeft(), s.getStatus().name(),
                s.getCreatedAt(), s.getAvailableAt(), s.getExpiresAt(), s.getSuspendedAt(), s.getEndedAt());
    }

    private List<WheelPersonalData.Display> displays(UUID userId) {
        return jdbc.query("SELECT paris_day, moment, action, times FROM reward_wheel_displays WHERE user_id = ? "
                + "ORDER BY paris_day, moment, action", (rs, i) -> new WheelPersonalData.Display(
                rs.getObject(1, LocalDate.class), rs.getString(2), rs.getString(3), rs.getInt(4)), userId);
    }

    // ── Suppression du compte ────────────────────────────────────────────────────

    /**
     * Compte supprimé : chances annulées, codes gagnés désactivés (un envoi qui en utilise déjà un garde sa remise),
     * rappel éteint, compteurs effacés. Tout ou rien, dans une transaction à elle. Rejouable sans effet.
     *
     * <p>Gardés, rattachés au compte pseudonymisé comme le parrainage : tours, gains, séries finies et date de la
     * majorité déclarée, qui prouvent ce qui a été donné et à qui c'était permis.
     *
     * <p>Rien ne naît en parallèle : un tour ou un don de chances prend le verrou du compte, introuvable une fois
     * supprimé.
     */
    void erase(UUID userId) {
        transactions.runRetrying(() -> {
            LocalDateTime now = clock.now();
            List<WheelSeriesEntity> open = seriesRepository.lockAllOpen(userId);
            open.forEach(s -> s.end(WheelSeriesStatus.CANCELLED, now));
            long codes = grantRepository.findByUserIdOrderByObtainedAt(userId).stream()
                    .map(RewardGrantEntity::getPromoCodeId).filter(Objects::nonNull).sorted()
                    .filter(id -> promoService.disable(id, ACCOUNT_DELETED)).count();
            boolean reminded = reminder.isWheelReminderEnabled(userId);
            if (reminded) {
                reminder.setWheelReminder(userId, false, now);
            }
            // Compteurs techniques : effacement définitif, même exception que search_interests.
            int counters = 0;
            for (String table : List.of("reward_wheel_reminders", "reward_wheel_displays",
                    "reward_wheel_display_states")) {
                counters += jdbc.update("DELETE FROM " + table + " WHERE user_id = ?", userId);
            }
            if (!open.isEmpty() || codes > 0 || reminded || counters > 0) {
                auditService.log("USER", userId, "WHEEL_GDPR_CLEARED", userId,
                        Map.of("seriesCancelled", open.size(), "codesDisabled", codes, "reminderCleared", reminded,
                                "countersDeleted", counters));
            }
        });
    }
}

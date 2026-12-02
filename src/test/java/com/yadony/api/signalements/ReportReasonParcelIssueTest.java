package com.yadony.api.signalements;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Les quatre motifs du guichet (spec §9) : propres à la cible BID, jamais proposés ailleurs. */
class ReportReasonParcelIssueTest {

    private static final Set<ReportReason> PARCEL_ISSUES = EnumSet.of(ReportReason.PARCEL_DAMAGED,
            ReportReason.PARCEL_OPENED, ReportReason.WRONG_PARCEL, ReportReason.PARCEL_MISSING);

    @Test
    void the_four_parcel_issue_reasons_apply_to_bid_only() {
        for (ReportReason reason : PARCEL_ISSUES) {
            assertThat(reason.isParcelIssue()).as(reason.name()).isTrue();
            assertThat(reason.label()).as(reason.name()).isNotBlank();
            for (ReportTargetType target : ReportTargetType.values()) {
                assertThat(reason.appliesTo(target)).as(reason + " sur " + target)
                        .isEqualTo(target == ReportTargetType.BID);
            }
        }
    }

    @Test
    void no_other_reason_is_a_parcel_issue() {
        Arrays.stream(ReportReason.values()).filter(r -> !PARCEL_ISSUES.contains(r))
                .forEach(r -> assertThat(r.isParcelIssue()).as(r.name()).isFalse());
    }

    @Test
    void admin_labels_are_in_french() {
        assertThat(ReportReason.PARCEL_DAMAGED.label()).isEqualTo("Colis abîmé");
        assertThat(ReportReason.PARCEL_OPENED.label()).isEqualTo("Colis ouvert");
        assertThat(ReportReason.WRONG_PARCEL.label()).isEqualTo("Mauvais colis");
        assertThat(ReportReason.PARCEL_MISSING.label()).isEqualTo("Colis manquant");
    }
}

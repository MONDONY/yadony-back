package com.yadony.api.ratings;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RatingTagPolicyTest {

    private final RatingTagPolicy policy = new RatingTagPolicy();

    @Test
    void twoStarsWithoutNegativeTag_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 2, List.of()))
                .isInstanceOf(InvalidRatingTagsException.class)
                .satisfies(e -> {
                    InvalidRatingTagsException ex = (InvalidRatingTagsException) e;
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(ex.getErrorCode()).isEqualTo("rating-tags-invalid");
                });
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 2, List.of("PLEASANT")))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void oneStarWithOnTime_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.TRAVELER, 1, List.of("ON_TIME")))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void fiveStarsWithNoShow_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.TRAVELER, 5, List.of("NO_SHOW")))
                .isInstanceOf(InvalidRatingTagsException.class);
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 4, List.of("ON_TIME", "VERY_LATE")))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void threeStarsWithMix_ok() {
        assertThatCode(() -> policy.validate(RatingRaterRole.SENDER, 3, List.of("ON_TIME", "NO_NEWS")))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validate(RatingRaterRole.TRAVELER, 3, List.of()))
                .doesNotThrowAnyException();
    }

    @Test
    void validCombinations_ok() {
        assertThatCode(() -> policy.validate(RatingRaterRole.TRAVELER, 1, List.of("NO_SHOW", "BEHAVIOUR")))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of()))
                .doesNotThrowAnyException();
        assertThatCode(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of("GOOD_CONDITION", "KEPT_INFORMED")))
                .doesNotThrowAnyException();
    }

    @Test
    void codeOfOtherRole_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of("WELL_PACKED")))
                .isInstanceOf(InvalidRatingTagsException.class);
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.TRAVELER, 1, List.of("NOT_DELIVERED")))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void unknownCode_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of("FOO")))
                .isInstanceOf(InvalidRatingTagsException.class);
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of("on_time")))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void duplicateOrNullCode_rejected() {
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 5, List.of("ON_TIME", "ON_TIME")))
                .isInstanceOf(InvalidRatingTagsException.class)
                .hasMessage("Une case est cochée deux fois");
        assertThatThrownBy(() -> policy.validate(RatingRaterRole.SENDER, 5, java.util.Arrays.asList("ON_TIME", null)))
                .isInstanceOf(InvalidRatingTagsException.class);
    }

    @Test
    void sharedCodes_sameMeaningInBothRoles() {
        assertThat(RatingTag.lookup(RatingRaterRole.SENDER, "VERY_LATE")).hasValueSatisfying(t -> assertThat(t.isNegative()).isTrue());
        assertThat(RatingTag.lookup(RatingRaterRole.TRAVELER, "VERY_LATE")).hasValueSatisfying(t -> assertThat(t.isNegative()).isTrue());
        assertThat(RatingTag.lookup(RatingRaterRole.TRAVELER, "ON_TIME")).hasValueSatisfying(t -> assertThat(t.isNegative()).isFalse());
        assertThat(RatingTag.lookup(RatingRaterRole.SENDER, "PARCEL_AS_DESCRIBED")).isEmpty();
        // Catalogue exact : 11 cases par rôle.
        assertThat(java.util.Arrays.stream(RatingTag.values()).filter(t -> t.appliesTo(RatingRaterRole.SENDER))).hasSize(11);
        assertThat(java.util.Arrays.stream(RatingTag.values()).filter(t -> t.appliesTo(RatingRaterRole.TRAVELER))).hasSize(11);
    }
}

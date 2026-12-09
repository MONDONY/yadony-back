package com.yadony.api.vitrine.dto;

import com.yadony.api.vitrine.VitrinePosterRejectReason;
import jakarta.validation.constraints.NotNull;

/** Corps de {@code POST /admin/vitrine/posters/{id}/reject}. */
public record PosterRejectRequest(@NotNull VitrinePosterRejectReason reason) {
}

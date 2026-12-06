package com.yadony.api.externalparcels.dto;

import jakarta.validation.constraints.NotNull;

public record DeliveryAnswerRequest(@NotNull DeliveryAnswer answer) {
}

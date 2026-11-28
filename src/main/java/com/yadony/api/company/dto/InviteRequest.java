package com.yadony.api.company.dto;

import jakarta.validation.constraints.NotBlank;

public record InviteRequest(@NotBlank String username) {}

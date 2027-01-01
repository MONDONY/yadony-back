package com.yadony.api.smsotp.dto;

import com.yadony.api.smsotp.CodeChannel;

import java.time.Instant;

/** {@code channel} a été ajouté avec WhatsApp : les versions antérieures de l'app l'ignorent. */
public record SmsOtpSendResponse(Instant expiresAt, CodeChannel channel) {}

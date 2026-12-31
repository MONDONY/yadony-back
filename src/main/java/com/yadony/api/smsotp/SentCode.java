package com.yadony.api.smsotp;

import java.time.Instant;

/** Code envoyé : son expiration, et le canal que l'application annonce à l'utilisateur. */
public record SentCode(Instant expiresAt, CodeChannel channel) {}

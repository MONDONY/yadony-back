package com.yadony.api.smsotp;

/** Par où est parti un code de connexion. {@code SMS} couvre aussi Twilio Verify. */
public enum CodeChannel {
    SMS,
    WHATSAPP
}

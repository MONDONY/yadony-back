package com.yadony.api.common;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Liens {@code wa.me} : un numéro en chiffres et un message prérempli (espaces encodés en {@code %20}). */
public final class WhatsAppLinks {

    private static final String WA_ME = "https://wa.me/";

    private WhatsAppLinks() {
    }

    /** {@code https://wa.me/<chiffres>?text=<message>}. */
    public static String waMe(String digits, String text) {
        return WA_ME + digits + "?text=" + URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

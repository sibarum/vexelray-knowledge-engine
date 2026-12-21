package dev.vexelray.knowledge.auth;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SCRAM's messages (RFC 5802 §5.1, §7): attributes {@code k=v} separated by commas. Only what this engine sends and
 * accepts: no channel binding ({@code n,,}), no authorisation identity, no extensions. Anything else is malformed.
 */
final class ScramMessages {

    /** The GS2 header: no channel binding, no authorisation identity. */
    static final String GS2 = "n,,";

    /** {@code c=}: the GS2 header in base64. */
    static final String BINDING = "biws";

    private ScramMessages() {
    }

    /**
     * The attributes of {@code message}, which must be exactly {@code keys}, in that order.
     *
     * @throws IllegalArgumentException if it is not; the message does not quote it, since it may carry a proof
     */
    static Map<Character, String> attributes(String message, String keys, String what) {
        String[] parts = message.split(",", -1);
        if (parts.length != keys.length()) {
            throw new IllegalArgumentException("a malformed " + what);
        }
        Map<Character, String> out = new LinkedHashMap<>();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.length() < 2 || p.charAt(0) != keys.charAt(i) || p.charAt(1) != '=') {
                throw new IllegalArgumentException("a malformed " + what);
            }
            out.put(p.charAt(0), p.substring(2));
        }
        return out;
    }

    /** A name as SCRAM writes it: {@code =} as {@code =3D}, {@code ,} as {@code =2C}. */
    static String saslName(String name) {
        return name.replace("=", "=3D").replace(",", "=2C");
    }

    /** The name SCRAM wrote. */
    static String name(String saslName) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < saslName.length(); i++) {
            char c = saslName.charAt(i);
            if (c != '=') {
                out.append(c);
            } else if (saslName.startsWith("=2C", i)) {
                out.append(',');
                i += 2;
            } else if (saslName.startsWith("=3D", i)) {
                out.append('=');
                i += 2;
            } else {
                throw new IllegalArgumentException("a malformed name");
            }
        }
        return out.toString();
    }

    /** Whether {@code nonce} is one: printable ASCII without commas, at least 16 characters. */
    static boolean nonce(String nonce) {
        if (nonce.length() < 16 || nonce.length() > 256) {
            return false;
        }
        for (int i = 0; i < nonce.length(); i++) {
            char c = nonce.charAt(i);
            if (c < 0x21 || c > 0x7e || c == ',') {
                return false;
            }
        }
        return true;
    }

    /** A new nonce: 18 random bytes in base64, 24 characters, none a comma. */
    static String newNonce(dev.vexelray.knowledge.time.SecretEntropy entropy) {
        return java.util.Base64.getEncoder().encodeToString(entropy.bytes(18));
    }
}

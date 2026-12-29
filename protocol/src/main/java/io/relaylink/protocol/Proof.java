package io.relaylink.protocol;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cryptographic challenge-response proofs using HMAC-SHA256.
 * Neither the invite secret nor rejoin keys are ever transmitted over the relay in plaintext.
 */
public final class Proof {
    private Proof() {}

    public static byte[] answer(String key, byte[] nonce, String playerName) {
        return hmac(key, "join-v2", nonce, normalize(playerName));
    }

    /** Deterministic per-player rejoin token derived from the accepted invite secret. */
    public static String rejoinKey(String secret, String playerName) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmac(secret, "rejoin-v2", new byte[0], normalize(playerName)));
    }

    public static boolean matches(String key, byte[] nonce, String playerName, byte[] answer) {
        if (key == null || key.isEmpty() || nonce == null || answer == null) {
            return false;
        }
        return MessageDigest.isEqual(answer(key, nonce, playerName), answer);
    }

    private static String normalize(String playerName) {
        return playerName == null ? "" : playerName.toLowerCase(java.util.Locale.ROOT);
    }

    private static byte[] hmac(String key, String purpose, byte[] nonce, String playerName) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(purpose.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            mac.update((byte) nonce.length);
            mac.update(nonce);
            return mac.doFinal(playerName.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }
}

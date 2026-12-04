package com.alisa.user.oauth;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

public final class AccountTotp {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final SecretKeySpec key;
    private final boolean enrollmentEnabled;

    AccountTotp(JdbcTemplate jdbc, boolean enrollmentEnabled, String encodedKey) {
        this.jdbc = jdbc;
        this.enrollmentEnabled = enrollmentEnabled;
        if (enrollmentEnabled && encodedKey.isBlank()) {
            throw new IllegalArgumentException("TOTP enrollment requires an encryption key");
        }
        if (encodedKey.isBlank()) {
            key = null;
        } else {
            byte[] decoded = Base64.getDecoder().decode(encodedKey);
            if (decoded.length != 32) throw new IllegalArgumentException("TOTP requires a 32-byte AES key");
            key = new SecretKeySpec(decoded, "AES");
        }
    }

    boolean enrollmentAvailable() {
        return enrollmentEnabled;
    }

    public boolean enabled(String subject) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "select count(*) > 0 from oauth_account_totp where user_id=?", Boolean.class, subject));
    }

    static byte[] newSecret() {
        byte[] secret = new byte[20];
        RANDOM.nextBytes(secret);
        return secret;
    }

    static String base32(byte[] secret) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        StringBuilder result = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte value : secret) {
            buffer = (buffer << 8) | (value & 255);
            bits += 8;
            while (bits >= 5) {
                bits -= 5;
                result.append(alphabet.charAt((buffer >>> bits) & 31));
            }
        }
        if (bits > 0) result.append(alphabet.charAt((buffer << (5 - bits)) & 31));
        return result.toString();
    }

    String enrollmentTicket(String subject, String version, byte[] secret) {
        byte[] payload = ByteBuffer.allocate(Long.BYTES + secret.length)
            .putLong(Instant.now().plusSeconds(600).getEpochSecond()).put(secret).array();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(encrypt(enrollmentOwner(subject, version), payload));
    }

    boolean confirmEnrollment(String subject, String version, String ticket, String code) {
        if (!enrollmentAvailable() || ticket == null || !ticket.matches("[A-Za-z0-9_-]{75}")) return false;
        byte[] payload;
        try {
            payload = decrypt(enrollmentOwner(subject, version), Base64.getUrlDecoder().decode(ticket));
        } catch (IllegalStateException | IllegalArgumentException invalidTicket) {
            return false;
        }
        var buffer = ByteBuffer.wrap(payload);
        if (buffer.getLong() <= Instant.now().getEpochSecond()) return false;
        byte[] secret = new byte[20];
        buffer.get(secret);
        return enable(subject, secret, code);
    }

    private static String enrollmentOwner(String subject, String version) {
        return "enrollment\0" + subject + "\0" + version;
    }

    boolean enable(String subject, byte[] secret, String code) {
        long step = matchingStep(secret, code, currentStep());
        if (step < 0) return false;
        try {
            return jdbc.update("insert into oauth_account_totp (user_id, encrypted_secret, last_step) values (?,?,?)",
                subject, encrypt(subject, secret), step) == 1;
        } catch (DuplicateKeyException exception) {
            return false;
        }
    }

    public boolean verifyLogin(String subject, String code) {
        return verify(subject, code, false);
    }

    boolean verify(String subject, String code, boolean disable) {
        if (key == null || !validFormat(code)) return false;
        long now = currentStep();
        // The account-wide limit applies across sessions and application replicas.
        int allowed = jdbc.update("""
            update oauth_account_totp set attempts=case when attempt_step=? then attempts+1 else 1 end,
            attempt_step=? where user_id=? and (attempt_step<? or (attempt_step=? and attempts<5))
            """, now, now, subject, now, now);
        if (allowed == 0) return false;
        byte[] encrypted = jdbc.query("select encrypted_secret from oauth_account_totp where user_id=?",
            rows -> rows.next() ? rows.getBytes(1) : null, subject);
        if (encrypted == null) return false;
        long step = matchingStep(decrypt(subject, encrypted), code, now);
        if (step < 0) return false;
        if (disable) {
            return jdbc.update("delete from oauth_account_totp where user_id=? and encrypted_secret=? and last_step<?",
                subject, encrypted, step) == 1;
        }
        return jdbc.update("update oauth_account_totp set last_step=? where user_id=? and encrypted_secret=? and last_step<?",
            step, subject, encrypted, step) == 1;
    }

    private static long currentStep() {
        return Instant.now().getEpochSecond() / 30;
    }

    private static boolean validFormat(String code) {
        return code != null && code.matches("[0-9]{6}");
    }

    static long matchingStep(byte[] secret, String code, long now) {
        if (!validFormat(code)) return -1;
        byte[] submitted = code.getBytes(StandardCharsets.US_ASCII);
        for (long step = now + 1; step >= now - 1 && step >= 0; step--) {
            if (MessageDigest.isEqual(codeAt(secret, step).getBytes(StandardCharsets.US_ASCII), submitted)) return step;
        }
        return -1;
    }

    static String codeAt(byte[] secret, long step) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] hash = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
            int offset = hash[hash.length - 1] & 15;
            int value = ByteBuffer.wrap(hash).getInt(offset) & Integer.MAX_VALUE;
            return String.format(Locale.ROOT, "%06d", value % 1_000_000);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Unable to calculate TOTP", exception);
        }
    }

    private byte[] encrypt(String subject, byte[] secret) {
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        byte[] ciphertext = crypt(Cipher.ENCRYPT_MODE, subject, nonce, secret);
        return ByteBuffer.allocate(nonce.length + ciphertext.length).put(nonce).put(ciphertext).array();
    }

    private byte[] decrypt(String subject, byte[] encrypted) {
        ByteBuffer input = ByteBuffer.wrap(encrypted);
        byte[] nonce = new byte[12];
        input.get(nonce);
        byte[] ciphertext = new byte[input.remaining()];
        input.get(ciphertext);
        return crypt(Cipher.DECRYPT_MODE, subject, nonce, ciphertext);
    }

    private byte[] crypt(int mode, String subject, byte[] nonce, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(subject.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Unable to process TOTP secret", exception);
        }
    }
}

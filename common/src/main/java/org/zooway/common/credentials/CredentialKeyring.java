package org.zooway.common.credentials;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The first configured version encrypts new secrets. Remaining versions only open existing envelopes. */
public final class CredentialKeyring {
    public static final String ENV = "ZOOWAY_CREDENTIAL_KEY";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] KEY_CHECK_DOMAIN = "llm-gateway/credential-key-check/v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ENVELOPE_DOMAIN = "llm-gateway/credential-envelope/v1".getBytes(StandardCharsets.US_ASCII);
    private final String active;
    private final Map<String, SecretKeySpec> keys;

    private CredentialKeyring(LinkedHashMap<String, SecretKeySpec> keys) {
        this.active = keys.isEmpty() ? null : keys.firstEntry().getKey();
        this.keys = Map.copyOf(keys);
    }

    public static CredentialKeyring fromEnvironment() {
        return parse(System.getenv(ENV));
    }

    public static boolean isReservedReference(String name) {
        if (name == null) return false;
        String reference = name.replace('.', '_').replace('-', '_').toUpperCase(java.util.Locale.ROOT);
        // Deployment-only secrets may never be selected as an ordinary provider key, proxy or outbound header.
        return ENV.equals(reference) || reference.startsWith("ZOOWAY_AZURE_SECRET_") || reference.startsWith("PROTOCOL_AZURE_");
    }

    public static CredentialKeyring parse(String input) {
        var keys = new LinkedHashMap<String, SecretKeySpec>();
        if (input == null || input.isBlank()) return new CredentialKeyring(keys);
        int position = 0;
        while (true) {
            int comma = input.indexOf(',', position);
            String entry = input.substring(position, comma < 0 ? input.length() : comma).strip();
            int colon = entry.indexOf(':');
            if (colon < 0 && (position > 0 || comma >= 0)) throw invalidConfig();
            String version = colon < 0 ? "v1" : entry.substring(0, colon);
            if (!validVersion(version) || keys.containsKey(version)) throw invalidConfig();
            String material = entry.substring(colon + 1);
            byte[] decoded;
            try {
                decoded = material.length() == 64 ? HexFormat.of().parseHex(material) : Base64.getDecoder().decode(material);
            } catch (IllegalArgumentException invalid) {
                throw invalidConfig();
            }
            try {
                if (decoded.length != 32) throw invalidConfig();
                keys.put(version, new SecretKeySpec(decoded, "AES"));
            } finally {
                Arrays.fill(decoded, (byte) 0);
            }
            if (comma < 0) return new CredentialKeyring(keys);
            position = comma + 1;
        }
    }

    public SealedCredential seal(String kind, String id, String plaintext) {
        if (active == null) throw new IllegalArgumentException("Configure " + ENV + " or run init-env before saving a managed credential");
        var key = keys.get(active);
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        byte[] clear = plaintext.getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, key, iv, active, kind, id);
            byte[] encrypted = cipher.doFinal(clear);
            byte[] packed = ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted).array();
            return new SealedCredential(active, Base64.getEncoder().encodeToString(packed));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("JDK credential cipher unavailable", error);
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    /** The check value registered for a version on its first use. It is shared by all entities using this version. */
    public String keyCheck(String version) {
        return keyCheck(requireKey(version));
    }

    public VerifiedVersion verify(String version, String expectedCheck) {
        SecretKeySpec key = requireKey(version);
        if (expectedCheck == null || !MessageDigest.isEqual(keyCheck(key).getBytes(StandardCharsets.US_ASCII),
                expectedCheck.getBytes(StandardCharsets.US_ASCII))) {
            throw new IllegalArgumentException(ENV + " version " + version + " does not match the registered fingerprint");
        }
        return new VerifiedVersion(version, key);
    }

    /** A snapshot checks its registered fingerprint once, then opens only envelopes of that version. */
    public static final class VerifiedVersion {
        private final String version;
        private final SecretKeySpec key;

        private VerifiedVersion(String version, SecretKeySpec key) {
            this.version = version;
            this.key = key;
        }

        public String open(String kind, String id, SealedCredential sealed) {
            if (!version.equals(sealed.version())) throw invalidEnvelope();
            return decrypt(key, kind, id, sealed);
        }
    }

    private static String decrypt(SecretKeySpec key, String kind, String id, SealedCredential sealed) {
        if (sealed.ciphertext() == null) throw invalidEnvelope();
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(sealed.ciphertext());
        } catch (IllegalArgumentException error) {
            throw invalidEnvelope();
        }
        if (bytes.length < IV_BYTES + TAG_BITS / 8) throw invalidEnvelope();
        try {
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, key, Arrays.copyOf(bytes, IV_BYTES),
                    sealed.version(), kind, id);
            byte[] clear = cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES);
            try {
                return new String(clear, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(clear, (byte) 0);
            }
        } catch (GeneralSecurityException error) {
            throw invalidEnvelope();
        }
    }

    private SecretKeySpec requireKey(String version) {
        if (!validVersion(version)) throw invalidEnvelope();
        var key = keys.get(version);
        if (key == null) throw new IllegalArgumentException("Missing " + ENV + " version " + version);
        return key;
    }

    public static String mask(String value) {
        return value.length() <= 8 ? "****" : value.substring(0, 4) + "****" + value.substring(value.length() - 4);
    }

    public static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)), 0, 8);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("JDK SHA-256 unavailable", error);
        }
    }

    private static Cipher cipher(int mode, SecretKeySpec key, byte[] iv, String version, String kind, String id)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(ENVELOPE_DOMAIN);
        // Length framing keeps entity type, opaque ID and key version distinct for any UTF-8 input.
        for (String field : new String[]{kind, id, version}) {
            byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
            cipher.updateAAD(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            cipher.updateAAD(bytes);
        }
        return cipher;
    }

    private static String keyCheck(SecretKeySpec key) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(key);
            return HexFormat.of().formatHex(hmac.doFinal(KEY_CHECK_DOMAIN));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("JDK HmacSHA256 unavailable", error);
        }
    }

    private static boolean validVersion(String version) {
        return version != null && !version.isEmpty() && version.length() <= 32 && version.chars().allMatch(c ->
                c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-');
    }

    private static IllegalArgumentException invalidConfig() {
        return new IllegalArgumentException("Invalid " + ENV + ": use 32-byte Base64 or 64-digit hex with unique version names");
    }

    private static IllegalArgumentException invalidEnvelope() {
        return new IllegalArgumentException("Managed credential failed authentication for its catalog owner");
    }
}

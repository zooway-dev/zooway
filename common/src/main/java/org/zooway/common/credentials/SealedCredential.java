package org.zooway.common.credentials;

/** Base64-encoded IV and ciphertext (including GCM tag) and the version that sealed them. */
public record SealedCredential(String version, String ciphertext) {
    @Override public String toString() {
        return "SealedCredential[redacted]";
    }
}

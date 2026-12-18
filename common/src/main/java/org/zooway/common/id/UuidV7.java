package org.zooway.common.id;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.UUID;

/** RFC 9562 UUIDv7. IDs issued in the same millisecond have independent random suffixes. */
public final class UuidV7 {
    private static final SecureRandom RANDOM = new SecureRandom();

    private UuidV7() {}

    public static UUID create() {
        return create(System.currentTimeMillis());
    }

    public static UUID create(long epochMillis) {
        if (epochMillis < 0 || epochMillis > 0xffff_ffff_ffffL) {
            throw new IllegalArgumentException("UUIDv7 requires a 48-bit Unix millisecond timestamp");
        }
        byte[] bytes = new byte[10];
        RANDOM.nextBytes(bytes);
        ByteBuffer random = ByteBuffer.wrap(bytes);
        long high = (epochMillis << 16) | 0x7000L | (random.getShort() & 0x0fffL);
        long low = Long.MIN_VALUE | (random.getLong() & 0x3fff_ffff_ffff_ffffL);
        return new UUID(high, low);
    }
}

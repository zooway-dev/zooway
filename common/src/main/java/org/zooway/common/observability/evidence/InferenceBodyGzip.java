package org.zooway.common.observability.evidence;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** The body of a single JSONL piece. ES, PG and the inference API consume the original bytes. */
public final class InferenceBodyGzip {
    public static final int PIECE_BYTES = 192 * 1024;

    private InferenceBodyGzip() {}

    /** Returns the original array for small or incompressible pieces. */
    public static byte[] encode(byte[] raw) throws IOException {
        if (raw.length < 1024) return raw;
        var output = new ByteArrayOutputStream(Math.min(raw.length, 8192));
        try (var gzip = new FastGzip(output)) {
            gzip.write(raw);
        }
        return output.size() < raw.length ? output.toByteArray() : raw;
    }

    public static byte[] decode(byte[] compressed) throws IOException {
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] raw = gzip.readNBytes(PIECE_BYTES + 1);
            if (raw.length > PIECE_BYTES) throw new IOException("Inference body exceeds 192 KiB");
            return raw;
        }
    }

    private static final class FastGzip extends GZIPOutputStream {
        FastGzip(ByteArrayOutputStream output) throws IOException {
            super(output);
            def.setLevel(Deflater.BEST_SPEED);
        }
    }
}

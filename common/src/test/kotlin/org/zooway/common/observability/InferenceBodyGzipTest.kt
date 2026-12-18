package org.zooway.common.observability

import org.zooway.common.observability.evidence.InferenceBodyGzip
import java.io.IOException
import java.util.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class InferenceBodyGzipTest {
    @Test fun `small and incompressible bodies keep their original bytes and large pieces round trip`() {
        val small = ByteArray(1023)
        val noise = ByteArray(4096).also(Random(31)::nextBytes)
        assertSame(small, InferenceBodyGzip.encode(small))
        assertSame(noise, InferenceBodyGzip.encode(noise))
        for (size in listOf(1024, InferenceBodyGzip.PIECE_BYTES)) {
            val raw = ByteArray(size) { (it % 13).toByte() }
            val packed = InferenceBodyGzip.encode(raw)
            assertTrue(packed.size < raw.size)
            assertArrayEquals(raw, InferenceBodyGzip.decode(packed))
            assertThrows(IOException::class.java) { InferenceBodyGzip.decode(packed.copyOf(packed.size - 1)) }
        }
        val overLimit = InferenceBodyGzip.encode(ByteArray(InferenceBodyGzip.PIECE_BYTES + 1))
        assertThrows(IOException::class.java) { InferenceBodyGzip.decode(overLimit) }
    }
}

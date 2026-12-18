package org.zooway.protocol.provider.bedrock

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import java.net.URI
import java.time.Instant

class BedrockSigV4Test {
    @Test
    fun matchesAwsPublishedPostVanillaSignature() {
        // AWS botocore tests/unit/auth/aws4_testsuite/post-vanilla.{req,authz}. These are public documentation credentials.
        val headers = HttpHeaders()
        BedrockAuth().sign(URI.create("https://example.amazonaws.com/"), headers, byteArrayOf(), "AKIDEXAMPLE",
            "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", null, "us-east-1", "service", Instant.parse("2015-08-30T12:36:00Z"))
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, " +
            "SignedHeaders=host;x-amz-date, Signature=5da7c1a2acd57cee7505fc6676e4e544621c30862966e37dddb68e92efbe5d6b",
            headers.getFirst(HttpHeaders.AUTHORIZATION))
    }
}

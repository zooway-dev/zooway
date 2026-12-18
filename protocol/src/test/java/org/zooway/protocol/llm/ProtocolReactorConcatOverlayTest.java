package org.zooway.protocol.llm;

import org.zooway.protocol.ProtocolApplication;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProtocolReactorConcatOverlayTest {
    @Test
    void removeOrReassessTheOverlayWhenReactorChanges() throws Exception {
        // A split package can inherit Protocol's manifest. Read the JAR defining Flux itself.
        Path dependency = Path.of(Flux.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String reminder = "Remove or reassess the local Reactor #4452 backport when upgrading reactor-core";
        try (JarFile jar = new JarFile(dependency.toFile())) {
            assertEquals("3.8.9", jar.getManifest().getMainAttributes().getValue("Implementation-Version"), reminder);
        }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dependency));
        assertEquals("e5b376048e4458a19bac9d67e976ef235370100aa008a01b93d7a957e71af0f9",
                HexFormat.of().formatHex(digest), reminder);
    }

    @Test
    void protocolProvidesTheOuterClassAndBothPatchedSubscribers() throws Exception {
        var application = ProtocolApplication.class.getProtectionDomain().getCodeSource().getLocation();
        for (String suffix : List.of("", "$ConcatArraySubscriber", "$ConcatArrayDelayErrorSubscriber")) {
            var type = Class.forName("reactor.core.publisher.FluxConcatArray" + suffix, false, Flux.class.getClassLoader());
            assertEquals(application, type.getProtectionDomain().getCodeSource().getLocation(), type.getName());
            if (!suffix.isEmpty()) {
                // #4452 tracks first subscription separately from its replaceable current subscription.
                assertEquals(boolean.class, type.getDeclaredField("once").getType(), type.getName());
            }
        }
    }
}

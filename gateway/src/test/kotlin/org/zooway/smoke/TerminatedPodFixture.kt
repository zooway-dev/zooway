package org.zooway.smoke

import org.zooway.common.slots.PodTerminationProbe
import java.nio.file.Files
import java.nio.file.Path
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/** Explicit extra Spring source only in the shared-directory process test. The file contains one confirmed UID. */
@Configuration(proxyBeanMethods = false)
class TerminatedPodFixture {
    @Bean fun confirmedPodTermination(env: Environment): PodTerminationProbe {
        val signal = Path.of(env.getRequiredProperty("TEST_TERMINATED_POD_FILE"))
        return PodTerminationProbe { uid -> Files.exists(signal) && Files.readString(signal) == uid }
    }
}

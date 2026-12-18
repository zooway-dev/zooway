package org.zooway.control.directory.sync

import jakarta.annotation.PreDestroy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
internal class DirectoryScheduleJob(private val runs: DirectoryRunFacade) {
    private val busy = AtomicBoolean()
    private val executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("directory-sync-",0).factory())
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString="PT30S", initialDelayString="PT30S")
    fun tick() {
        if (!busy.compareAndSet(false,true)) return
        executor.execute {
            try { runs.due().forEach(::process) }
            catch (e: Exception) { log.warn("directory_schedule_failed errorType={}",e.javaClass.simpleName) }
            finally { busy.set(false) }
        }
    }

    private fun process(id: String) {
        try { runs.scheduled(id) } catch (e: Exception) {
            if (e is ResponseStatusException && e.statusCode.value()==409) return
            log.warn("directory_sync_failed source={} errorType={}",id,e.javaClass.simpleName)
        }
    }

    @PreDestroy fun close() { executor.shutdownNow() }
}

package org.zooway.control.storage

import org.zooway.control.config.RepackSettings
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class RepackExit(val code: Int, val lockTimeout: Boolean)

@Component
internal class RepackClient(private val source: ControlDatabaseSettings, private val config: RepackSettings) {
    fun cliVersion(): String {
        val process = try { ProcessBuilder(config.bin,"--version").redirectErrorStream(true).start() } catch (_: java.io.IOException) { return "" }
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue()!=0) return ""
            val output = process.inputStream.readNBytes(256).toString(Charsets.UTF_8).trim()
            return output.removePrefix("pg_repack ").takeIf { output.startsWith("pg_repack ") } ?: ""
        } finally { if (process.isAlive) process.destroyForcibly() }
    }

    // A mount with the same path is insufficient. Check the live postmaster and its pid file first.
    fun localDirectory(pidText: String?): Path? {
        if (pidText.isNullOrEmpty()) return null
        val pidLines = pidText.lineSequence().take(7).toList()
        val directory = Path.of(pidLines[1])
        if (!directory.isAbsolute || Files.readAllLines(directory.resolve("postmaster.pid")).take(7) != pidLines) return null
        val command = ProcessHandle.of(pidLines[0].toLong()).flatMap { it.info().command() }.orElse("")
        if (command.isEmpty() || Path.of(command).fileName.toString().lowercase() !in setOf("postgres","postgres.exe")) return null
        return directory
    }

    fun availableDisk(directory: Path, tablespaces: List<String>): Long =
        tablespaces.minOf { Files.getFileStore(if (it.isEmpty()) directory else Path.of(it)).usableSpace }

    fun repack(table: String, id: UUID, connected: () -> Boolean): RepackExit? {
        val process = try { command(table, id).start() } catch (_: java.io.IOException) { return null }
        val lockTimeout = AtomicBoolean()
        val output = Thread.ofVirtual().start {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) if (line.contains("timed out, do not cancel conflicting backends")) lockTimeout.set(true)
            }
        }
        try {
            while (!process.waitFor(2,TimeUnit.SECONDS)) {
                if (!connected()) throw IllegalStateException("Coordinator session ended")
            }
            output.join()
            return RepackExit(process.exitValue(), lockTimeout.get())
        } finally {
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(1,TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }

    // The JDBC driver already knows how to resolve hosts, ports, IPv6 and URL-escaped credentials.
    private fun connectionProperties() = DriverManager.getDriver(source.jdbcUrl)
        .getPropertyInfo(source.jdbcUrl, Properties()).associate { it.name to it.value.orEmpty() }

    fun supportedConnection(): Boolean {
        val keys = source.jdbcUrl.substringAfter('?', "").split('&').map { it.substringBefore('=').lowercase() }
        return keys.none { it in setOf("sslfactory","sslfactoryarg","socketfactory","socketfactoryarg","sslhostnameverifier","sslfactorycallback") }
    }

    private fun command(table: String, id: UUID): ProcessBuilder {
        val properties = connectionProperties()
        val command = ProcessBuilder(config.bin,"--table=$table","--no-order","--no-kill-backend","--wait-timeout=5",
            "--no-superuser-check","--no-password").redirectErrorStream(true)
        val env = command.environment()
        for (name in env.keys.filter { it.startsWith("PG") }) env.remove(name)
        val mapping = mapOf("PGHOST" to "PGHOST","PGPORT" to "PGPORT","PGDBNAME" to "PGDATABASE",
            "sslmode" to "PGSSLMODE","sslcert" to "PGSSLCERT","sslkey" to "PGSSLKEY","sslrootcert" to "PGSSLROOTCERT",
            "sslpassword" to "PGSSLPASSWORD","options" to "PGOPTIONS")
        for ((jdbc, libpq) in mapping) properties[jdbc]?.takeIf { it.isNotEmpty() }?.let { env[libpq] = it }
        if (env["PGSSLMODE"] == null && (properties["ssl"] == "true" || source.jdbcUrl.substringAfter('?',"").split('&').contains("ssl")))
            env["PGSSLMODE"]="verify-full"
        env["PGUSER"] = properties["user"].orEmpty().ifEmpty { source.dbUser }
        env["PGPASSWORD"] = properties["password"].orEmpty().ifEmpty { source.dbPassword }
        env["PGTARGETSESSIONATTRS"] = "read-write"
        env["PGCONNECT_TIMEOUT"] = "5"
        env["PGAPPNAME"] = repackApplication(id)
        env["LC_ALL"] = "C"
        return command
    }
}

internal fun repackApplication(id: UUID) = "llmgw-repack-$id"

internal fun manualRepack(qualified: String) = "pg_repack --table='" + qualified.replace("'","'\"'\"'") +
    "' --no-order --no-kill-backend --wait-timeout=5 --no-superuser-check --no-password"

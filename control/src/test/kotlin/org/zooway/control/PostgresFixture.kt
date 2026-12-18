package org.zooway.control

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.auth.AccountCredentialsService
import org.zooway.control.api.portal.account.AccountController
import org.zooway.control.billing.billingLedger
import org.zooway.control.billing.settlement.BillingLedgerService
import org.zooway.control.config.InferenceRetention
import org.zooway.control.maintenance.migrateControlDatabase
import org.zooway.control.maintenance.ReportingDatabase
import org.zooway.control.maintenance.PartitionMaintenance
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.billingEvents
import org.zooway.control.pricing.PricingQuery
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/** open() always migrates a fresh schema. Only explicitly data-only tests may opt into dml(). */
internal class PostgresFixture private constructor(
    private val pool: HikariDataSource,
    private val schema: String,
    private var reusable: DmlSchema? = null,
) : AutoCloseable {
    private var closed = false
    val db = JdbcTemplate(pool)
    val tx = TransactionTemplate(JdbcTransactionManager(pool))
    val reporting = ReportingDatabase(db, requireNotNull(tx.transactionManager))
    val mapper: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    fun partitions(history: InferenceRetention = InferenceRetention(Duration.ofDays(30))) = PartitionMaintenance(db, tx, history)

    fun prepareLedgerAt(at: Instant): LocalDate {
        val week = at.atZone(ZoneOffset.UTC).toLocalDate().with(java.time.DayOfWeek.MONDAY)
        org.zooway.control.maintenance.prepareLedgerWeek(db, tx, week)
        return week
    }

    fun portalAccount(credentials: AccountCredentialsService): AccountController {
        val fixture = AccountFixture(db, tx)
        return AccountController(credentials, fixture.profile, fixture.portalKeys)
    }

    fun billingEvents(ledger: BillingLedgerService = billingLedger(db, tx, mapper, PricingQuery(db))) =
        billingEvents(db, tx, mapper, ledger)

    val financeActor: UUID by lazy {
        UUID.randomUUID().also {
            db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",it,"finance-$it")
            db.update("INSERT INTO operator_account(user_id,login,password_hash,permissions) VALUES (?,?,'test',ARRAY['finance'])",it,"finance-$it")
        }
    }

    fun apiKey(team: UUID): UUID {
        val user = UUID.randomUUID()
        val key = UUID.randomUUID()
        db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,?)", user, "user-$user", "test")
        db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, team)
        db.update("INSERT INTO account_api_key(id,digest,name,user_id,team_id) VALUES (?,?,?,?,?)",
            key, key.toString().replace("-", "").repeat(2), "fixture", user, team)
        return key
    }

    fun migrate() {
        migrateControlDatabase(pool)
        partitions().accounts(Instant.now(), dropExpired = false)
        val today = LocalDate.now(ZoneOffset.UTC)
        org.zooway.control.maintenance.prepareLedgerPartitions(db, tx, today)
        partitions().customerRates(LocalDate.now(org.zooway.control.config.DeploymentTime.zone))
        partitions().evidence(today)
    }

    fun requestHistory(retention: Duration = Duration.ofDays(30), keywordSearch: Boolean = false) =
        RequestHistoryFixture(db, InferenceRetention(retention,keywordSearch = keywordSearch), tx).also {
            partitions(InferenceRetention(retention)).requests(LocalDate.now(ZoneOffset.UTC))
        }

    fun reconnect() {
        pool.hikariPoolMXBean.softEvictConnections()
        migrate()
    }

    /** Failed financial and catalog scenarios keep their own schema in the explicitly supplied test database. */
    fun <T> retainingOnFailure(test: (PostgresFixture) -> T): T {
        val result = try {
            test(this)
        } catch (failure: Throwable) {
            closed = true
            pool.close()
            System.err.println("Retained PostgreSQL test schema: $schema")
            throw failure
        }
        close()
        return result
    }

    override fun close() {
        if (closed) return
        closed = true
        reusable?.let { return it.release() }
        dropTestSchema(pool, schema)
    }

    companion object {
        /** Never opt in migration, DDL, partition maintenance, or database session tests. */
        fun dml(): PostgresFixture {
            val cached = DmlSchema.acquire()
            if (cached != null) return PostgresFixture(cached.pool, cached.name, cached)
            val fresh = open()
            try {
                fresh.pool.hikariConfigMXBean.minimumIdle = 0
                fresh.reusable = DmlSchema(fresh.pool, fresh.schema)
                return fresh
            } catch (failure: Throwable) {
                fresh.close()
                throw failure
            }
        }

        fun open(initialize: (PostgresFixture) -> Unit = { it.migrate() }): PostgresFixture {
            val url = System.getenv("CONTROL_TEST_JDBC_URL")
            assumeTrue(!url.isNullOrBlank(), "Set CONTROL_TEST_JDBC_URL to run the PostgreSQL integration tests")
            val schema = "control_test_" + UUID.randomUUID().toString().replace("-", "")
            val pool = HikariDataSource(HikariConfig().apply {
                jdbcUrl = url
                addDataSourceProperty("reWriteBatchedInserts", "true")
                username = System.getenv("CONTROL_TEST_DB_USER") ?: "postgres"
                password = System.getenv("CONTROL_TEST_DB_PASSWORD")
                maximumPoolSize = 4
                addDataSourceProperty("currentSchema", schema)
            })
            val fixture = PostgresFixture(pool, schema)
            try {
                fixture.db.execute("CREATE SCHEMA $schema")
            } catch (failure: Exception) {
                pool.close()
                throw failure
            }
            try {
                initialize(fixture)
                // Control-only tests start with an already validated factory catalog.
                fixture.db.update("UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols")
                return fixture
            } catch (failure: Exception) {
                pool.close()
                System.err.println("Retained PostgreSQL initialization schema: $schema")
                throw failure
            }
        }
    }
}

/** A single cascading drop keeps locks for all partitions and indexes until commit.
 * Four simultaneous drops exhaust PG 15's default shared lock table. Commit each
 * partition tree and small batches of ordinary tables separately, only after success.
 */
internal fun dropTestSchema(pool: HikariDataSource, schema: String) = pool.use {
    val db = JdbcTemplate(pool)
    val (parents, tables) = db.query("""
        SELECT quote_ident(relname), relkind='p' AND relhassubclass
        FROM pg_class WHERE relnamespace=?::regnamespace
            AND relkind IN ('r','p') AND NOT relispartition
    """, { row, _ -> "$schema." + row.getString(1) to row.getBoolean(2) }, schema).partition { it.second }
    for ((parent, _) in parents) db.execute("DROP TABLE $parent CASCADE")
    for (batch in tables.chunked(32)) {
        val names = batch.joinToString(",") { it.first }
        db.execute("DROP TABLE $names CASCADE")
    }
    db.execute("DROP SCHEMA $schema CASCADE")
}

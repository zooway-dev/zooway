package org.zooway.control.directory

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.DirectoryHttpCall
import org.zooway.control.directory.connector.DirectoryHttpService
import org.zooway.control.directory.connector.cloudDirectoryConfig
import org.zooway.control.directory.store.DirectoryHistoryQuery
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException

internal class CloudDirectoryRunTest {
    @Test fun `each platform loses the lease on an HTTPS response and commits no directory changes`(@TempDir dir: Path) {
        PostgresFixture.dml().use { pg ->
            val actor = actor(pg)
            for (kind in listOf("feishu","dingtalk","wecom")) {
                val options = CloudDirectoryConfig("corp",if (kind == "feishu") "0" else "1",agentId="33")
                val requests = AtomicInteger()
                VendorHttpsFixture(dir,kind,options) { exchange ->
                    requests.incrementAndGet()
                    pg.db.update("UPDATE directory_sync_source SET lease_epoch=lease_epoch+1,lease_until='epoch' WHERE id=?",kind)
                    respond(exchange,mapOf("errcode" to 0,"code" to 0,"accessToken" to "local","access_token" to "local"))
                }.use { fixture ->
                    val components = DirectoryComponents(pg)
                    val sources = components.sources
                    val config = pg.mapper.createObjectNode()
                    if (kind == "wecom") config.put("corpId","corp").put("agentId","33") else config.put("appId","corp")
                    pg.db.update("INSERT INTO external_identity_provider(id,name,kind,enabled) VALUES (?,?,'oidc',true)",kind,kind)
                    pg.tx.executeWithoutResult { sources.save(actor,kind,DirectorySourceInput(kind=kind,identityProviderId=kind,
                        enabled=true,secretEnv="ZOOWAY_IDP_SECRET_TEST",config=config)) }
                    val runs = runs(components,fixture)
                    assertTrue(kind in runs.due())
                    val error = assertThrows(ResponseStatusException::class.java) { runs.scheduled(kind) }
                    assertEquals(409,error.statusCode.value())
                    assertEquals(1,requests.get())
                    assertEquals(1,count(pg,"SELECT count(*) FROM directory_sync_run WHERE status='failed' AND source_id=?",kind))
                }
            }
            assertEquals(0,count(pg,"SELECT count(*) FROM directory_sync_object"))
            assertEquals(0,count(pg,"SELECT count(*) FROM external_identity"))
        }
    }

    @Test fun `oversize failure keeps a safe actionable history and source credentials stay separate`(@TempDir dir: Path) {
        PostgresFixture.dml().use { pg ->
            val actor = actor(pg)
            val components = DirectoryComponents(pg)
            val sources = components.sources
            val options = CloudDirectoryConfig("corp","1",agentId="33")
            val config = pg.mapper.createObjectNode().put("corpId","corp").put("agentId","33")
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,enabled) VALUES ('corp','Corp','oidc',true)")
            val input = DirectorySourceInput(kind="wecom",identityProviderId="corp",enabled=true,
                secretEnv="ZOOWAY_IDP_SECRET_WECHAT_DIR",config=config)
            pg.tx.executeWithoutResult { sources.save(actor,"primary",input) }
            val badSecret = DirectorySourceInput(secretEnv="ZOOWAY_IDP_SECRET_SCIM_HR")
            assertThrows(ResponseStatusException::class.java) { pg.tx.executeWithoutResult { sources.save(actor,"primary",badSecret) } }
            val other = DirectorySourceInput(kind="wecom",identityProviderId="corp",enabled=true,
                secretEnv=input.secretEnv,config=config.deepCopy().put("corpId","other"))
            val conflict = assertThrows(ResponseStatusException::class.java) {
                pg.tx.executeWithoutResult { sources.save(actor,"second",other) }
            }
            assertEquals(409,conflict.statusCode.value())
            val requests = AtomicInteger()
            VendorHttpsFixture(dir,"wecom",options) { exchange ->
                requests.incrementAndGet()
                respond(exchange,mapOf("errcode" to 0,"value" to "x".repeat(2*1024*1024)))
            }.use { fixture ->
                val runs = runs(components,fixture)
                val failure = assertThrows(ResponseStatusException::class.java) { runs.manual(actor,"primary",DirectoryRunRequest(false)) }
                val record = pg.db.queryForObject("SELECT error_summary FROM directory_sync_run WHERE source_id='primary'",String::class.java)!!
                assertEquals(503,failure.statusCode.value())
                assertEquals(failure.reason,record)
                assertTrue("2 MiB" in record && "subdepartments" in record)
                assertFalse(fixture.secret in record)
                assertEquals(0,count(pg,"SELECT count(*) FROM directory_sync_object"))
                pg.db.update("UPDATE external_identity_provider SET enabled=false WHERE id='corp'")
                val disabled = assertThrows(ResponseStatusException::class.java) { runs.manual(actor,"primary",DirectoryRunRequest(false)) }
                assertEquals(409,disabled.statusCode.value())
                assertEquals(1,requests.get())
            }
        }
    }

    @Test fun `a wider verified root replaces old grants and only a current single use preview can accept a stable contraction`(@TempDir dir: Path) {
        PostgresFixture.dml().use { pg ->
            val actor = actor(pg)
            val components = DirectoryComponents(pg)
            val sources = components.sources
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,enabled) VALUES ('corp','Corp','oidc',true)")
            var root = 12
            var granted: List<Int> = listOf(12)
            var name = "West"
            val rootConfig = pg.mapper.createObjectNode().put("corpId","corp").put("agentId","33").put("rootDepartmentId","12")
            val initial = DirectorySourceInput(kind="wecom",identityProviderId="corp",enabled=true,
                secretEnv="ZOOWAY_IDP_SECRET_WECHAT_DIR",config=rootConfig)
            pg.tx.executeWithoutResult { sources.save(actor,"hr",initial) }
            VendorHttpsFixture(dir,"wecom",CloudDirectoryConfig("corp","12",agentId="33")) { exchange ->
                val west = mapOf("id" to 12,"parentid" to 10,"name" to name)
                val parent = mapOf("id" to 10,"parentid" to 1,"name" to "HQ")
                val body = when (exchange.requestURI.path.substringAfter("/cgi-bin/")) {
                    "gettoken" -> mapOf("access_token" to "local")
                    "agent/get" -> mapOf("agentid" to 33,"close" to 0,"allow_partys" to mapOf("partyid" to granted))
                    "department/simplelist" -> mapOf("department_id" to if (root == 12) listOf(west) else listOf(parent,west))
                    "department/get" -> mapOf("department" to if ("id=12" in exchange.requestURI.rawQuery) west else parent)
                    "user/list" -> mapOf("userlist" to emptyList<Any>())
                    else -> error("Unexpected vendor call")
                }
                respond(exchange,body + ("errcode" to 0))
            }.use { fixture ->
                val runs = runs(components,fixture)
                fun apply() = runs.manual(actor,"hr",DirectoryRunRequest(false))
                fun baseline() = pg.db.queryForObject("SELECT observed_grants::text FROM directory_sync_source WHERE id='hr'",String::class.java)
                assertEquals("succeeded",apply()["status"])
                assertEquals("{department:12}",baseline())
                root = 10
                granted = listOf(10)
                pg.tx.executeWithoutResult { sources.save(actor,"hr",DirectorySourceInput(config=rootConfig.put("rootDepartmentId","10"))) }
                assertEquals("succeeded",runs.manual(actor,"hr",DirectoryRunRequest(true))["status"])
                assertEquals("{department:12}",baseline())
                assertEquals("succeeded",apply()["status"])
                assertEquals("{department:10}",baseline())
                granted = emptyList()
                name = "Unexpected rename"
                pg.db.update("UPDATE directory_sync_source SET next_run_at='epoch' WHERE id='hr'")
                assertEquals("tripped_guardrail",DirectoryHistoryQuery(pg.db).detail(actor,"hr",runs.scheduled("hr"))["status"])
                assertEquals("tripped_guardrail",apply()["status"])
                // Another administrator holds the global operator-change lock throughout this preview.
                val preview = pg.tx.execute {
                    pg.db.queryForList("SELECT singleton FROM operator_system_state FOR UPDATE")
                    java.util.concurrent.CompletableFuture.supplyAsync {
                        runs.manual(actor,"hr",DirectoryRunRequest(true))
                    }.get(8,java.util.concurrent.TimeUnit.SECONDS)
                }!!
                assertEquals("tripped_guardrail",preview["status"])
                val details = preview["details"] as tools.jackson.databind.JsonNode
                assertEquals(listOf("department:10"),details.path("removed_grants").values().map { it.asString() })
                assertTrue(details.path("missing_scopes").isEmpty)
                assertEquals("{department:10}",baseline())
                assertEquals(1,count(pg,"SELECT count(*) FROM account_team WHERE name='West' AND NOT deleted"))
                assertEquals(0,count(pg,"SELECT count(*) FROM account_team WHERE name='Unexpected rename'"))
                val approval = DirectoryConfirmation(preview["runId"] as UUID,preview["configVersion"] as Long,preview["diffDigest"] as String)
                val confirm = DirectoryRunRequest(false,approval)
                name = "Different snapshot"
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { runs.manual(actor,"hr",confirm) }.statusCode.value())
                assertEquals("{department:10}",baseline())
                name = "Unexpected rename"
                assertEquals("succeeded",runs.manual(actor,"hr",confirm)["status"])
                assertEquals("{}",baseline())
                assertEquals(1,count(pg,"SELECT count(*) FROM account_team WHERE name='Unexpected rename' AND NOT deleted"))
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { runs.manual(actor,"hr",confirm) }.statusCode.value())
                assertEquals("succeeded",apply()["status"])
            }
        }
    }

    private fun actor(pg: PostgresFixture): OperatorIdentity {
        val actor = OperatorIdentity(UUID.randomUUID(),"directory-admin",setOf("security"),1)
        pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",actor.userId,actor.login)
        pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
            VALUES (?,?,'test',ARRAY['security'],false)""",actor.userId,actor.login)
        return actor
    }

    private fun runs(components: DirectoryComponents, fixture: VendorHttpsFixture) =
        components.runs(LdapLoginClient(fixture.network.endpoints), DirectoryHttpService { source, page ->
            DirectoryHttpCall(source.kind,cloudDirectoryConfig(source.kind,source.config),
                fixture.secret,fixture.network,page,fixture.origin)
        })

    private fun count(pg: PostgresFixture, sql: String, vararg args: Any) = pg.db.queryForObject(sql,Int::class.java,*args)!!
}

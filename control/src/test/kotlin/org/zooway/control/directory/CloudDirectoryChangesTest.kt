package org.zooway.control.directory

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.directory.DirectoryChangesTest.Fixture
import org.zooway.control.directory.sync.MembershipCandidate
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class CloudDirectoryChangesTest {
    private fun Fixture.id(source: DirectorySource, kind: String, external: String) =
        requireNotNull(objects.byExternal(source.id, kind, external)).id

    private fun Fixture.apply(source: DirectorySource, snapshot: DirectorySnapshot) =
        run(source) { changes.apply(source, snapshot) }

    private fun Fixture.assertKey(key: UUID, live: Boolean) {
        assertEquals(if (live) 1 else 0, count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted", key))
        assertEquals(if (live) 1 else 0, count("SELECT count(*) FROM account_affinity WHERE key_id=? AND NOT deleted", key))
    }

    @Test fun `each cloud source preserves pending users and hidden profile fields while an explicit departure revokes its key`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            for (kind in listOf("feishu", "dingtalk", "wecom")) {
                val source = f.source(kind, true, kind)
                val group = DirectoryGroup("dept-$kind", "Department $kind", scope = "dept-$kind")
                val people = (1..6).map {
                    val id = "$kind-$it"
                    DirectoryPerson(id, id, "Known $id", "$id@example.org", groups = setOf(group.externalId), scope = group.scope)
                }
                val first = DirectorySnapshot(people, listOf(group), setOf(group.scope))
                f.apply(source, first)
                val team = f.id(source, "group", group.externalId)
                val pending = people[0]
                val leaving = people[1]
                val profile = people[2]
                val newPending = "$kind-invited"
                val pendingUser = f.id(source, "user", pending.subject)
                val leavingUser = f.id(source, "user", leaving.subject)
                val pendingKey = f.key(pendingUser, team)
                val leavingKey = f.key(leavingUser, team)
                val next = first.copy(users = listOf(leaving.copy(active = false), profile.copy(email = "", displayName = "")) + people.drop(3),
                    pendingSubjects = setOf(pending.subject, newPending))
                val diff = f.apply(source, next)
                assertFalse(diff.tripped)
                assertEquals(1, diff.stats["explicitDisabled"])
                assertEquals(2, diff.stats["unactivated"])
                assertTrue(diff.missingCandidates.isEmpty())
                assertEquals(1, f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'", pendingUser))
                assertEquals(1, f.count("SELECT count(*) FROM account_member_source WHERE user_id=? AND team_id=? AND NOT deleted",
                    pendingUser, team))
                f.assertKey(pendingKey, true)
                f.assertKey(leavingKey, false)
                assertEquals(1, f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'", leavingUser))
                assertEquals(0, f.count("SELECT count(*) FROM account_user WHERE login=?", newPending))
                assertNull(f.objects.byExternal(source.id, "user", newPending))
                assertEquals(1, f.count("SELECT count(*) FROM account_user WHERE id=? AND email=? AND display_name=?",
                    f.id(source, "user", profile.subject), profile.email, profile.displayName))
                assertEquals(profile, f.objects.byExternal(source.id, "user", profile.subject)!!.person())
            }
        }
    }

    @Test fun `WeCom records incomplete memberships without revoking their keys while applying a documented transfer and an explicit exit`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val source = f.source("wecom", true, "wecom")
            val west = DirectoryGroup("11", "West", scope = "11")
            val east = DirectoryGroup("12", "East", scope = "12")
            val uncertain = DirectoryPerson("both", "both", groups = setOf("11", "12"), scope = "12")
            val moved = DirectoryPerson("moved", "moved", groups = setOf("12"), scope = "12")
            val gone = DirectoryPerson("gone", "gone", groups = setOf("11", "12"), scope = "12")
            val others = (1..3).map { moved.copy(subject = "other$it", username = "other$it") }
            val first = DirectorySnapshot(listOf(uncertain, moved, gone) + others, listOf(west, east), setOf("11", "12"))
            f.apply(source, first)
            val westId = f.id(source, "group", "11")
            val eastId = f.id(source, "group", "12")
            val movedUser = f.id(source, "user", moved.subject)
            f.run(source) {
                val members = f.memberships
                members.grant(eastId, movedUser, "manual")
                members.grant(eastId, movedUser, "manual", true)
            }
            val uncertainKey = f.key(f.id(source, "user", uncertain.subject), westId)
            val movedKey = f.key(movedUser, eastId)
            val goneKey = f.key(f.id(source, "user", gone.subject), westId)
            val next = first.copy(users = listOf(uncertain.copy(groups = setOf("12")), moved.copy(groups = setOf("11"), scope = "11"),
                gone.copy(active = false)) + others, verifiedMembershipScopes = setOf("12"))
            val diff = f.apply(source, next)
            assertFalse(diff.tripped)
            assertEquals(listOf(MembershipCandidate(uncertain.subject, "11")), diff.membershipCandidates)
            assertEquals(2, diff.stats["usersChanged"])
            assertEquals(0, f.apply(source, next).stats["usersChanged"])
            assertEquals(1, diff.stats["explicitDisabled"])
            f.assertKey(uncertainKey, true)
            f.assertKey(movedKey, true)
            f.assertKey(goneKey, false)
            assertEquals(uncertain.groups, f.objects.byExternal(source.id, "user", uncertain.subject)!!.person().groups)
            assertEquals(1, f.count("SELECT count(*) FROM account_member WHERE user_id=? AND team_id=? AND team_admin AND NOT deleted",
                movedUser, eastId))
            assertEquals(1, f.count("SELECT count(*) FROM account_member_source WHERE user_id=? AND team_id=? AND source_id='manual' AND NOT deleted",
                movedUser, eastId))
            val dir = directorySourceKey(source.id)
            assertEquals(0, f.count("SELECT count(*) FROM account_member_source WHERE user_id=? AND team_id=? AND source_id=? AND NOT deleted",
                movedUser, eastId, dir))
            assertEquals(1, f.count("SELECT count(*) FROM account_member_source WHERE user_id=? AND team_id=? AND source_id=? AND NOT deleted",
                movedUser, westId, dir))
            val confirmed = f.confirmPreview(source,next)
            assertEquals(listOf(MembershipCandidate(uncertain.subject,"11")),confirmed.membershipCandidates)
            assertEquals(setOf("12"),f.objects.byExternal(source.id,"user",uncertain.subject)!!.person().groups)
            f.assertKey(uncertainKey,false)
            f.assertKey(movedKey,true)
            assertTrue(f.apply(source,next).membershipCandidates.isEmpty())
        }
    }

    @Test fun `a vanished managed department or a tripped cloud guard leaves all local changes unapplied`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val source = f.source("cloud", true, "feishu")
            val old = DirectoryGroup("11", "Original", scope = "11")
            val known = DirectoryPerson("existing", "existing", groups = setOf("11"), scope = "11")
            val first = DirectorySnapshot(listOf(known), listOf(old), setOf("11"))
            f.apply(source, first)
            val team = f.id(source, "group", "11")
            val key = f.key(f.id(source, "user", known.subject), team)
            val addition = DirectoryGroup("12", "Renamed", scope = "12")
            val hire = DirectoryPerson("new", "new", groups = setOf("12"), scope = "12")
            val broken = DirectorySnapshot(listOf(hire), listOf(addition), setOf("12"))
            val preview = f.run(source) { f.changes.plan(source,broken) }
            assertEquals(listOf("11"),preview.missingScopes)
            assertTrue(preview.tripped)
            assertEquals(preview,f.apply(source,broken))
            val massExit = DirectorySnapshot(listOf(known.copy(active = false), hire), listOf(old.copy(name = "Updated"), addition),
                setOf("11", "12"))
            val stopped = f.apply(source, massExit)
            assertTrue(stopped.tripped)
            assertEquals(1, stopped.stats["explicitDisabled"])
            assertEquals(1, stopped.stats["groupsCreated"])
            assertNull(f.objects.byExternal(source.id, "user", hire.subject))
            assertNull(f.objects.byExternal(source.id, "group", addition.externalId))
            assertEquals(0, f.count("SELECT count(*) FROM account_user WHERE login='new'"))
            assertEquals(1, f.count("SELECT count(*) FROM account_team WHERE id=? AND name='Original'", team))
            assertEquals(known, f.objects.byExternal(source.id, "user", known.subject)!!.person())
            f.assertKey(key, true)
            // A pending worker remains owned when their former scope is retired. A new neutral scope
            // prevents the next run from asking the administrator to approve the same deletion again.
            val accepted = broken.copy(pendingSubjects=setOf(known.subject),scopes=setOf("12","default"))
            f.confirmPreview(source,accepted)
            val retained = f.objects.byExternal(source.id,"user",known.subject)!!
            assertEquals("default",retained.scope)
            assertEquals("default",retained.payload.path("scope").asString())
            assertTrue(retained.person().groups.isEmpty())
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",retained.id))
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND NOT deleted",team))
            f.assertKey(key,false)
            assertFalse(f.apply(source,accepted).tripped)
        }
    }

    @Test fun `DingTalk HR departure IDs can retire an owned account without adopting another sources employee or an unknown historical worker`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val ding = f.source("hr", true, "dingtalk")
            val other = f.source("partner")
            val staff = DirectoryGroup("team", "Staff")
            val outside = DirectoryPerson("partner-worker", "partner-worker", groups = setOf("team"))
            f.apply(other, DirectorySnapshot(listOf(outside), listOf(staff)))
            val outsider = f.id(other, "user", outside.subject)
            val foreignKey = f.key(outsider, f.id(other, "group", staff.externalId))
            val people = (1..6).map { DirectoryPerson("owned$it", "owned$it", groups = setOf("team")) }
            val first = DirectorySnapshot(people, listOf(staff))
            f.apply(ding, first)
            val known = people.first().subject
            val owned = f.id(ding, "user", known)
            val ownedKey = f.key(owned, f.id(ding, "group", staff.externalId))
            val next = first.copy(users = people.drop(1), departedSubjects = setOf(known, outside.subject, "unseen-historical"))
            val diff = f.apply(ding, next)
            assertFalse(diff.tripped)
            assertEquals(1, diff.stats["explicitDisabled"])
            assertTrue(diff.missingCandidates.isEmpty())
            assertTrue(diff.unownedDisableCandidates.isEmpty())
            assertEquals(1, f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'", owned))
            assertEquals(1, f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'", outsider))
            f.assertKey(ownedKey, false)
            f.assertKey(foreignKey, true)
            for (foreign in listOf(outside.subject, "unseen-historical")) assertNull(f.objects.byExternal(ding.id, "user", foreign))
            assertEquals(0, f.count("SELECT count(*) FROM account_user WHERE login='unseen-historical'"))
        }
    }
}

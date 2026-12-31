package com.talkback.app

import com.talkback.core.discovery.ModulePresence
import com.talkback.core.model.EndpointPriority
import com.talkback.core.model.FloorSnapshotDigest
import com.talkback.core.model.HelloPayload
import com.talkback.core.model.ModuleId
import com.talkback.core.model.SignalEnvelope
import com.talkback.core.model.SignalType
import com.talkback.core.ptt.PttState
import com.talkback.core.security.SignalSecurity
import com.talkback.core.session.LocalFloorAdmissionState
import com.talkback.core.signaling.InMemorySignalingHub
import com.talkback.core.signaling.PeerTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class GroupFloorAuthorityFailoverIntegrationTest {
    private val hub = InMemorySignalingHub()
    private val nodes = mutableListOf<TestTalkbackNode>()
    private lateinit var peers: List<ModulePresence>
    private lateinit var sid: String
    private var partitioned: (TestTalkbackNode, TestTalkbackNode) -> Boolean = { _, _ -> false }
    private val failedEdges = mutableSetOf<String>()

    @After
    fun stop() {
        nodes.forEach { it.stop() }
        nodes.clear()
    }

    @Test
    fun f02_floorAuthorityLeavesSurvivorsTakeOverAndTalk() {
        val channel = "F14-F02"
        start(listOf("M01", "M02", "M03", "M04"), 50651)
        call(channel)
        assertEquals(listOf("M01"), nodes.map { it.runtime.testAuthorityBeliefModuleId(channel) }.distinct())

        leave("M01", channel)

        assertAuthority("M02", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f04_authorityLeavesWhileTalkingFloorReleasedForSurvivors() {
        val channel = "F14-F04"
        start(listOf("M01", "M02", "M03", "M04"), 50671)
        call(channel)
        startTalking(node("M01"), channel)

        leave("M01", channel)

        assertAuthority("M02", channel)
        assertTrue(waitFor(6_000) { nodes.all { floorOwner(it) == null } })
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f05_memberTalkingWhenAuthorityLeavesEndsOldGrantAndCanRequestAgain() {
        val channel = "F14-F05"
        start(listOf("M01", "M02", "M03", "M04"), 50681)
        call(channel)
        val m03 = node("M03")
        startTalking(m03, channel)

        leave("M01", channel)

        assertAuthority("M02", channel)
        assertTrue(
            "M03 old grant kept state=${pttState(m03)} capturing=${m03.runtime.testIsSessionCapturing(sid)}",
            waitFor(6_000) { pttState(m03) == PttState.IDLE && !m03.runtime.testIsSessionCapturing(sid) },
        )
        assertTrue(waitFor(6_000) { nodes.all { floorOwner(it) == null } })
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f06_pendingRequestWhenAuthorityLeavesDoesNotWaitForever() {
        val channel = "F14-F06"
        start(listOf("M01", "M02", "M03", "M04"), 50691)
        call(channel)
        val m03 = node("M03")
        assertTrue(
            "M03 floor control not observed",
            waitFor(8_000) {
                maintain(channel)
                m03.runtime.testGroupFloorControlObserved(sid)
            },
        )
        hub.intercept = { target, msg, _ ->
            target.port == m03.port && msg.type == SignalType.FLOOR_GRANTED && msg.from.moduleId.value == "M01"
        }
        m03.pressPtt(sid)
        assertTrue(
            "M03 request not pending state=${pttState(m03)} pending=${m03.runtime.testPendingFloorRequestVersion(sid)}",
            waitFor(6_000) {
                pttState(m03) == PttState.REQUEST_FLOOR &&
                    m03.runtime.testPendingFloorRequestVersion(sid) != null
            },
        )
        assertTrue(
            m03.hasLog { it.contains("FLOOR_REQUEST_SEND") && it.contains("SEND_OK") },
        )

        leave("M01", channel)
        hub.intercept = null

        assertAuthority("M02", channel)
        assertTrue(
            "M03 pending kept state=${pttState(m03)} pending=${m03.runtime.testPendingFloorRequestVersion(sid)} " +
                "token=${m03.runtime.testLocalFloorTokenValidity(sid)}",
            waitFor(6_000) {
                pttState(m03) == PttState.IDLE &&
                    m03.runtime.testPendingFloorRequestVersion(sid) == null &&
                    m03.runtime.testLocalFloorTokenValidity(sid) != "VALID"
            },
        )
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f07_formerAuthorityRejoinsAllAgreeOnSuccessorAndSurvivorsTalk() {
        val channel = "F14-F07"
        start(listOf("M01", "M02", "M03", "M04"), 50701)
        val fullPeers = peers
        call(channel)
        leave("M01", channel)
        assertAuthority("M02", channel)

        val m01 = newNode(ModuleId("M01"), 50701, fullPeers)
        nodes.add(0, m01)
        peers = fullPeers
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        m01.start()
        nodes.forEach { it.runtime.configureChannelMembership(channel, listOf("M01", "M02", "M03", "M04")) }
        val expected = listOf("M01", "M02", "M03", "M04")
        val rejoined = waitFor(15_000) {
            maintain(channel)
            nodes.all { it.runtime.testGroupMemberModuleIds(sid).sorted() == expected && admissionActive(it) }
        }
        if (!rejoined) dumpLogs()
        assertTrue(
            "rejoin members=" + nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() },
            rejoined,
        )

        assertAuthority("M02", channel)
        nodes.filter { it != m01 }.forEach { assertTalksAndCaptures(it, channel) }
        nodes.forEach { assertEquals("M02", it.runtime.testAuthorityBeliefModuleId(channel)) }
    }

    @Test
    fun f07b_rejoinedFormerAuthorityCanRequestFloorAndCapture() {
        f07_formerAuthorityRejoinsAllAgreeOnSuccessorAndSurvivorsTalk()
        val m01 = node("M01")
        assertTalksAndCaptures(m01, "F14-F07")
    }

    /** R-A field regression: M01 accepts M02 snapshot while roster omits M01, then re-enters via membership_snapshot. */
    @Test
    fun t3_fiveNodeFormerAuthorityRestartAfterSurvivorTalk() {
        val channel = "F14-T3"
        val members = listOf("M01", "M02", "M03", "M04", "M05")
        start(members, 50901)
        val fullPeers = peers
        call(channel)
        assertEquals(listOf("M01"), nodes.map { it.runtime.testAuthorityBeliefModuleId(channel) }.distinct())

        leave("M01", channel, evict = false)
        assertAuthority("M02", channel)
        val survivors = listOf("M02", "M03", "M04", "M05")
        val evicted = waitFor(MEMBER_EVICT_WAIT_MS) {
            maintain(channel)
            nodes.all { node ->
                node.runtime.testGroupMemberModuleIds(sid).sorted() == survivors &&
                    "M01" !in node.runtime.testGroupMemberModuleIds(sid)
            }
        }
        if (!evicted) dumpLogs()
        assertTrue(
            "survivors still list M01 members=" +
                nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() },
            evicted,
        )
        nodes.forEach { assertTalksAndCaptures(it, channel) }

        val m01 = newNode(ModuleId("M01"), 50901, fullPeers)
        nodes.add(0, m01)
        peers = fullPeers
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        m01.start()
        m01.runtime.configureChannelMembership(channel, members)
        nodes.filter { it != m01 }.forEach { it.runtime.configureChannelMembership(channel, members) }

        val m02 = node("M02")
        val rejoined = waitFor(20_000) {
            maintain(channel)
            m01.runtime.testRosterEpoch(sid) == m02.runtime.testRosterEpoch(sid) &&
                m01.runtime.testGroupMemberModuleIds(sid).sorted() == members &&
                m02.runtime.testGroupMemberModuleIds(sid).sorted() == members &&
                admissionActive(m01)
        }
        val m01Logs = synchronized(m01.logs) { m01.logs.toList() }
        val snapshotFromSuccessor = m01Logs.any { it.contains("snapshotApplied") && it.contains("from=M02") }
        val membershipAuthorityCorrection = m01Logs.any { line ->
            line.contains("FLOOR_AUTHORITY_MEMBERSHIP_ADOPT") &&
                line.contains("named=M02") &&
                line.contains("source=membership_snapshot")
        }
        val m02KeepsAuthority = nodes.all { it.runtime.testAuthorityBeliefModuleId(channel) == "M02" }
        val m01Ptt = runCatching {
            assertTalksAndCaptures(m01, channel)
            true
        }.getOrDefault(false)
        if (!rejoined || !snapshotFromSuccessor || !m02KeepsAuthority || !m01Ptt) dumpLogs()
        assertTrue(
            "T3 e2e rejoined=$rejoined snapshot=$snapshotFromSuccessor " +
                "membershipAdopt=$membershipAuthorityCorrection ptt=$m01Ptt",
            rejoined && snapshotFromSuccessor && m02KeepsAuthority && m01Ptt,
        )
    }

    /**
     * T3-R1 guard: bootstrap snapshot applies when wire roster omits local (R-A regression).
     * Re-adding `members.none { local }` in allowsBootstrapMembershipSnapshotAuthority breaks this.
     */
    @Test
    fun t3_r1_bootstrapSnapshotAppliesWhenRosterOmitsLocal() {
        val channel = "F14-T3R1"
        start(listOf("M01", "M02", "M03", "M04"), 50921)
        call(channel)
        val m01 = node("M01")
        val m02 = node("M02")
        assertTrue(m01.runtime.testSimulateLocalMembershipBootstrapDrift(sid))
        assertTrue(m01.runtime.testResetGroupFloorEpochForDesk(sid))
        val survivors = listOf("M02", "M03", "M04")
        val epoch = m02.runtime.testRosterEpoch(sid) + 1L
        val logMark = synchronized(m01.logs) { m01.logs.size }
        assertTrue(
            m01.runtime.testInjectMembershipSnapshotInvite(
                callerModuleId = "M02",
                channelId = channel,
                sessionId = sid,
                fromPeer = PeerTarget(TestTalkbackNode.TEST_HOST, m02.port),
                memberModuleIds = survivors,
                rosterEpoch = epoch,
            ),
        )
        val applied =
            synchronized(m01.logs) { m01.logs.drop(logMark) }.any { line ->
                line.contains("snapshotApplied") &&
                    line.contains("from=M02") &&
                    Regex("""members=3\b""").containsMatchIn(line)
            }
        if (!applied) dumpLogs()
        assertTrue("bootstrap four-member snapshot without M01", applied)
    }

    /** T3-R2: retired M01 must not seize healthy M02 via partial {M01,M02} partition_merge invite. */
    @Ignore("P1-1 reproduced on desk: partition_merge handover M02→M01; fix pending")
    @Test
    fun t3_r2_partialRosterInviteMustNotDisplaceHealthyM02Authority() {
        val channel = "F14-T3R2"
        val members = listOf("M01", "M02", "M03", "M04", "M05")
        start(members, 50911)
        call(channel)
        leave("M01", channel, evict = false)
        assertAuthority("M02", channel)
        val survivors = listOf("M02", "M03", "M04", "M05")
        val pruned = waitFor(MEMBER_EVICT_WAIT_MS) {
            maintain(channel)
            nodes.all { it.runtime.testGroupMemberModuleIds(sid).sorted() == survivors }
        }
        if (!pruned) dumpLogs()
        assertTrue("survivors=$survivors actual=" + nodes.map { it.runtime.testGroupMemberModuleIds(sid) }, pruned)

        val m01 = newNode(ModuleId("M01"), 50911, peers)
        m01.start()
        val m02 = node("M02")
        val logMark = synchronized(m02.logs) { m02.logs.size }
        val fromPeer = PeerTarget(TestTalkbackNode.TEST_HOST, m01.port)
        assertTrue(
            m02.runtime.testInjectGroupInvite(
                callerModuleId = "M01",
                channelId = channel,
                sessionId = sid,
                initiatorModuleId = "M01",
                fromPeer = fromPeer,
                memberModuleIds = listOf("M01", "M02"),
            ),
        )
        Thread.sleep(400)
        maintain(channel)
        val authorityStable = waitFor(5_000) {
            maintain(channel)
            nodes.all { it.runtime.testAuthorityBeliefModuleId(channel) == "M02" }
        }
        val newLogs = synchronized(m02.logs) { m02.logs.drop(logMark) }
        val partitionSteal = newLogs.filter { line ->
            (line.contains("FLOOR_AUTHORITY_HANDOVER") && line.contains("partition_merge")) ||
                (line.contains("FLOOR_AUTHORITY_MERGE_ADOPT") && line.contains("to=M01"))
        }
        if (!authorityStable || partitionSteal.isNotEmpty()) dumpLogs()
        assertTrue(
            "beliefs=" + nodes.map { it.moduleId.value to it.runtime.testAuthorityBeliefModuleId(channel) } +
                " steal=$partitionSteal",
            authorityStable && partitionSteal.isEmpty(),
        )
    }

    @Test
    fun f07c_authorityMissingActiveFactRecoversWithoutRegisteringReportedId() {
        f07_formerAuthorityRejoinsAllAgreeOnSuccessorAndSurvivorsTalk()
        val m01 = node("M01")
        val m02 = node("M02")
        val reported = m01.runtime.testLocalAdmissionId(sid)
        assertTrue(m02.runtime.testClearMemberAdmissionFact(sid, "M01"))
        assertEquals(null, m02.runtime.testActiveAdmissionId(sid, "M01"))
        val recovered = waitFor(12_000) {
            maintain("F14-F07")
            m01.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE &&
                m02.runtime.testActiveAdmissionId(sid, "M01") != null &&
                m02.runtime.testActiveAdmissionId(sid, "M01") == m01.runtime.testLocalAdmissionId(sid)
        }
        if (!recovered) dumpLogs()
        assertTrue(
            "admission recovery m01=" + m01.runtime.testLocalAdmissionId(sid) +
                " m02=" + m02.runtime.testActiveAdmissionId(sid, "M01") +
                " reported=" + reported,
            recovered,
        )
        assertTalksAndCaptures(m01, "F14-F07")
        nodes.filter { it != m01 }.forEach { assertTalksAndCaptures(it, "F14-F07") }
    }

    @Test
    fun f11_successorAuthorityLeavesNextMemberTakesOver() {
        val channel = "F14-F11"
        start(listOf("M01", "M02", "M03", "M04"), 50711)
        call(channel)
        leave("M01", channel)
        assertAuthority("M02", channel)

        leave("M02", channel)

        assertAuthority("M03", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f09_nonAuthorityLeavesAuthorityUnchanged() {
        val channel = "F14-F09"
        start(listOf("M01", "M02", "M03", "M04"), 50661)
        call(channel)

        leave("M04", channel)

        nodes.forEach { node ->
            assertEquals("M01", node.runtime.testAuthorityBeliefModuleId(channel))
        }
        nodes.forEach { assertTalksAndCaptures(it, channel) }
        nodes.forEach { assertEquals("M01", it.runtime.testAuthorityBeliefModuleId(channel)) }
    }

    @Test
    fun f01_coldStartWithoutInitiatorDeviceThreeMembersTalk() {
        val channel = "F14-F01"
        start(listOf("M02", "M03", "M04"), 50721)
        call(channel)

        assertAuthority("M02", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f03_authorityPowerLossDetectedSurvivorsTakeOverAndTalk() {
        val channel = "F14-F03"
        start(listOf("M01", "M02", "M03", "M04"), 50731)
        call(channel)

        leave("M01", channel, evict = false)

        assertAuthority("M02", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f08_lateHelloAndGrantFromFormerAuthorityIgnored() {
        val channel = "F14-F08"
        start(listOf("M01", "M02", "M03", "M04"), 50741)
        call(channel)
        val m01Endpoint = node("M01").localEndpoint
        val m01Port = node("M01").port
        val m03 = node("M03")
        val captured = java.util.concurrent.atomic.AtomicReference<SignalEnvelope?>()
        hub.intercept = { target, msg, _ ->
            if (msg.type == SignalType.HELLO && msg.from.moduleId.value == "M01" && target.port == m03.port) {
                captured.set(msg)
            }
            false
        }
        assertTrue(waitFor(5_000) { maintain(channel); captured.get() != null })
        hub.intercept = null

        leave("M01", channel)
        assertAuthority("M02", channel)

        val stale = requireNotNull(captured.get()).copy(
            timestampMs = System.currentTimeMillis(),
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        m03.runtime.testDeliverHello(
            stale.copy(signature = SignalSecurity.sign(stale, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, m01Port),
        )
        m03.runtime.testInjectFloorGranted(sid, m01Endpoint, m03.localEndpoint, floorVersion = 1_000L, floorEpoch = 1_000L)
        Thread.sleep(500)

        assertEquals("M02", m03.runtime.testAuthorityBeliefModuleId(channel))
        assertFalse("late grant captured", m03.runtime.testIsSessionCapturing(sid))
        assertTrue(pttState(m03) != PttState.TALK)
        assertAuthority("M02", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f08a_wrongTargetSnapshotFromRetiredAuthorityDoesNotChangeAuthority() {
        assertLateClaimIgnored(channel = "F14-F08A", basePort = 50801, targetAdmissionId = "wrong-old-id")
    }

    @Test
    fun f08b_higherEpochSnapshotFromRetiredAuthorityDoesNotDisplaceHealthyAuthority() {
        assertLateClaimIgnored(channel = "F14-F08B", basePort = 50811, targetAdmissionId = null)
    }

    @Test
    fun f08c_lateHelloDoesNotStopTalkingAuthority() {
        val channel = "F14-F08C"
        rejoinFormerAuthority(channel, 50821)
        val m02 = node("M02")
        startTalking(m02, channel)
        injectRetiredAuthorityHello(channel, m02, targetAdmissionId = m02.runtime.testLocalAdmissionId(sid), epochBump = 6L)
        Thread.sleep(400)
        assertEquals("M02", m02.runtime.testAuthorityBeliefModuleId(channel))
        assertEquals(PttState.TALK, pttState(m02))
        assertTrue(m02.runtime.testIsSessionCapturing(sid))
        m02.releasePtt(sid)
    }

    @Test
    fun f08e_nonRetiredMemberHigherRosterWrongTargetDoesNotChangeAuthority() {
        assertMemberHelloIgnored(channel = "F14-F08E", basePort = 50841, validTarget = false)
    }

    @Test
    fun f08f_nonRetiredMemberHigherRosterValidTargetDoesNotChangeAuthority() {
        assertMemberHelloIgnored(channel = "F14-F08F", basePort = 50851, validTarget = true)
    }

    @Test
    fun f08d_lateGrantDenyAndPreemptFromRetiredAuthorityIgnored() {
        val channel = "F14-F08D"
        start(listOf("M01", "M02", "M03", "M04"), 50831)
        call(channel)
        val m01Endpoint = node("M01").localEndpoint
        leave("M01", channel)
        assertAuthority("M02", channel)
        val m03 = node("M03")
        startTalking(m03, channel)
        val requestVersion = m03.runtime.testFloorRequestVersion(sid)
        listOf(SignalType.FLOOR_GRANTED, SignalType.FLOOR_DENY, SignalType.FLOOR_PREEMPTED).forEach { type ->
            m03.runtime.testInjectFloorControl(
                sid,
                type,
                m01Endpoint,
                m03.localEndpoint,
                floorVersion = 1_000L,
                floorEpoch = 1_000L,
                requestVersion = requestVersion,
            )
        }
        Thread.sleep(400)
        assertEquals("M02", m03.runtime.testAuthorityBeliefModuleId(channel))
        assertEquals(PttState.TALK, pttState(m03))
        assertTrue(m03.runtime.testIsSessionCapturing(sid))
        m03.releasePtt(sid)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f10_briefAuthorityNetworkLossKeepsAuthority() {
        val channel = "F14-F10"
        start(listOf("M01", "M02", "M03", "M04"), 50751)
        call(channel)
        val m01Port = node("M01").port
        val marks = nodes.associateWith { synchronized(it.logs) { it.logs.size } }

        hub.intercept = { target, _, from -> target.port == m01Port || from.localPort == m01Port }
        Thread.sleep(STALE_MS / 2)
        hub.intercept = null

        assertAuthority("M01", channel)
        nodes.forEach { assertTalksAndCaptures(it, channel) }
        nodes.forEach { n ->
            assertFalse(
                "${n.moduleId.value} switched authority",
                synchronized(n.logs) { n.logs.drop(marks.getValue(n)).any { it.contains("FLOOR_AUTHORITY_HANDOVER") } },
            )
        }
    }

    @Test
    fun f12_dispatchPreemptsNormalUnderSuccessorAuthority() {
        val channel = "F14-F12"
        start(listOf("M01", "M02", "M03", "M04"), 50761)
        call(channel)
        leave("M01", channel)
        assertAuthority("M02", channel)
        val m03 = node("M03")
        val m04 = node("M04")
        m03.runtime.upsertLocalEndpoint(m03.localEndpoint.endpointId, "Dispatch", true, EndpointPriority.DISPATCH)
        Thread.sleep(200)

        startTalking(m04, channel)
        m03.runtime.pressPtt(sid, EndpointPriority.DISPATCH)

        assertTrue(
            "dispatch preempt m03=${pttState(m03)} m04=${pttState(m04)}",
            waitFor(6_000) {
                pttState(m03) == PttState.TALK && m03.runtime.testIsSessionCapturing(sid) &&
                    !m04.runtime.testIsSessionCapturing(sid)
            },
        )
    }

    @Test
    fun f13a_partitionMinoritySideWithoutAuthorityTakesOverAndTalks() {
        val channel = "F14-F13A"
        start(listOf("M01", "M02", "M03", "M04"), 50781)
        call(channel)
        partition(channel, sideA = setOf("M01", "M02"))

        nodes.filter { it.moduleId.value in setOf("M01", "M02") }.forEach {
            assertEquals("M01", it.runtime.testAuthorityBeliefModuleId(channel))
        }
        listOf(node("M03"), node("M04")).forEach { assertTalksAndCaptures(it, channel) }
    }

    @Test
    fun f13_partitionThenMergeReconvergesSingleAuthority() {
        val channel = "F14-F13"
        start(listOf("M01", "M02", "M03", "M04"), 50771)
        val fullPeers = peers
        call(channel)
        partition(channel, sideA = setOf("M01", "M02"))

        hub.intercept = null
        partitioned = { _, _ -> false }
        peers = fullPeers
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        val expected = listOf("M01", "M02", "M03", "M04")
        val merged = waitFor(MEMBER_EVICT_WAIT_MS) {
            maintain(channel)
            val authority = nodes.map { it.runtime.testAuthorityBeliefModuleId(channel) }.distinct()
            authority.size == 1 &&
                nodes.all { it.runtime.testGroupMemberModuleIds(sid).sorted() == expected } &&
                nodes.all { admissionActive(it) } &&
                nodes.all { node ->
                    expected.all { member ->
                        node.runtime.testActiveAdmissionId(sid, member) != null
                    }
                } &&
                nodes.all { node ->
                    node.runtime.testActiveAdmissionId(sid, node.moduleId.value) ==
                        node.runtime.testLocalAdmissionId(sid)
                }
        }
        if (!merged) dumpLogs()
        assertTrue(
            "merge authority=" + nodes.map {
                it.moduleId.value to (
                    it.runtime.testAuthorityBeliefModuleId(channel) +
                        " roster=" + it.runtime.testGroupMemberModuleIds(sid).sorted() +
                        " local=" + it.runtime.testLocalAdmissionId(sid)
                    )
            },
            merged,
        )
        assertTrue(waitFor(6_000) { nodes.all { floorOwner(it) == null } })
        nodes.forEach { assertTalksAndCaptures(it, channel) }
    }

    private fun partition(channel: String, sideA: Set<String>) {
        val portsA = nodes.filter { it.moduleId.value in sideA }.map { it.port }.toSet()
        hub.intercept = { target, _, from -> (target.port in portsA) != (from.localPort in portsA) }
        partitioned = { a, b -> (a.port in portsA) != (b.port in portsA) }
        nodes.forEach { node ->
            node.replaceDiscoveryPeers(peers.filter { (it.port in portsA) == (node.port in portsA) })
        }
        val sideB = nodes.filter { it.port !in portsA }
        val expectedB = sideB.minOf { it.moduleId.value }
        val split = waitFor(MEMBER_EVICT_WAIT_MS) {
            maintain(channel)
            sideB.all { it.runtime.testAuthorityBeliefModuleId(channel) == expectedB && admissionActive(it) }
        }
        if (!split) dumpLogs()
        assertTrue(
            "partition authority=" + sideB.map {
                it.moduleId.value to it.runtime.testAuthorityBeliefModuleId(channel) +
                    " members=" + it.runtime.testGroupMemberModuleIds(sid).sorted()
            },
            split,
        )
    }

    private fun rejoinFormerAuthority(channel: String, basePort: Int) {
        start(listOf("M01", "M02", "M03", "M04"), basePort)
        val fullPeers = peers
        call(channel)
        leave("M01", channel)
        assertAuthority("M02", channel)
        val m01 = newNode(ModuleId("M01"), basePort, fullPeers)
        nodes.add(0, m01)
        peers = fullPeers
        nodes.forEach { it.replaceDiscoveryPeers(fullPeers) }
        m01.start()
        nodes.forEach { it.runtime.configureChannelMembership(channel, listOf("M01", "M02", "M03", "M04")) }
        val expected = listOf("M01", "M02", "M03", "M04")
        val rejoined = waitFor(15_000) {
            maintain(channel)
            nodes.all { it.runtime.testGroupMemberModuleIds(sid).sorted() == expected && admissionActive(it) }
        }
        if (!rejoined) dumpLogs()
        assertTrue(
            "rejoin members=" + nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() },
            rejoined,
        )
        assertAuthority("M02", channel)
    }

    private fun assertLateClaimIgnored(channel: String, basePort: Int, targetAdmissionId: String?) {
        rejoinFormerAuthority(channel, basePort)
        val m02 = node("M02")
        startTalking(m02, channel)
        val target = targetAdmissionId ?: m02.runtime.testLocalAdmissionId(sid)
        injectRetiredAuthorityHello(channel, m02, target, epochBump = 6L)
        Thread.sleep(400)
        assertEquals(
            "claim changed authority",
            "M02",
            m02.runtime.testAuthorityBeliefModuleId(channel),
        )
        assertEquals(PttState.TALK, pttState(m02))
        assertTrue(m02.runtime.testIsSessionCapturing(sid))
        m02.releasePtt(sid)
        nodes.filter { it.moduleId.value != "M01" }.forEach { assertTalksAndCaptures(it, channel) }
    }

    private fun assertMemberHelloIgnored(channel: String, basePort: Int, validTarget: Boolean) {
        rejoinFormerAuthority(channel, basePort)
        val m02 = node("M02")
        val m03 = node("M03")
        startTalking(m02, channel)
        val target = if (validTarget) m02.runtime.testLocalAdmissionId(sid) else "wrong-old-id"
        val payload = HelloPayload(
            moduleId = "M03",
            endpoints = emptyList(),
            channelId = channel,
            membershipSessionId = sid,
            membershipSessionType = "GROUP",
            rosterEpoch = m02.runtime.testRosterEpoch(sid) + 1,
            floorSnapshot = FloorSnapshotDigest(
                epoch = 40L,
                version = 41L,
                ownerKey = null,
                targetAdmissionId = target,
            ),
        )
        val unsigned = SignalEnvelope(
            type = SignalType.HELLO,
            from = m03.localEndpoint,
            to = m02.localEndpoint,
            sessionId = "hello",
            timestampMs = System.currentTimeMillis(),
            payload = payload.encode(),
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        m02.runtime.testDeliverHello(
            unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, m03.port),
        )
        Thread.sleep(400)
        assertEquals("M02", m02.runtime.testAuthorityBeliefModuleId(channel))
        assertEquals(PttState.TALK, pttState(m02))
        assertTrue(m02.runtime.testIsSessionCapturing(sid))
        m02.releasePtt(sid)
    }

    private fun injectRetiredAuthorityHello(
        channel: String,
        receiver: TestTalkbackNode,
        targetAdmissionId: String?,
        epochBump: Long,
    ) {
        val m01 = node("M01")
        val epoch = 20L
        val payload = HelloPayload(
            moduleId = "M01",
            endpoints = emptyList(),
            channelId = channel,
            membershipSessionId = sid,
            membershipSessionType = "GROUP",
            rosterEpoch = receiver.runtime.testRosterEpoch(sid),
            floorSnapshot = FloorSnapshotDigest(
                epoch = epoch + epochBump,
                version = epoch + epochBump + 1L,
                ownerKey = null,
                targetAdmissionId = targetAdmissionId,
            ),
        )
        val unsigned = SignalEnvelope(
            type = SignalType.HELLO,
            from = m01.localEndpoint,
            to = receiver.localEndpoint,
            sessionId = "hello",
            timestampMs = System.currentTimeMillis(),
            payload = payload.encode(),
            nonce = UUID.randomUUID().toString(),
            signature = "",
        )
        receiver.runtime.testDeliverHello(
            unsigned.copy(signature = SignalSecurity.sign(unsigned, "test-secret")),
            PeerTarget(TestTalkbackNode.TEST_HOST, m01.port),
        )
    }

    private fun start(ids: List<String>, basePort: Int) {
        val modules = ids.map { ModuleId(it) }
        peers = TestTalkbackNode.allPeers(*modules.mapIndexed { i, m -> m to (basePort + i) }.toTypedArray())
        modules.forEachIndexed { i, module -> nodes += newNode(module, basePort + i, peers) }
        nodes.forEach { it.start() }
    }

    private fun newNode(module: ModuleId, port: Int, discovery: List<ModulePresence>) =
        TestTalkbackNode(
            RuntimeEnvironment.getApplication(),
            module,
            port,
            hub,
            discovery,
            heartbeatIntervalMs = 450,
            cleanupIntervalMs = 650,
            moduleStaleMs = STALE_MS,
        )

    private fun node(moduleId: String) = nodes.first { it.moduleId.value == moduleId }

    private fun assertAuthority(expected: String, channel: String) {
        nodes.forEach { node ->
            val ok = waitFor(10_000) {
                maintain(channel)
                node.runtime.testAuthorityBeliefModuleId(channel) == expected
            }
            if (!ok) dumpLogs()
            assertTrue(
                "${node.moduleId.value} authority=${node.runtime.testAuthorityBeliefModuleId(channel)} all=" +
                    nodes.map { it.moduleId.value to it.runtime.testAuthorityBeliefModuleId(channel) },
                ok,
            )
        }
    }

    private fun dumpLogs() {
        nodes.forEach { n ->
            java.io.File("build/f14-${n.moduleId.value}.log").writeText(synchronized(n.logs) { n.logs.joinToString("\n") })
        }
    }

    private fun call(channel: String) {
        val host = nodes[0]
        host.runtime.configureChannelMembership(channel, nodes.map { it.moduleId.value })
        sid = requireNotNull(
            host.runtime.groupCall(host.localEndpoint, nodes.drop(1).map { it.localEndpoint }, channel),
        )
        val ok = waitFor(10_000) { nodes.all { admissionActive(it) } }
        if (!ok) dumpLogs()
        maintain(channel)
        assertTrue(
            "admission=" + nodes.map { it.moduleId.value to it.runtime.testLocalFloorAdmissionState(sid) },
            ok,
        )
    }

    private fun leave(
        moduleId: String,
        channel: String,
        evict: Boolean = true,
        afterStop: () -> Unit = {},
    ) {
        val leaving = node(moduleId)
        nodes.remove(leaving)
        leaving.stop()
        afterStop()
        peers = peers.filter { it.moduleId.value != moduleId }
        val survivors = peers
        nodes.forEach {
            it.replaceDiscoveryPeers(survivors)
            it.refreshDiscovery()
        }
        if (evict) {
            nodes.forEach { it.runtime.testEvictGroupMember(sid, moduleId) }
        } else {
            nodes.forEach { it.runtime.simulateRemoteIceState(moduleId, "FAILED") }
        }
        val expected = nodes.map { it.moduleId.value }.sorted()
        Thread.sleep(STALE_MS + 500)
        val converged = waitFor(if (evict) 10_000 else MEMBER_EVICT_WAIT_MS) {
            maintain(channel)
            nodes.all {
                it.runtime.testGroupMemberModuleIds(sid).sorted() == expected && admissionActive(it)
            }
        }
        if (!converged) dumpLogs()
        assertTrue(
            "leave $moduleId members=" + nodes.map { it.moduleId.value to it.runtime.testGroupMemberModuleIds(sid).sorted() },
            converged,
        )
    }

    private fun maintain(channel: String) {
        nodes.forEach { it.refreshDiscovery() }
        nodes.forEach { it.runtime.reconcileGroupMeshSync(channel) }
        nodes.forEach { node ->
            nodes.filter { it != node }.forEach { peer ->
                val edge = node.moduleId.value + ">" + peer.moduleId.value
                if (!partitioned(node, peer)) {
                    failedEdges.remove(edge)
                    node.runtime.simulateRemoteIceState(peer.moduleId.value, "CONNECTED")
                } else if (failedEdges.add(edge)) {
                    node.runtime.simulateRemoteIceState(peer.moduleId.value, "FAILED")
                }
            }
        }
        nodes.forEach { it.runtime.testRebroadcastHello() }
        Thread.sleep(150)
    }

    private fun assertTalksAndCaptures(node: TestTalkbackNode, channel: String) {
        startTalking(node, channel)
        node.releasePtt(sid)
        assertTrue(
            "${node.moduleId.value} release timeout",
            waitFor(6_000) { nodes.all { floorOwner(it) == null } },
        )
    }

    private fun startTalking(node: TestTalkbackNode, channel: String) {
        val id = node.moduleId.value
        assertTrue(
            "$id floor control not observed",
            waitFor(8_000) {
                maintain(channel)
                node.runtime.testGroupFloorControlObserved(sid)
            },
        )
        node.pressPtt(sid)
        val talking = waitFor(6_000) {
            pttState(node) == PttState.TALK && node.runtime.testIsSessionCapturing(sid)
        }
        if (!talking) {
            dumpLogs()
            val tail = synchronized(node.logs) {
                node.logs.filter { it.contains("FLOOR_REQUEST_SEND") || it.contains("PTT_GATE") }.takeLast(6)
            }
            throw AssertionError("$id talk timeout state=${pttState(node)} logs=$tail")
        }
    }

    private fun pttState(node: TestTalkbackNode): PttState? =
        node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }?.localPttState

    private fun floorOwner(node: TestTalkbackNode): String? =
        node.runtime.sessionSnapshots().firstOrNull { it.sessionId == sid }?.protocolFloorOwnerKey

    private fun admissionActive(node: TestTalkbackNode): Boolean =
        node.runtime.testLocalFloorAdmissionState(sid) == LocalFloorAdmissionState.ACTIVE

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + ms
        do {
            if (cond()) return true
            Thread.sleep(50)
        } while (System.currentTimeMillis() < deadline)
        return false
    }

    private companion object {
        const val STALE_MS = 1_500L

        /** Production GROUP failure detection: 9 s hello-missing suspect + 27 s suspect-to-evict. */
        const val MEMBER_EVICT_WAIT_MS = 50_000L
    }
}

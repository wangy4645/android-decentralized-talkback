package com.talkback.core.webrtc

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class StubMicTrackIsolationTest {
    @Before
    fun setUp() {
        StubSharedLocalAudio.resetForTest()
    }

    @After
    fun tearDown() {
        StubSharedLocalAudio.resetForTest()
    }

    @Test
    fun u14_createGroupPcKeepsUnicastTrackEnabled() {
        val unicast = StubWebRtcAudioEngine("M03")
        unicast.startCapture()
        assertTrue(unicast.localMicTrackEnabled())
        val unicastTrackId = unicast.localMicTrackId()

        val group = StubWebRtcAudioEngine("M02")
        assertFalse(group.localMicTrackEnabled())
        assertNotEquals(unicastTrackId, group.localMicTrackId())
        assertTrue(unicast.localMicTrackEnabled())
        assertTrue(unicast.isCapturing())

        group.release()
        unicast.release()
    }

    @Test
    fun u15_releaseGroupPcKeepsUnicastTrackEnabled() {
        val unicast = StubWebRtcAudioEngine("M03")
        unicast.startCapture()
        val group = StubWebRtcAudioEngine("M02")
        group.release()
        assertTrue(unicast.localMicTrackEnabled())
        assertTrue(unicast.isCapturing())
        unicast.release()
    }

    @Test
    fun u16_groupStopCaptureDoesNotDisableUnicastTrack() {
        val unicast = StubWebRtcAudioEngine("M03")
        unicast.startCapture()
        val group = StubWebRtcAudioEngine("M02")
        group.startCapture()
        assertTrue(group.localMicTrackEnabled())
        group.stopCapture()
        assertFalse(group.localMicTrackEnabled())
        assertTrue(unicast.localMicTrackEnabled())
        group.release()
        unicast.release()
    }

    @Test
    fun u17_unicastMuteSurvivesGroupLifecycle() {
        val unicast = StubWebRtcAudioEngine("M03")
        unicast.startCapture()
        unicast.setMuted(true)
        assertFalse(unicast.localMicTrackEnabled())

        val group = StubWebRtcAudioEngine("M02")
        group.startCapture()
        group.stopCapture()
        group.release()

        assertFalse(unicast.localMicTrackEnabled())
        unicast.setMuted(false)
        assertTrue(unicast.localMicTrackEnabled())
        unicast.release()
    }
}

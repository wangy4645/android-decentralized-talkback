package com.talkback.core.webrtc

import android.util.Log
import com.talkback.BuildConfig
import com.talkback.core.conference.session.integration.D2SendChainRuntime
import com.talkback.core.conference.session.integration.MeetingProductMediaShadow

/**
 * Team echo/AEC candidate APK ([BuildConfig.ECHO_AEC_TEAM_CANDIDATE]).
 *
 * Shared [WebRtcSharedFactory] ADM: one process-wide JavaAudioDeviceModule. On candidate builds,
 * hardware AEC is not requested at ADM create time, so **all** capture routed through that ADM is
 * affected until cold start — including Profile01 multicast conference TX, 1:1 / mesh WebRTC voice
 * ([RealWebRtcAudioEngine]), and any other peer connection using the shared factory. PTT / local
 * capture paths that do **not** use WebRTC ADM are unchanged. Five-device acceptance decides
 * whether production should adopt the same default.
 */
object EchoAecCandidateConfig {
  /**
   * Step-B locate experiment (legacy): when false on candidate, [RealWebRtcAudioEngine] does not attach
   * [org.webrtc.AudioTrackSink] on remote receive tracks (avoids playout-thread → signaling JNI
   * deadlock with M1 AAR). Bypasses MCU-lite inbound taps, mesh receive-path PCM liveness, and
   * program-floor inbound taps. Unchanged: multicast TX (APM_OUT/POST_APM), reverse feed, WebRTC encode.
   * Set prop to 1 after Step-A fix to re-enable.
   */
  const val PROP_REMOTE_PCM_CALLBACK = "debug.talkback.echo.remote_pcm_callback"

  /** step3 lease reverse inject + POST mux require STEP3_ISO seam and M1 hybrid .so. */
  val active: Boolean
    get() = BuildConfig.ECHO_AEC_TEAM_CANDIDATE

  /**
   * Remote receive [AudioTrack] PCM tap (addSink). Always true on non-candidate builds.
   * On candidate: default true after Step A (cached program sender + single addSink per track);
   * set prop to 0 to reproduce Step-B bypass. Non-candidate builds always true.
   */
  val remoteReceivePcmCallbackEnabled: Boolean
    get() = if (!active) true else remoteReceivePcmCallbackEnabledInternal

  @Volatile
  private var remoteReceivePcmCallbackEnabledInternal: Boolean = true

  fun applyOptionalDebugSystemProperties() {
    if (!active) return
    remoteReceivePcmCallbackEnabledInternal =
      DebugSystemProperties.flagEnabled(
        PROP_REMOTE_PCM_CALLBACK,
        defaultWhenUnset = true,
      )
  }

  fun logStartupConfig() {
    if (!active) return
    runCatching {
      Log.i(
        MeetingProductMediaShadow.LOG_TAG,
        "PROFILE01_SHADOW_RUNTIME phase=ECHO_AEC_CANDIDATE_CONFIG " +
          "flavor=echo_team_candidate " +
          "step3Iso=${BuildConfig.STEP3_ISO} " +
          "deviceModel=${AecExperimentRuntime.safeBuildModel() ?: "unknown"} " +
          "requestedUseHwAec=${AecExperimentRuntime.useHardwareAcousticEchoCanceler} " +
          "postApmMux=${D2SendChainRuntime.postApmMuxEnabled} " +
          "captureObserve=${D2SendChainRuntime.captureChainObserveEnabled} " +
          "txPathTelemetry=${D2SendChainRuntime.txPathTelemetryEnabled} " +
          "remoteReceivePcmCallback=${remoteReceivePcmCallbackEnabled} " +
          "remotePcmCallbackProp=$PROP_REMOTE_PCM_CALLBACK " +
          "note=reverse_inject_and_post_mux_do_not_require_capture_observe",
      )
      if (!remoteReceivePcmCallbackEnabled) {
        Log.w(
          MeetingProductMediaShadow.LOG_TAG,
          "PROFILE01_SHADOW_RUNTIME phase=ECHO_CANDIDATE_BYPASS " +
            "remoteReceivePcmCallback=false " +
            "bypassed=MCU_LITE_INBOUND,RECEIVE_PATH_PCM,PROGRAM_FLOOR_INBOUND " +
            "intact=MULTICAST_TX_POST_APM,REVERSE_FEED,WEBRTC_PLAYBACK",
        )
      }
    }
  }
}
package com.talkback.appprod

import android.app.Application
import android.content.Context
import com.talkback.appprod.data.TaskProfileManager
import com.talkback.appprod.ui.AppLocaleController
import com.talkback.appprod.endpointtext.ChannelConversationStore
import com.talkback.appprod.endpointtext.ConversationStore
import com.talkback.appprod.endpointtext.MessageAttachmentStorage
import com.talkback.appprod.endpointtext.MessagePersistence
import com.talkback.appprod.endpointtext.EndpointTextInboundNotifier
import com.talkback.appprod.runtime.TalkbackRuntimeManager
import com.talkback.core.conference.aqc.AqcRuntime
import com.talkback.core.conference.session.integration.MixCombineModeFieldExperiment
import com.talkback.core.conference.session.integration.MixOutputMakeupFieldExperiment
import com.talkback.core.conference.session.integration.D2CaptureObserveBridge
import com.talkback.core.conference.session.integration.D2SendChainRuntime
import com.talkback.core.webrtc.AecExperimentRuntime
import com.talkback.core.webrtc.EchoAecCandidateConfig
import com.talkback.core.webrtc.CapturePcmAbDiagnostic
import com.talkback.core.conference.session.integration.M01GatedTxEncodeLevelRuntime
import com.talkback.core.conference.session.integration.ShadowTxEncodePcmFieldCapture
import java.io.File
import kotlinx.coroutines.MainScope

class TalkbackApp : Application() {
    lateinit var runtimeManager: TalkbackRuntimeManager
        private set

    /**
     * Message stores must not touch [getFilesDir] in Application `<init>` —
     * base Context is not attached until after [attachBaseContext].
     */
    val messagePersistence by lazy { MessagePersistence(this) }
    val messageAttachmentStorage by lazy { MessageAttachmentStorage.fromContext(this) }
    val conversationStore by lazy { ConversationStore(messagePersistence) }
    val channelConversationStore by lazy { ChannelConversationStore(messagePersistence) }

    lateinit var endpointTextInboundNotifier: EndpointTextInboundNotifier
        private set

    var serviceRunning: Boolean = false
        internal set

    var lastServiceBroadcastState: String = com.talkback.appprod.service.TalkbackForegroundService.STATE_STOPPED
        internal set

    var lastServiceBroadcastDetail: String = ""
        internal set

    override fun attachBaseContext(base: Context) {
        AppLocaleController.applyStored(base)
        super.attachBaseContext(base)
    }

    override fun onCreate() {
        super.onCreate()
        // Opt-in only: unset debug.talkback.aqc.* keeps AQC flags at production defaults (off).
        AecExperimentRuntime.applyOptionalDebugSystemProperties()
        AqcRuntime.applyOptionalDebugSystemProperties()
        ShadowTxEncodePcmFieldCapture.installApplicationContext(this)
        ShadowTxEncodePcmFieldCapture.applyOptionalDebugSystemProperties()
        M01GatedTxEncodeLevelRuntime.applyOptionalDebugSystemProperties()
        D2SendChainRuntime.applyOptionalDebugSystemProperties()
        EchoAecCandidateConfig.applyOptionalDebugSystemProperties()
        EchoAecCandidateConfig.logStartupConfig()
        if (D2SendChainRuntime.captureChainObserveEnabled) {
            CapturePcmAbDiagnostic.enabled = true
            D2CaptureObserveBridge.installIfNeeded()
        } else {
            CapturePcmAbDiagnostic.enabled = false
            D2CaptureObserveBridge.clear()
        }
        // Mix A/B: filesDir/mix_combine_field.flag → AVG|SUM; missing → keep EQUAL_WEIGHT_AVERAGE.
        MixCombineModeFieldExperiment.applyFromPrivateFlagFile(
            File(filesDir, MixCombineModeFieldExperiment.FIELD_FLAG_FILE_NAME),
        )
        MixOutputMakeupFieldExperiment.applyFromPrivateFlagFile(
            File(filesDir, MixOutputMakeupFieldExperiment.FIELD_FLAG_FILE_NAME),
        )
        runtimeManager = TalkbackRuntimeManager(this)
        messagePersistence.onAttachmentPathsEvicted = { paths ->
            paths.forEach { path ->
                if (messagePersistence.countAttachmentPathReferences(path) == 0) {
                    messageAttachmentStorage.deleteFileAtPath(path)
                }
            }
        }
        messageAttachmentStorage.sweepPartialFiles(120_000L)
        endpointTextInboundNotifier = EndpointTextInboundNotifier(this, MainScope())
        TaskProfileManager(this).ensureInitialized()
    }

    companion object {
        fun get(context: android.content.Context): TalkbackApp =
            context.applicationContext as TalkbackApp
    }
}

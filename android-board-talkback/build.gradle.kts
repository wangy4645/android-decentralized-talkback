plugins {
    id("com.android.library") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.24"
}

android {
    namespace = "com.talkback"
    compileSdk = 34

    buildFeatures {
        buildConfig = true
    }

    flavorDimensions += "webrtc"
    productFlavors {
        create("f8prod") {
            dimension = "webrtc"
            isDefault = true
            buildConfigField("boolean", "STEP3_ISO", "false")
            buildConfigField("boolean", "ECHO_AEC_TEAM_CANDIDATE", "false")
        }
        create("step3iso") {
            dimension = "webrtc"
            buildConfigField("boolean", "STEP3_ISO", "true")
            buildConfigField("boolean", "ECHO_AEC_TEAM_CANDIDATE", "false")
            ndk {
                abiFilters.clear()
                abiFilters += "arm64-v8a"
            }
        }
        create("f8reversem1") {
            dimension = "webrtc"
            buildConfigField("boolean", "STEP3_ISO", "false")
            buildConfigField("boolean", "ECHO_AEC_TEAM_CANDIDATE", "false")
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
            }
        }
        create("f8prodm1") {
            dimension = "webrtc"
            // Team echo/AEC candidate: prod applicationId, M1 .so, step3 lease reverse + POST mux defaults.
            buildConfigField("boolean", "STEP3_ISO", "true")
            buildConfigField("boolean", "ECHO_AEC_TEAM_CANDIDATE", "true")
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    sourceSets {
        getByName("f8prod") {
            java.srcDir("src/webrtc-apm-pcm-bridge/java")
        }
        getByName("f8reversem1") {
            java.srcDir("src/f8prod/java")
            java.srcDir("src/webrtc-apm-pcm-bridge/java")
        }
        getByName("f8prodm1") {
            java.srcDir("src/step3iso/java")
            java.srcDir("src/webrtc-apm-pcm-bridge/java")
        }
    }

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/androidTest/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // AQC Phase 2 desk gate: avoid compiling unrelated stale unit tests.
    // Usage: ./gradlew :android-board-talkback:testDebugUnitTest -PaqcDeskOnly --tests "com.talkback.core.conference.aqc.*"
    if (project.hasProperty("aqcDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(
                listOf("src/test/java/com/talkback/core/conference/aqc"),
            )
        }
        logger.lifecycle("aqcDeskOnly: unit test sources limited to com.talkback.core.conference.aqc")
    }
    // B-R per-source playout restore desk gate (avoid unrelated stale unit tests).
    if (project.hasProperty("playoutBrDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-playout-br/java"))
        }
        logger.lifecycle("playoutBrDeskOnly: unit test sources limited to src/test-playout-br")
    }
    // Mix A/B combine-mode desk (avoid unrelated stale unit tests).
    if (project.hasProperty("mixAbDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-mix-ab/java"))
        }
        logger.lifecycle("mixAbDeskOnly: unit test sources limited to src/test-mix-ab")
    }
    if (project.hasProperty("b1DeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-b1-observe/java"))
        }
        logger.lifecycle("b1DeskOnly: unit test sources limited to src/test-b1-observe")
    }
    if (project.hasProperty("step3LeaseDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-step3-lease/java"))
        }
        logger.lifecycle("step3LeaseDeskOnly: unit test sources limited to src/test-step3-lease")
    }
    if (project.hasProperty("groupIceChannelSyncOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-group-ice-channel-sync/java"))
        }
        logger.lifecycle("groupIceChannelSyncOnly: unit test sources limited to src/test-group-ice-channel-sync")
    }
    if (project.hasProperty("profile01RejoinDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-profile01-rejoin/java"))
        }
        logger.lifecycle("profile01RejoinDeskOnly: unit test sources limited to src/test-profile01-rejoin")
    }
    // Profile01 supplement delivery gate: PR-2 coordinator tests + desk + bridge (no stale unit tests).
    // ./gradlew :android-board-talkback:testDebugUnitTest -Pprofile01SupplementDeliveryGate --tests "com.talkback.core.conference.session.integration.*"
    if (
        project.hasProperty("profile01SupplementDeliveryGate") ||
            project.hasProperty("profile01SupplementPr2Only")
    ) {
        sourceSets.getByName("test") {
            java.setSrcDirs(
                listOf(
                    "src/test-profile01-supplement-pr2/java",
                    "src/test-profile01-supplement-delivery-gate/java",
                ),
            )
        }
        logger.lifecycle(
            "profile01SupplementDeliveryGate: PR-2 + desk + bridge + establishment fixtures only",
        )
    }
    if (project.hasProperty("catalogL1bDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf("src/test-catalog-l1b/java"))
        }
        logger.lifecycle("catalogL1bDeskOnly: unit test sources limited to src/test-catalog-l1b")
    }
    if (project.hasProperty("mediaLifecycleDeskOnly")) {
        sourceSets.getByName("test") {
            java.setSrcDirs(
                listOf(
                    "src/test/java/com/talkback/core/media",
                    "src/test-gplb-hold/java",
                ),
            )
        }
        logger.lifecycle("mediaLifecycleDeskOnly: unit test sources limited to media + gplb-hold")
    }
    // EP operator authority batch (field helper): compile only the establishment harness + signing fixtures,
    // skipping unrelated stale unit tests. Used by scripts/ep-establishment-operator-authority-batch.ps1.
    // Kotlin compile does not honour include/exclude filters on Android source sets, so named gates stage
    // the exact files they need into an isolated source root (unrelated stale unit tests are skipped).
    val unitTestFileGates: Map<String, List<String>> =
        mapOf(
            // scripts/ep-establishment-operator-authority-batch.ps1
            "epAuthorityOnly" to
                listOf(
                    "com/talkback/core/session/gbc/trust/profile/OperationalProfileTestSigning.kt",
                    "com/talkback/core/session/gbc/trust/profile/establishment/EstablishmentProfileRevisionFixtureSupport.kt",
                    "com/talkback/core/session/gbc/trust/profile/establishment/EstablishmentOperatorAuthorityFieldHarness.kt",
                    "com/talkback/core/session/gbc/trust/profile/establishment/EstablishmentOperatorAuthorityFieldHarnessTest.kt",
                ),
            "linkQualificationDeskOnly" to
                listOf(
                    "com/talkback/core/signaling/link/LinkQualificationTrackerTest.kt",
                ),
            "postMeetingGroupRecoveryDeskOnly" to listOf(
                "com/talkback/app/PostMeetingChannelGroupRecoveryDeskTest.kt",
                "com/talkback/app/TestTalkbackNode.kt",
                "com/talkback/core/discovery/FixedDiscoveryService.kt",
                "com/talkback/core/signaling/InMemorySignalingHub.kt",
            ),
            "serviceRestartS0DeskOnly" to
                listOf(
                    "com/talkback/app/ServiceRestartLifecycleIntegrationTest.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "serviceRestartS02DeskOnly" to
                listOf(
                    "com/talkback/core/signaling/UdpSignalingChannelStopLifecycleDeskTest.kt",
                    "com/talkback/core/signaling/UdpSignalingChannelSendErrorFormatTest.kt",
                ),
            "groupL0IceRestartDeskOnly" to
                listOf(
                    "com/talkback/core/session/GroupL0IceRestartAdmissionTest.kt",
                    "com/talkback/core/webrtc/IceRestartPrepareDecisionTest.kt",
                    "com/talkback/core/webrtc/SrdAdmissionDecisionTest.kt",
                ),
            "cutoverOwnershipDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/cutover/AudibleOwnershipControllerTest.kt",
                    "com/talkback/core/conference/session/integration/cutover/MulticastAudibleAutomaticCutoverTest.kt",
                    "com/talkback/core/conference/session/integration/cutover/MulticastAudibleCutoverReevaluationTest.kt",
                ),
            "productionPlayoutWriteDeskOnly" to
                listOf(
                    "com/talkback/core/conference/runtime/ProductionPlayoutWriteTelemetryDeskTest.kt",
                ),
            "productionPlayoutTickDeskOnly" to
                listOf(
                    "com/talkback/core/conference/runtime/ProductionPlayoutTickTelemetryDeskTest.kt",
                ),
            "productionPlayoutDeadlineDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/ProductionPlayoutDeadlinePumpTest.kt",
                    "com/talkback/core/conference/session/integration/ProductionPlayoutDeadlineIsolationDeskTest.kt",
                    "com/talkback/core/conference/session/integration/Profile01ShadowSr4PlayTest.kt",
                    "com/talkback/core/conference/runtime/ProductionPlayoutTickTelemetryDeskTest.kt",
                ),
            "conferenceUiRosterDeskOnly" to
                listOf(
                    "com/talkback/core/session/ConferenceParticipantManagerTest.kt",
                    "com/talkback/core/session/ConferenceParticipantProjectorTest.kt",
                    "com/talkback/core/session/ConferenceLeaveRejoinTombstoneTest.kt",
                    "com/talkback/core/session/ConferenceAdmittedMembershipTest.kt",
                    "com/talkback/core/session/ConferenceRuntimeProjectorTest.kt",
                    "com/talkback/core/session/GroupMembershipSupportTest.kt",
                ),
            "conferenceMembershipSnapshotAuthorityDeskOnly" to
                listOf(
                    "com/talkback/app/ConferenceMembershipSnapshotAuthorityDeskTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "conferenceLeaveSignalAdmissionDeskOnly" to
                listOf(
                    "com/talkback/app/ConferenceLeaveSignalAdmissionDeskTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "conferenceCancelRejoinDeskOnly" to
                listOf(
                    "com/talkback/app/ConferenceCancelRejoinTest.kt",
                    "com/talkback/app/TalkbackCoordinatorIntegrationTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "conferenceWifiRejoinDeskOnly" to
                listOf(
                    "com/talkback/core/session/ConferenceHostRejoinOfferConvergenceContractTest.kt",
                    "com/talkback/core/session/ConferenceRealizationLineageTest.kt",
                    "com/talkback/core/session/ConferenceSameSessionRejoinAcceptanceTest.kt",
                ),
            "channelTaskDeskOnly" to
                listOf(
                    "com/talkback/core/channeltask/ChannelTaskControllerTest.kt",
                    "com/talkback/core/channeltask/ChannelTaskSyncDeskTest.kt",
                    "com/talkback/core/channeltask/ChannelTaskFanoutLimiterTest.kt",
                    "com/talkback/core/model/ChannelTaskPayloadsTest.kt",
                    "com/talkback/app/ChannelTaskCoordinatorIntegrationTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "authorityDigestPlaneDeskOnly" to
                listOf(
                    "com/talkback/core/model/AuthorityDigestFreshnessTest.kt",
                    "com/talkback/core/session/HelloAuthorityDigestClassifierTest.kt",
                    "com/talkback/core/session/AuthorityDigestFreshnessConvergenceTest.kt",
                    "com/talkback/core/session/MembershipDigestSupportTest.kt",
                    "com/talkback/core/session/MembershipAuthorityResolverTest.kt",
                    "com/talkback/core/session/MembershipAuthorityResolveTraceTest.kt",
                ),
            "profile01SourceMembershipDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/MeetingProfile01SourceMembershipContextRepublicationTest.kt",
                ),
            "sourceRetrySameHeadDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/SourceRetrySameHeadCoalescerTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01SourceRetrySameHeadCoalescingDeskTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01SourceOriginEligibilityContinuationTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01SourceOriginBridgeTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01SourceGenerationAuthorityTest.kt",
                    "com/talkback/core/conference/session/integration/Profile01SourceIncarnationOnMediaKeyEpochTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01PendingSourceAwaitingMembershipDeskTest.kt",
                ),
            "sourceFact9ObligationDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/SourceDeclarationSameObligationCoalescerTest.kt",
                ),
            "acceptBindDrainAttributionDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/AcceptBindDrainAttributionTest.kt",
                ),
            "coordinatorTaskAttributionDeskOnly" to
                listOf(
                    "com/talkback/core/util/CoordinatorTaskAttributionTest.kt",
                    "com/talkback/core/conference/session/profile01/wire/Profile01WireCborDecoderObserveIdentityTest.kt",
                ),
            "profile01HeadObligationDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/Profile01HeadSupplementObligationTest.kt",
                ),
            "profile01CommitDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/Profile01CommitConvergenceDeskTest.kt",
                    "com/talkback/core/conference/session/integration/Profile01HeadSupplementObligationTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01MembershipOriginBridgeTest.kt",
                    "com/talkback/core/conference/session/CatalogExpectationL1bDeskTest.kt",
                    "com/talkback/core/conference/session/integration/cutover/MulticastAudibleCutoverReadinessTest.kt",
                ),
            "meetingOriginAuthorityDeskOnly" to
                listOf(
                    "com/talkback/core/session/MeetingOriginAuthorityTest.kt",
                ),
            "profile01MediaKeyHeadReorderDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/Profile01MediaKeyPackageHeadAlignmentTest.kt",
                    "com/talkback/core/conference/session/integration/MeetingProfile01MediaKeyPackageHeadReorderTest.kt",
                    "com/talkback/core/conference/session/profile01/wire/Profile01P1DProductionIngressHarness.kt",
                    "com/talkback/core/conference/session/profile01/Profile01Q5CryptoVectorFixtures.kt",
                    "com/talkback/core/session/gbc/**",
                ),
            "profile01EpochSuccessorDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/Profile01EpochSuccessorTxRxLifecycleDeskTest.kt",
                ),
            "groupInboundSdpRosterMismatchDeskOnly" to
                listOf(
                    "com/talkback/core/session/GroupPairwiseNegotiationAuthorityTest.kt",
                ),
            "profile01A1MediaCommitDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/Profile01A1MediaCommitFenceDeskTest.kt",
                ),
            "aqcRcaObserveDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/integration/aqc/AqcRcaObserveDeskTest.kt",
                ),
            "aqcPlayoutContinuityDeskOnly" to
                listOf(
                    "com/talkback/core/conference/session/D1EmptyTickPlayoutFillDeskTest.kt",
                    "com/talkback/core/conference/session/integration/ProductionPlayoutDeadlinePumpTest.kt",
                ),
            "gkeDeskOnly" to
                listOf(
                    "com/talkback/core/session/gbc/trust/group/**",
                ),
            "a7LifecycleDeskOnly" to
                listOf(
                    "com/talkback/core/conference/lifecycle/ConferenceGroupReclaimDecisionTest.kt",
                    "com/talkback/core/conference/lifecycle/ConferenceInboundHangupDecisionTest.kt",
                    "com/talkback/governance/transition/MeetingStartTerminalHandoffDeskTest.kt",
                ),
            "conferenceAdmitReclaimDeskOnly" to
                listOf(
                    "com/talkback/core/conference/lifecycle/ConferenceGroupReclaimDecisionTest.kt",
                    "com/talkback/app/ConferenceAdmitWindowGroupReclaimDeskTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "groupSessionIdentityPr1DeskOnly" to
                listOf(
                    "com/talkback/core/session/GroupSessionMeshIdentityTest.kt",
                    "com/talkback/core/session/GroupChannelAuthorityTest.kt",
                    "com/talkback/app/GroupSessionIdentityE2IntegrationTest.kt",
                    "com/talkback/app/UnicastPttRecoveryIntegrationTest.kt",
                    "com/talkback/app/UnicastAnswerAdmissionIntegrationTest.kt",
                    "com/talkback/app/UnicastSuspendedGroupIsolationIntegrationTest.kt",
                    "com/talkback/core/webrtc/StubMicTrackIsolationTest.kt",
                    "com/talkback/core/webrtc/SrdAdmissionDecisionTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "taskProfilePriorityPr2DeskOnly" to
                listOf(
                    "com/talkback/core/model/EndpointPriorityNormalizationTest.kt",
                    "com/talkback/core/model/FloorPayloadTest.kt",
                    "com/talkback/core/model/HelloPayloadTest.kt",
                ),
            "floorLifecyclePr3DeskOnly" to
                listOf(
                    "com/talkback/core/session/GroupFloorAdmissionSupportTest.kt",
                    "com/talkback/core/session/GroupFloorAdmissionAuthorityMigrationTest.kt",
                    "com/talkback/core/model/MembershipSnapshotAdmissionFactsTest.kt",
                    "com/talkback/app/FloorAdmissionB12RecoveryIntegrationTest.kt",
                    "com/talkback/app/FloorAdmissionB12FinalIntegrationTest.kt",
                    "com/talkback/app/FloorAdmissionB13RestartIntegrationTest.kt",
                    "com/talkback/app/FloorBoundaryIntegrationTest.kt",
                    "com/talkback/app/FloorAdmissionPendingConfirmIntegrationTest.kt",
                    "com/talkback/app/GroupFloorAdmissionFinalFixIntegrationTest.kt",
                    "com/talkback/core/ptt/FloorRequestVersionSourceTest.kt",
                    "com/talkback/core/ptt/FloorOperationTokenRegistryTest.kt",
                    "com/talkback/core/ptt/PttStateMachineTest.kt",
                    "com/talkback/core/ptt/FloorOwnerTest.kt",
                    "com/talkback/core/ptt/FloorOwnerArbitrationTest.kt",
                    "com/talkback/core/ptt/FloorOwnerGrantCommitTest.kt",
                    "com/talkback/core/ptt/FloorStateTest.kt",
                    "com/talkback/core/ptt/FloorPriorityPolicyTest.kt",
                    "com/talkback/core/model/FloorPayloadTest.kt",
                    "com/talkback/app/FloorLateGrantAuthorityIntegrationTest.kt",
                    "com/talkback/app/FloorLateGrantDiscardIntegrationTest.kt",
                    "com/talkback/app/FloorPr3A1RegressionIntegrationTest.kt",
                    "com/talkback/app/FloorPreemptReviewIntegrationTest.kt",
                    "com/talkback/app/FloorOrderIntegrationTest.kt",
                    "com/talkback/core/session/GroupPcLineageBindingSupportTest.kt",
                    "com/talkback/app/FloorLiveReviewIntegrationTest.kt",
                    "com/talkback/app/FloorStaleHelloIntegrationTest.kt",
                    "com/talkback/app/FloorRuntimeRestartIntegrationTest.kt",
                    "com/talkback/app/GroupEngineReleaseIntegrationTest.kt",
                    "com/talkback/app/FloorRequestVersionRuntimeContinuityIntegrationTest.kt",
                    "com/talkback/app/FloorRequestVersionPersistencePressIntegrationTest.kt",
                    "com/talkback/app/FloorAuthorityParticipationIntegrationTest.kt",
                    "com/talkback/app/FloorPr4ReviewIntegrationTest.kt",
                    "com/talkback/app/FloorPr4RapidPressIntegrationTest.kt",
                    "com/talkback/app/FloorPcUnavailableIntegrationTest.kt",
                    "com/talkback/app/FloorNaturalE4IntegrationTest.kt",
                    "com/talkback/app/FloorPr3A1LifecycleIntegrationTest.kt",
                    "com/talkback/app/FloorInvariantIntegrationTest.kt",
                    "com/talkback/app/UnicastPttRecoveryIntegrationTest.kt",
                    "com/talkback/app/GroupFloorAuthorityFailoverIntegrationTest.kt",
                    "com/talkback/core/ptt/GroupFloorControllerTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "presenceStarDeskOnly" to
                listOf(
                    "com/talkback/core/session/ConferencePresenceStarReadContractTest.kt",
                    "com/talkback/core/session/ConferencePresenceRecoveringSemanticsTest.kt",
                    "com/talkback/core/session/ConferencePresenceAnchorViaAnchorTest.kt",
                    "com/talkback/core/session/ConferencePerEdgeMediaFactPFixturesTest.kt",
                ),
            "groupWifiRecoveryR1R2DeskOnly" to
                listOf(
                    "com/talkback/app/GroupInvMem001GroupBusyRejectTest.kt",
                    "com/talkback/app/GroupMediaLinkLossSessionRetentionTest.kt",
                    "com/talkback/app/GroupR124AdmissionAuthorityBoundaryTest.kt",
                    "com/talkback/app/GroupR124ASnapshotRegressionTest.kt",
                    "com/talkback/app/GroupR124B0SplitLocalConfirmIntegrationTest.kt",
                    "com/talkback/app/GroupR124B1HelloAdmissionReadyIntegrationTest.kt",
                    "com/talkback/app/GroupR124B2ObservationRecoveryIntegrationTest.kt",
                    "com/talkback/app/GroupR124B2SuccessorIntegrationTest.kt",
                    "com/talkback/app/GroupR124B2PartitionIntegrationTest.kt",
                    "com/talkback/app/GroupR124B2ClosureIntegrationTest.kt",
                    "com/talkback/core/session/GroupFloorSuccessorSupportTest.kt",
                    "com/talkback/app/FloorAdmissionMissingSelfSnapshotIntegrationTest.kt",
                    "com/talkback/core/session/GroupAdmissionReadyObservationStoreTest.kt",
                    "com/talkback/core/session/GroupHelloSenderActiveAdmissionTest.kt",
                    "com/talkback/core/model/HelloPayloadTest.kt",
                    "com/talkback/core/session/GroupMembershipSupportTest.kt",
                    "com/talkback/app/TestTalkbackNode.kt",
                    "com/talkback/core/discovery/FixedDiscoveryService.kt",
                    "com/talkback/core/signaling/InMemorySignalingHub.kt",
                ),
            "edgeLinkDeskOnly" to
                listOf(
                    "com/talkback/core/session/edge/**",
                    "com/talkback/core/session/OutboundGroupInviteAttemptSupportTest.kt",
                    "com/talkback/core/session/GroupInviteDeliveryRecoverySupportTest.kt",
                    "com/talkback/core/session/GroupInviteInboundExecutionSupportTest.kt",
                    "com/talkback/core/session/GroupMeshReconcilerTest.kt",
                    "com/talkback/core/model/GroupReofferRequestPayloadTest.kt",
                    "com/talkback/core/grouphealth/GroupRuntimeHealthProjectorTest.kt",
                    "com/talkback/core/grouphealth/EdgeLinkUnreachableProjectionTest.kt",
                    "com/talkback/core/grouphealth/TopologySnapshotLoggerTest.kt",
                ),
        )
    unitTestFileGates.forEach { (gate, files) ->
        if (project.hasProperty(gate)) {
            val staging = layout.buildDirectory.dir("unit-test-gate-src/$gate").get().asFile
            staging.deleteRecursively()
            copy {
                from("src/test/java") {
                    include(files)
                    if (gate == "profile01MediaKeyHeadReorderDeskOnly") {
                        exclude("com/talkback/core/session/gbc/**/*Test.kt")
                    }
                }
                into(staging)
            }
            sourceSets.getByName("test") {
                java.setSrcDirs(listOf(staging))
            }
            logger.lifecycle("$gate: unit test sources limited to ${files.size} staged file(s)")
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Robolectric wire harness vs plain-JUnit crypto conformance must not share a JVM.
                it.forkEvery = 1
            }
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("io.github.jaredmdobson:concentus:1.0.2")
    // org.webrtc:google-webrtc 已从公共仓库下架，使用 Stream 维护的 Maven 发行版（同 org.webrtc 包名）
    val prodAar = rootProject.file("libs/talkback-production-stream-webrtc-android.aar")
    val pnsrdInstAar = rootProject.file("libs/pnsrd-inst-1-stream-webrtc-android.aar")
    val f8Coord =
        when {
            prodAar.exists() -> {
                logger.lifecycle("f8prod: local production AAR ${prodAar.absolutePath}")
                "io.getstream:stream-webrtc-android:1.3.10-talkback-f8-fix1"
            }
            pnsrdInstAar.exists() -> {
                logger.lifecycle("f8prod: pnsrd-inst-1 AAR ${pnsrdInstAar.absolutePath}")
                "io.getstream:stream-webrtc-android:1.3.10-pnsrd-inst-1"
            }
            else -> "io.getstream:stream-webrtc-android:1.3.10"
        }
    add("f8prodImplementation", f8Coord)
    add("step3isoImplementation", "io.getstream:stream-webrtc-android:1.3.10-talkback-f8-reverse-m1")
    add("f8reversem1Implementation", "io.getstream:stream-webrtc-android:1.3.10-talkback-f8-reverse-m1")
    add("f8prodm1Implementation", "io.getstream:stream-webrtc-android:1.3.10-talkback-f8-reverse-m1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("com.google.code.gson:gson:2.11.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}

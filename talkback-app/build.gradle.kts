plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.24"
}

android {
    namespace = "com.talkback.appprod"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.talkback.appprod"
        minSdk = 26
        targetSdk = 34
        versionCode = 100003
        versionName = "1.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "webrtc"
    productFlavors {
        create("f8prod") {
            dimension = "webrtc"
            isDefault = true
        }
        create("step3iso") {
            dimension = "webrtc"
            applicationId = "com.talkback.appprod.step3iso"
            versionNameSuffix = "-step3iso"
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("f8reversem1") {
            dimension = "webrtc"
            applicationId = "com.talkback.appprod.reversem1"
            versionNameSuffix = "-reversem1"
        }
        /** Same applicationId as production; M1 .so + step3 lease seam — M04 replace-install for acceptance A. */
        create("f8prodm1") {
            dimension = "webrtc"
            versionNameSuffix = "-echo-candidate-m1"
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // RC engineering release: variant=release, signing=LAB_NON_PRODUCTION (debug keystore).
            // release build != production-signed build; production signing frozen at GA 1.0.0.
            signingConfig = signingConfigs.getByName("debug")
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

    buildFeatures {
        buildConfig = true
    }

    if (project.hasProperty("conferenceUiRosterDeskOnly")) {
        val staging = layout.buildDirectory.dir("unit-test-gate-src/conferenceUiRosterDeskOnly").get().asFile
        staging.deleteRecursively()
        copy {
            from("src/test/java") {
                include(
                    "com/talkback/appprod/ui/MeetingPresenceDisplayTest.kt",
                    "com/talkback/appprod/ui/ConferenceDisplayStateResolverTest.kt",
                )
            }
            into(staging)
        }
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf(staging))
        }
        logger.lifecycle("conferenceUiRosterDeskOnly: MeetingPresence + DisplayState tests")
    }

    if (project.hasProperty("taskProfilePriorityPr2DeskOnly")) {
        val staging = layout.buildDirectory.dir("unit-test-gate-src/taskProfilePriorityPr2DeskOnly").get().asFile
        staging.deleteRecursively()
        copy {
            from("src/test/java") {
                include(
                    "com/talkback/appprod/data/TaskProfileCodecTest.kt",
                    "com/talkback/appprod/data/TaskProfileStoreTest.kt",
                    "com/talkback/appprod/data/TaskProfilePriorityReconciliationTest.kt",
                )
            }
            into(staging)
        }
        sourceSets.getByName("test") {
            java.setSrcDirs(listOf(staging))
        }
        logger.lifecycle("taskProfilePriorityPr2DeskOnly: TaskProfile config tests only")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    val prodAar = rootProject.file("libs/talkback-production-stream-webrtc-android.aar")
    val pnsrdInstAar = rootProject.file("libs/pnsrd-inst-1-stream-webrtc-android.aar")
    val webrtcAar = when {
        prodAar.exists() -> prodAar
        pnsrdInstAar.exists() -> pnsrdInstAar
        else -> null
    }
    if (webrtcAar != null) {
        sourceSets {
            getByName("f8prod") {
                jniLibs.srcDir(layout.buildDirectory.dir("webrtc-packaged-jni"))
            }
        }
    }
}

dependencies {
    implementation(project(":android-board-talkback"))
    val prodWebrtcAar = rootProject.file("libs/talkback-production-stream-webrtc-android.aar")
    if (prodWebrtcAar.exists()) {
        add("f8prodCompileOnly", files(prodWebrtcAar))
    }
    val step3WebrtcAar =
        rootProject.file(
            "local-maven/io/getstream/stream-webrtc-android/1.3.10-talkback-f8-reverse-m1/stream-webrtc-android-1.3.10-talkback-f8-reverse-m1.aar",
        )
    if (step3WebrtcAar.exists()) {
        add("step3isoCompileOnly", files(step3WebrtcAar))
        add("f8reversem1CompileOnly", files(step3WebrtcAar))
        add("f8prodm1CompileOnly", files(step3WebrtcAar))
    }
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-process:2.8.4")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")

    androidTestImplementation(project(":android-board-talkback"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
}

val prodAarForJni = rootProject.file("libs/talkback-production-stream-webrtc-android.aar")
val pnsrdInstAarForJni = rootProject.file("libs/pnsrd-inst-1-stream-webrtc-android.aar")
val packagedWebrtcAar = when {
    prodAarForJni.exists() -> prodAarForJni
    pnsrdInstAarForJni.exists() -> pnsrdInstAarForJni
    else -> null
}
if (packagedWebrtcAar != null) {
    val extractPackagedWebrtcJni = tasks.register<Copy>("extractPackagedWebrtcJni") {
        from(zipTree(packagedWebrtcAar)) {
            include("jni/arm64-v8a/**")
            include("jni/armeabi-v7a/**")
        }
        into(layout.buildDirectory.dir("webrtc-packaged-jni"))
    }
    tasks.matching { it.name.startsWith("preF8prod") && it.name.endsWith("Build") }.configureEach {
        dependsOn(extractPackagedWebrtcJni)
    }
}

val step3PackagedAar =
    rootProject.file(
        "local-maven/io/getstream/stream-webrtc-android/1.3.10-talkback-f8-reverse-m1/stream-webrtc-android-1.3.10-talkback-f8-reverse-m1.aar",
    )
if (step3PackagedAar.exists()) {
    android.sourceSets.getByName("step3iso") {
        jniLibs.srcDir(layout.buildDirectory.dir("webrtc-step3-packaged-jni"))
    }
    val extractStep3WebrtcJni = tasks.register<Copy>("extractStep3WebrtcJni") {
        from(zipTree(step3PackagedAar)) {
            include("jni/**")
        }
        into(layout.buildDirectory.dir("webrtc-step3-packaged-jni"))
    }
    tasks.matching { it.name.startsWith("preStep3iso") && it.name.endsWith("Build") }.configureEach {
        dependsOn(extractStep3WebrtcJni)
    }
    android.sourceSets.getByName("f8reversem1") {
        jniLibs.srcDir(layout.buildDirectory.dir("webrtc-step3-packaged-jni"))
    }
    tasks.matching { it.name.startsWith("preF8reversem1") && it.name.endsWith("Build") }.configureEach {
        dependsOn(extractStep3WebrtcJni)
    }
    android.sourceSets.getByName("f8prodm1") {
        jniLibs.srcDir(layout.buildDirectory.dir("webrtc-step3-packaged-jni"))
    }
    tasks.matching { it.name.startsWith("preF8prodm1") && it.name.endsWith("Build") }.configureEach {
        dependsOn(extractStep3WebrtcJni)
    }
}

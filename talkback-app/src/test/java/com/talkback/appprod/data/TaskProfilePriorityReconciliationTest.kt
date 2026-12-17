package com.talkback.appprod.data

import android.content.Context
import com.talkback.core.model.EndpointPriority
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TaskProfilePriorityReconciliationTest {
    private lateinit var context: Context
    private lateinit var appConfigStore: AppConfigStore
    private lateinit var profileStore: TaskProfileStore

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("talkback_prod_config", Context.MODE_PRIVATE).edit().clear().apply()
        context.getSharedPreferences("talkback_task_profiles", Context.MODE_PRIVATE).edit().clear().apply()
        appConfigStore = AppConfigStore(context)
        profileStore = TaskProfileStore(context)
    }

    @Test
    fun reconcile_activeProfileMismatch_alignsToAppConfigRuntimePriority() {
        val profile = TaskProfile.createNew("Legacy", "secret").copy(localPriority = EndpointPriority.NORMAL)
        profileStore.saveProfiles(listOf(profile))
        profileStore.setActiveProfileId(profile.id)
        context.getSharedPreferences("talkback_task_profiles", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("migrated", true)
            .apply()
        appConfigStore.save(
            appConfigStore.load().copy(
                activeTaskProfileId = profile.id,
                localPriority = EndpointPriority.EMERGENCY
            )
        )

        profileStore.reconcilePriorityTierWithAppConfig(appConfigStore)

        assertEquals(EndpointPriority.DISPATCH, profileStore.activeProfile()!!.localPriority)
        assertEquals(EndpointPriority.DISPATCH, appConfigStore.load().localPriority)
    }

    @Test
    fun reconcile_isIdempotent_doesNotReapplyAfterFlagSet() {
        val profile = TaskProfile.createNew("Stable", "secret", localPriority = EndpointPriority.NORMAL)
        profileStore.saveProfiles(listOf(profile))
        profileStore.setActiveProfileId(profile.id)
        appConfigStore.save(
            appConfigStore.load().copy(
                activeTaskProfileId = profile.id,
                localPriority = EndpointPriority.NORMAL
            )
        )
        profileStore.reconcilePriorityTierWithAppConfig(appConfigStore)
        appConfigStore.save(appConfigStore.load().copy(localPriority = EndpointPriority.DISPATCH))

        profileStore.reconcilePriorityTierWithAppConfig(appConfigStore)

        assertEquals(EndpointPriority.NORMAL, profileStore.activeProfile()!!.localPriority)
    }

    @Test
    fun ensureInitialized_runsReconcile_afterLegacyMigrationShape() {
        val profile = TaskProfile.createNew("Legacy", "secret")
        profileStore.saveProfiles(listOf(profile))
        profileStore.setActiveProfileId(profile.id)
        context.getSharedPreferences("talkback_task_profiles", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("migrated", true)
            .apply()
        appConfigStore.save(
            appConfigStore.load().copy(
                activeTaskProfileId = profile.id,
                localPriority = EndpointPriority.EMERGENCY
            )
        )

        TaskProfileManager(context).ensureInitialized()

        assertEquals(EndpointPriority.DISPATCH, profileStore.activeProfile()!!.localPriority)
    }
}
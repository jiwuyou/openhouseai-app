package com.wuxianpi.openhouse.feature

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FirstUseGuideStateStoreTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("openhouse_first_use_guide", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun skippingBackgroundCanOpenAccountEntryAndRestoreEntryStep() {
        var entries = 0
        val callbacks = object : FirstUseGuideOverlay.Callbacks {
            override fun openDeepSeekLogin() = Unit
            override fun openDeepSeekApiKeys() = Unit
            override fun openDeepSeekUsage() = Unit
            override fun openDeepSeekRecharge() = Unit
            override fun openRescue() { entries++ }
            override fun isBackgroundRunningAllowed() = false
            override fun requestBackgroundRunning() = Unit
            override fun onDismissGuide() = Unit
        }
        val themed = android.view.ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat)
        val guide = FirstUseGuideOverlay(themed, callbacks)
        fun buttons(view: android.view.View): List<android.widget.Button> = when (view) {
            is android.widget.Button -> listOf(view)
            is android.view.ViewGroup -> (0 until view.childCount).flatMap { buttons(view.getChildAt(it)) }
            else -> emptyList()
        }
        guide.show()
        buttons(guide).single { it.text == "跳过并继续" }.performClick()
        assertEquals(FirstUseGuideOverlay.Step.INTRO, guide.step())
        buttons(guide).single { it.text == "进入维修助手登录 DeepSeek 账号" }.performClick()
        assertEquals(1, entries)
        assertEquals(FirstUseGuideOverlay.Step.ENTER_RESCUE, FirstUseGuideStateStore(context).loadStep())
    }

    @Test
    fun newGuideStartsWithBackgroundStepAndRestoresSavedStep() {
        val store = FirstUseGuideStateStore(context)
        assertEquals(FirstUseGuideOverlay.Step.BACKGROUND, store.loadStep())

        store.saveStep(FirstUseGuideOverlay.Step.API_KEYS)

        assertEquals(FirstUseGuideOverlay.Step.API_KEYS, FirstUseGuideStateStore(context).loadStep())
    }

    @Test
    fun invalidSavedStepRecoversToBackgroundAndGuideStateDoesNotStoreAKey() {
        val preferences = context.getSharedPreferences("openhouse_first_use_guide", Context.MODE_PRIVATE)
        preferences.edit().putString("step", "not-a-step").commit()

        val store = FirstUseGuideStateStore(context)
        assertEquals(FirstUseGuideOverlay.Step.BACKGROUND, store.loadStep())
        store.saveStep(FirstUseGuideOverlay.Step.API_KEYS)

        assertEquals(FirstUseGuideOverlay.Step.API_KEYS, store.loadStep())
        org.junit.Assert.assertFalse(preferences.contains("api_key"))
    }
}

package com.jerica.agent

import android.app.Application
import com.jerica.agent.agent.AgentController
import com.jerica.agent.agent.SecondaryService
import com.jerica.agent.core.SettingsStore
import com.jerica.agent.core.TimelineStore
import com.jerica.agent.device.AppRepository
import com.jerica.agent.model.ModelManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Application-scoped service locator; everything in Jerica is a singleton. */
class JericaApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var settingsStore: SettingsStore
        private set
    lateinit var timeline: TimelineStore
        private set
    lateinit var models: ModelManager
        private set
    lateinit var apps: AppRepository
        private set
    lateinit var secondary: SecondaryService
        private set
    lateinit var controller: AgentController
        private set

    override fun onCreate() {
        super.onCreate()
        settingsStore = SettingsStore(this)
        timeline = TimelineStore(this, appScope)
        models = ModelManager(this, settingsStore, appScope)
        apps = AppRepository(this)
        secondary = SecondaryService(models, settingsStore)
        controller = AgentController(this, settingsStore, timeline, models, apps, secondary)
    }
}

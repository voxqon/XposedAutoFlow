package com.github.voxqon.xposed.autoflow.engine

import android.media.AudioManager
import android.os.HandlerThread
import com.github.voxqon.xposed.autoflow.app.AppPrefs
import com.github.voxqon.xposed.autoflow.model.Action
import com.github.voxqon.xposed.autoflow.model.ActionType
import com.github.voxqon.xposed.autoflow.model.ChinaHoliday
import com.github.voxqon.xposed.autoflow.model.Condition
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.model.WaitSpec
import com.github.voxqon.xposed.autoflow.model.WaitTimeout
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import com.github.voxqon.xposed.autoflow.store.RuleStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34])
class RuleEngineTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var engine: RuleEngine
    private lateinit var thread: HandlerThread
    private var wallTime: Long? = null

    private fun rule(actions: List<Action>, restores: List<Action> = emptyList()) = Rule(
        "engine test", "Test", true, listOf(Condition(ConditionType.SCREEN_ON)), actions,
        listOf(Condition(ConditionType.SCREEN_OFF)), restores, 1, 1,
    )

    @Before
    fun setup() {
        shadowOf(app.contentResolver).registerInputStreamSupplier(RuleConfigContract.URI) {
            AppPrefs.configurationSnapshot(app).byteInputStream()
        }
        RuleStore.initialize(app)
        engine = RuleEngine(StateStore(), ActionExecutor { app }) { wallTime ?: System.currentTimeMillis() }
        thread = RuleEngine::class.java.getDeclaredField("engineThread").apply { isAccessible = true }
            .get(engine) as HandlerThread
    }

    @After
    fun cleanup() {
        thread.quitSafely()
    }

    private fun save(rules: List<Rule>) {
        AppPrefs.saveRules(app, rules)
        RuleStore.invalidate()
    }

    private fun start(rule: Rule) {
        save(listOf(rule))
        engine.start()
        shadowOf(thread.looper).idle()
    }

    private fun event(type: String, value: String? = null) {
        val signal = value ?: when (type) {
            EventTypes.SCREEN_ON -> "on"
            EventTypes.SCREEN_OFF -> "off"
            else -> null
        }
        engine.post(Event(type, value = signal))
        shadowOf(thread.looper).idle()
    }

    private fun broadcasts(action: String) = shadowOf(app).broadcastIntents.count { it.action == action }

    @Test
    fun bluetoothDisconnectOnlyTriggersAfterAnUnbrokenThirtySeconds() {
        val condition = Condition(ConditionType.BT_DEVICE, "car", "disconnect", sustainSeconds = 30)
        start(rule(listOf(Action(ActionType.BROADCAST, "test.disconnect"))).copy(mode = RuleMode.ONE_SHOT,
            conditions = listOf(Condition(ConditionType.GROUP, children = listOf(condition))), exitConditions = emptyList()))
        fun bluetooth(op: String) {
            engine.post(Event(EventTypes.BTDEV, value = "car", value2 = op))
            shadowOf(thread.looper).idle()
        }
        bluetooth("connect")
        bluetooth("disconnect")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(29))
        bluetooth("connect")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(0, broadcasts("test.disconnect"))
        bluetooth("disconnect")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(29))
        bluetooth("disconnect")
        assertEquals(0, broadcasts("test.disconnect"))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, broadcasts("test.disconnect"))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(1, broadcasts("test.disconnect"))
    }

    @Test
    fun wifiWaitFallsBackOnceAndLateConnectionCannotRunSuccessBranch() {
        val wait = Action(ActionType.WAIT_UNTIL, wait = WaitSpec(Condition(ConditionType.WIFI_SSID, "Home", "connect"),
            30, listOf(Action(ActionType.BROADCAST, "test.wifi.success")), WaitTimeout.FALLBACK,
            listOf(Action(ActionType.BROADCAST, "test.wifi.timeout"))))
        start(rule(listOf(wait, Action(ActionType.BROADCAST, "test.wifi.end")))
            .copy(mode = RuleMode.ONE_SHOT, exitConditions = emptyList()))
        event(EventTypes.SCREEN_ON)
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(30))
        engine.post(Event(EventTypes.SSID, value = "Home", value2 = "connect"))
        shadowOf(thread.looper).idle()
        assertEquals(0, broadcasts("test.wifi.success"))
        assertEquals(1, broadcasts("test.wifi.timeout"))
        assertEquals(1, broadcasts("test.wifi.end"))
    }

    @Test
    fun disablingRuleRemovesItsConditionWaitAndDoesNotDispatchTheFallback() {
        val wait = Action(ActionType.WAIT_UNTIL, wait = WaitSpec(Condition(ConditionType.WIFI_SSID, "Home", "connect"),
            30, listOf(Action(ActionType.BROADCAST, "test.wait.success")), WaitTimeout.FALLBACK,
            listOf(Action(ActionType.BROADCAST, "test.wait.timeout"))))
        start(rule(listOf(wait, Action(ActionType.BROADCAST, "test.wait.end")))
            .copy(mode = RuleMode.ONE_SHOT, exitConditions = emptyList()))
        event(EventTypes.SCREEN_ON)
        save(emptyList())
        event(EventTypes.CONFIGURATION)
        engine.post(Event(EventTypes.SSID, value = "Home", value2 = "connect"))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(31))
        assertEquals(0, broadcasts("test.wait.success") + broadcasts("test.wait.timeout") + broadcasts("test.wait.end"))
    }

    @Test
    fun oneShotKeepsChangesAndCanRunAgainAfterFailureAndCooldown() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val once = rule(listOf(Action(ActionType.MEDIA_VOLUME, "invalid"),
            Action(ActionType.MEDIA_VOLUME, "100"), Action(ActionType.BROADCAST, "test.once")))
            .copy(mode = RuleMode.ONE_SHOT, exitConditions = emptyList(), cooldownSeconds = 5)
        start(once)
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(1, broadcasts("test.once"))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(5))
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(2, broadcasts("test.once"))
        save(listOf(once.copy(enabled = false)))
        event(EventTypes.TICK)
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun oneShotWaitsForDelayAndDisablingCancelsUnstartedActions() {
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.started"),
            Action(ActionType.BROADCAST, "test.later", delaySeconds = 5)))
            .copy(mode = RuleMode.ONE_SHOT, exitConditions = emptyList())
        start(once)
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(1, broadcasts("test.started"))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(5))
        assertEquals(1, broadcasts("test.later"))
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(2, broadcasts("test.started"))
        save(emptyList())
        event(EventTypes.TICK)
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(6))
        assertEquals(1, broadcasts("test.later"))
    }

    @Test
    fun oneShotIgnoresRepeatedSignalsButAcceptsANewTransition() {
        start(rule(listOf(Action(ActionType.BROADCAST, "test.switch.once"))).copy(
            mode = RuleMode.ONE_SHOT, conditions = listOf(Condition(ConditionType.WIFI_ON, "on")),
            exitConditions = emptyList()))
        event(EventTypes.WIFI, "on")
        event(EventTypes.WIFI, "on")
        assertEquals(1, broadcasts("test.switch.once"))
        event(EventTypes.WIFI, "off")
        event(EventTypes.WIFI, "on")
        assertEquals(2, broadcasts("test.switch.once"))
    }

    @Test
    fun overlappingStatefulRulesKeepIndependentOriginals() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val a = rule(listOf(Action(ActionType.MEDIA_VOLUME, "100"))).copy(id = "first")
        val b = rule(listOf(Action(ActionType.MEDIA_VOLUME, "0"))).copy(id = "second",
            conditions = listOf(Condition(ConditionType.CHARGER_CONNECTED)),
            exitConditions = listOf(Condition(ConditionType.CHARGER_DISCONNECTED)))
        save(listOf(a, b))
        engine.start()
        shadowOf(thread.looper).idle()
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.CHARGER, "on")
        assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        event(EventTypes.CHARGER, "off")
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        event(EventTypes.SCREEN_OFF, "off")
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun aTimerCanRunOnTheNextDayButNotTwiceInTheSameMinute() {
        val clock = java.time.LocalDateTime.of(2026, 6, 15, 10, 20)
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        wallTime = clock
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.daily"))).copy(
            mode = RuleMode.ONE_SHOT, conditions = listOf(Condition(ConditionType.TIMER, "10:20")),
            exitConditions = emptyList())
        start(once)
        event(EventTypes.TICK)
        assertEquals(1, broadcasts("test.daily"))
        wallTime = clock + 86_400_000L
        event(EventTypes.TICK)
        assertEquals(2, broadcasts("test.daily"))
    }

    @Test
    fun oneShotDurationRearmsOnANewScreenSession() {
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.duration"))).copy(
            mode = RuleMode.ONE_SHOT, conditions = listOf(Condition(ConditionType.SCREEN_ON_FOR, "1")),
            exitConditions = emptyList())
        start(once)
        event(EventTypes.SCREEN_ON, "on")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(120))
        assertEquals(1, broadcasts("test.duration"))
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(90))
        assertEquals(2, broadcasts("test.duration"))
    }

    @Test
    fun anOvernightTimeWindowRearmsOnlyForTheNextWindow() {
        val date = java.time.LocalDateTime.of(2026, 6, 15, 23, 15).atZone(java.time.ZoneId.systemDefault())
        wallTime = date.toInstant().toEpochMilli()
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.window"))).copy(
            mode = RuleMode.ONE_SHOT, conditions = listOf(Condition(ConditionType.TIME_RANGE, "22:00-07:00", "inside")),
            exitConditions = emptyList())
        start(once)
        event(EventTypes.TICK)
        wallTime = date.plusHours(2).toInstant().toEpochMilli()
        event(EventTypes.TICK)
        assertEquals(1, broadcasts("test.window"))
        wallTime = date.plusDays(1).toInstant().toEpochMilli()
        event(EventTypes.TICK)
        assertEquals(2, broadcasts("test.window"))
    }

    @Test
    fun statefulWithoutExitHoldsUntilDisabledAndRestores() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val held = rule(listOf(Action(ActionType.MEDIA_VOLUME, "100"),
            Action(ActionType.BROADCAST, "test.held"))).copy(exitConditions = emptyList())
        start(held)
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(1, broadcasts("test.held"))
        save(listOf(held.copy(enabled = false)))
        event(EventTypes.TICK)
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun exitGroupUsesHysteresisForTheWholeGroupAndTriggersOnce() {
        val grouped = rule(listOf(Action(ActionType.BROADCAST, "test.group.trigger")),
            listOf(Action(ActionType.BROADCAST, "test.group.exit"))).copy(
            exitConditions = listOf(Condition(ConditionType.GROUP, children = listOf(
                Condition(ConditionType.WIFI_ON, "on"), Condition(ConditionType.CHARGER_CONNECTED)))),
        )
        start(grouped)
        event(EventTypes.WIFI, "on")
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.CHARGER, "on")
        event(EventTypes.WIFI, "off")
        assertEquals(0, broadcasts("test.group.exit"))
        event(EventTypes.CHARGER, "off")
        event(EventTypes.WIFI, "on")
        assertEquals(1, broadcasts("test.group.trigger"))
        assertEquals(1, broadcasts("test.group.exit"))
    }

    @Test
    fun notConnectedWifiTriggersOnRadioOffAndExitsWhenTheTargetReconnects() {
        val rule = rule(listOf(Action(ActionType.BROADCAST, "test.wifi.absent")),
            listOf(Action(ActionType.BROADCAST, "test.wifi.present"))).copy(
            conditions = listOf(Condition(ConditionType.WIFI_SSID, "Home", "not_connected")),
            exitConditions = listOf(Condition(ConditionType.WIFI_SSID, "Home", "connect")),
        )
        start(rule)
        assertEquals(0, broadcasts("test.wifi.absent"))
        event(EventTypes.WIFI, "off")
        assertEquals(1, broadcasts("test.wifi.absent"))
        engine.post(Event(EventTypes.SSID, value = "Home", value2 = "connect"))
        shadowOf(thread.looper).idle()
        assertEquals(1, broadcasts("test.wifi.present"))
        engine.post(Event(EventTypes.SSID, value = "Guest", value2 = "connect"))
        shadowOf(thread.looper).idle()
        assertEquals(2, broadcasts("test.wifi.absent"))
    }

    @Test
    fun notConnectedTargetAsAnExitConditionRestoresOnlyAfterTheTargetDisconnects() {
        val rule = rule(listOf(Action(ActionType.BROADCAST, "test.bluetooth.trigger")),
            listOf(Action(ActionType.BROADCAST, "test.bluetooth.exit"))).copy(
            exitConditions = listOf(Condition(ConditionType.BT_DEVICE, "AA:BB:CC:DD:EE:FF", "not_connected")),
        )
        start(rule)
        fun device(target: String, direction: String) {
            engine.post(Event(EventTypes.BTDEV, value = target, value2 = direction))
            shadowOf(thread.looper).idle()
        }
        device("Headphones|AA:BB:CC:DD:EE:FF", "connect")
        event(EventTypes.SCREEN_ON, "on")
        device("Keyboard|11:22:33:44:55:66", "connect")
        device("Keyboard|11:22:33:44:55:66", "disconnect")
        assertEquals(0, broadcasts("test.bluetooth.exit"))
        device("Headphones|aa:bb:cc:dd:ee:ff", "disconnect")
        assertEquals(1, broadcasts("test.bluetooth.trigger"))
        assertEquals(1, broadcasts("test.bluetooth.exit"))
    }

    @Test
    fun groupChildrenRegisterGeofencesAndEnableTheTimeHeartbeat() {
        val fence = Condition(ConditionType.GEOFENCE, "31,121,200", "inside")
        val grouped = rule(emptyList()).copy(conditions = listOf(
            Condition(ConditionType.GROUP, children = listOf(fence, Condition(ConditionType.TIMER, "23:59")))))
        var observed = emptyList<Condition>()
        engine.setGeofenceObserver { conditions, _ -> observed = conditions }
        start(grouped)
        assertEquals(listOf(fence), observed)
        val nextTick = RuleEngine::class.java.getDeclaredField("nextTickAt").apply { isAccessible = true }
            .getLong(engine)
        assertEquals(30_000L, nextTick - android.os.SystemClock.uptimeMillis())
    }

    @Test
    fun disablingATriggerCancelsItsDelayedActionsAndRestoresCapturedValues() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val rule = rule(listOf(Action(ActionType.MEDIA_VOLUME, "100"),
            Action(ActionType.BROADCAST, "test.delayed.trigger", delaySeconds = 5)))
        start(rule)
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        save(listOf(rule.copy(enabled = false)))
        event(EventTypes.TICK)
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(6))
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertEquals(0, broadcasts("test.delayed.trigger"))
    }

    @Test
    fun deletingARuleDuringADelayedExitCancelsTheExitAndRestoresImmediately() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        start(rule(listOf(Action(ActionType.MEDIA_VOLUME, "100")),
            listOf(Action(ActionType.BROADCAST, "test.delayed.exit", delaySeconds = 5))))
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_OFF, "off")
        save(emptyList())
        event(EventTypes.TICK)
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(6))
        assertEquals(0, broadcasts("test.delayed.exit"))
    }

    @Test
    fun delayedExitRunsInOrderAndRestoresOriginalStateAfterItsLastAction() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        start(rule(listOf(Action(ActionType.MEDIA_VOLUME, "100")),
            listOf(Action(ActionType.BROADCAST, "test.exit.first", delaySeconds = 1),
                Action(ActionType.BROADCAST, "test.exit.second", delaySeconds = 1))))
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.SCREEN_OFF, "off")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, broadcasts("test.exit.first"))
        assertEquals(0, broadcasts("test.exit.second"))
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, broadcasts("test.exit.second"))
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun duplicateScreenSignalsCannotRetriggerAfterAnotherConditionCausesExit() {
        val rule = rule(listOf(Action(ActionType.BROADCAST, "test.screen"))).copy(
            exitConditions = listOf(Condition(ConditionType.WIFI_ON, "on")),
        )
        start(rule)
        event(EventTypes.SCREEN_ON, "on")
        event(EventTypes.WIFI, "on")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(1, broadcasts("test.screen"))
        event(EventTypes.SCREEN_OFF, "off")
        event(EventTypes.WIFI, "off")
        event(EventTypes.SCREEN_ON, "on")
        assertEquals(2, broadcasts("test.screen"))
    }

    @Test
    fun pauseLetsExistingActionsFinishAndRulesRestoreButBlocksNewRuns() {
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
        val active = rule(listOf(Action(ActionType.MEDIA_VOLUME, "100"),
            Action(ActionType.BROADCAST, "test.pause.active", delaySeconds = 1))).copy(id = "active")
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.pause.once"))).copy(
            id = "manual", mode = RuleMode.ONE_SHOT, exitConditions = emptyList())
        val provider = org.robolectric.Robolectric.buildContentProvider(
            com.github.voxqon.xposed.autoflow.app.RuleConfigProvider::class.java).create().get()
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(RuleConfigContract.URI.authority, provider)
        start(active)
        event(EventTypes.SCREEN_ON)
        save(listOf(active, once))
        AppPrefs.setAutomationPaused(app, true)
        engine.configurationChanged()
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, broadcasts("test.pause.active"))
        event(EventTypes.SCREEN_OFF)
        assertEquals(3, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        event(EventTypes.SCREEN_ON)
        engine.runOnce("manual")
        assertEquals(0, broadcasts("test.pause.once"))
        AppPrefs.setAutomationPaused(app, false)
        engine.configurationChanged()
        shadowOf(thread.looper).idle()
        assertEquals(0, broadcasts("test.pause.once"))
        event(EventTypes.SCREEN_OFF)
        event(EventTypes.SCREEN_ON)
        assertEquals(1, broadcasts("test.pause.once"))
    }

    @Test
    fun manualRunUsesLatestSavedRuleAndSuppressesRepeatedClicksAndCooldown() {
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.manual.old"))).copy(
            id = "manual", mode = RuleMode.ONE_SHOT, exitConditions = emptyList(),
            allowedDaysMask = 1, scheduleMode = com.github.voxqon.xposed.autoflow.model.ScheduleMode.CUSTOM_DAYS,
            cooldownSeconds = 10)
        start(once)
        AppPrefs.saveRules(app, listOf(once.copy(actions =
            listOf(Action(ActionType.BROADCAST, "test.manual.saved", delaySeconds = 1)))))
        engine.runOnce("manual")
        engine.runOnce("manual")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(2))
        engine.runOnce("manual")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(2))
        assertEquals(0, broadcasts("test.manual.old"))
        assertEquals(1, broadcasts("test.manual.saved"))
    }

    @Test
    fun wakeRunsLateTimerOnceAndSkipsOutsideWindow() {
        val date = java.time.LocalDate.of(2026, 12, 1)
        val zone = java.time.ZoneId.systemDefault()
        fun at(day: Long, hour: Int, minute: Int) =
            date.plusDays(day).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()
        wallTime = at(0, 7, 50)
        val once = rule(listOf(Action(ActionType.BROADCAST, "test.wake"))).copy(id = "wake",
            mode = RuleMode.ONE_SHOT, conditions = listOf(Condition(ConditionType.TIMER, "08:00")),
            exitConditions = emptyList(), timerCatchUpMinutes = 10)
        start(once)
        wallTime = at(0, 8, 7)
        event(EventTypes.SCREEN_ON)
        event(EventTypes.TICK)
        wallTime = at(0, 8, 0)
        event(EventTypes.TICK)
        assertEquals(1, broadcasts("test.wake"))
        wallTime = at(1, 8, 11)
        event(EventTypes.TICK)
        assertEquals(1, broadcasts("test.wake"))
    }

    @Test
    fun calendarRefreshReschedulesAnAlarmWhenTodayBecomesAWorkday() {
        val date = java.time.LocalDate.of(2026, 12, 1)
        val zone = java.time.ZoneId.systemDefault()
        fun at(day: java.time.LocalDate, hour: Int) =
            day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

        wallTime = at(date, 7)
        var wakeAt: Long? = null
        engine.installWakeScheduler { wakeAt = it }
        ChinaHoliday.setDataForTest(mapOf(date.year to mapOf(date to true)))
        try {
            start(rule(emptyList()).copy(conditions = listOf(Condition(ConditionType.TIMER, "08:00", "workday"))))
            assertEquals(at(date.plusDays(1), 8), wakeAt)

            ChinaHoliday.setDataForTest(mapOf(date.year to mapOf(date to false)))
            engine.refreshHolidayData()
            shadowOf(thread.looper).idle()
            assertEquals(at(date, 8), wakeAt)
        } finally {
            ChinaHoliday.setDataForTest(null)
        }
    }

    @Test
    fun arbitrationHandsOffByPriorityAndListOrderAndPreservesManualChanges() {
        val audio = app.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        audio.setStreamVolume(stream, 3, 0)
        val first = rule(listOf(Action(ActionType.MEDIA_VOLUME, "60"))).copy(
            id = "first", name = "First", volumeArbitration = true, exitConditions = emptyList())
        val second = first.copy(id = "second", name = "Second",
            actions = listOf(Action(ActionType.MEDIA_VOLUME, "40")))
        val high = first.copy(id = "high", name = "High", priority = 10,
            conditions = listOf(Condition(ConditionType.CHARGER_CONNECTED)),
            exitConditions = listOf(Condition(ConditionType.CHARGER_DISCONNECTED)),
            actions = listOf(Action(ActionType.MEDIA_VOLUME, "100")))
        save(listOf(first, second, high))
        engine.start()
        shadowOf(thread.looper).idle()
        event(EventTypes.SCREEN_ON)
        val firstIndex = audio.getStreamVolume(stream)
        event(EventTypes.CHARGER, "on")
        assertEquals(audio.getStreamMaxVolume(stream), audio.getStreamVolume(stream))
        event(EventTypes.CHARGER, "off")
        assertEquals(firstIndex, audio.getStreamVolume(stream))
        save(listOf(first.copy(enabled = false), second, high))
        event(EventTypes.TICK)
        assertEquals(kotlin.math.round(audio.getStreamMaxVolume(stream) * .4).toInt(), audio.getStreamVolume(stream))
        audio.setStreamVolume(stream, 2, 0)
        save(listOf(high))
        event(EventTypes.TICK)
        assertEquals(2, audio.getStreamVolume(stream))
    }

    @Test
    fun branchReadsStateAfterDelayAndSkipsUnknown() {
        val branch = Action(ActionType.IF_ELSE, delaySeconds = 1,
            branch = com.github.voxqon.xposed.autoflow.model.ActionBranch(
                Condition(ConditionType.WIFI_ON, "on"),
                listOf(Action(ActionType.BROADCAST, "test.branch.true")),
                listOf(Action(ActionType.BROADCAST, "test.branch.false"))))
        start(rule(listOf(branch)).copy(mode = RuleMode.ONE_SHOT, exitConditions = emptyList()))
        event(EventTypes.SCREEN_ON)
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(0, broadcasts("test.branch.true") + broadcasts("test.branch.false"))
        event(EventTypes.SCREEN_OFF)
        event(EventTypes.SCREEN_ON)
        event(EventTypes.WIFI, "on")
        shadowOf(thread.looper).idleFor(Duration.ofSeconds(1))
        assertEquals(1, broadcasts("test.branch.true"))
        assertEquals(0, broadcasts("test.branch.false"))
    }
}

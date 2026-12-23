package com.github.voxqon.xposed.autoflow.app

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.github.voxqon.xposed.autoflow.engine.Event
import com.github.voxqon.xposed.autoflow.engine.EventTypes
import com.github.voxqon.xposed.autoflow.model.ConditionType
import com.github.voxqon.xposed.autoflow.model.Rule
import com.github.voxqon.xposed.autoflow.model.RuleMode
import com.github.voxqon.xposed.autoflow.model.SignalKey
import com.github.voxqon.xposed.autoflow.model.leaves
import com.github.voxqon.xposed.autoflow.store.RuleConfigContract
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** App-process notification/media observer. The system service is intentionally manifest-owned. */
class AutomationNotificationListener : NotificationListenerService() {
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(128),
        { task -> Thread(task, "autoflow-app-signals").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy())
    private val mediaHandler = Handler(android.os.Looper.getMainLooper())
    private val deduper = NotificationUpdateDeduplicator()
    private val notifications = object : LinkedHashMap<String, Unit>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 2_000
    }
    private val watchedSessions = LinkedHashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var mediaManager: MediaSessionManager? = null
    private var mediaListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    @Volatile private var connected = false
    @Volatile private var generation = 0L
    private var observingConfig = false
    private val mediaRefresh = Runnable { if (connected && mediaListener != null) publishMediaSnapshot() }
    private val configObserver = object : ContentObserver(mediaHandler) {
        override fun onChange(selfChange: Boolean) = refreshMediaDemand()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        generation++
        connected = true
        val initial = runCatching { activeNotifications.orEmpty().take(2_000)
            .map { notificationInput(it, Lifecycle.POSTED, true) } }.getOrDefault(emptyList())
        enqueue {
            notifications.clear()
            val rules = loadNotificationRules()
            for (input in initial) {
                notifications[input.notificationKey] = Unit
                matchNotification(rules, input)
            }
        }
        if (!observingConfig) {
            contentResolver.registerContentObserver(RuleConfigContract.URI, false, configObserver)
            observingConfig = true
        }
        refreshMediaDemand()
    }

    override fun onListenerDisconnected() {
        connected = false
        generation++
        unregisterMediaListener()
        sendMedia(null)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!connected) return
        val input = notificationInput(sbn, Lifecycle.POSTED, false)
        enqueue {
            val lifecycle = if (notifications.put(input.notificationKey, Unit) == null) Lifecycle.POSTED else Lifecycle.UPDATED
            matchNotification(loadNotificationRules(), input.copy(lifecycle = lifecycle))
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (!connected) return
        val input = notificationInput(sbn, Lifecycle.REMOVED, false)
        enqueue {
            if (notifications.remove(input.notificationKey) != null) matchNotification(loadNotificationRules(), input)
        }
    }

    override fun onDestroy() {
        connected = false
        generation++
        unregisterMediaListener()
        if (observingConfig) contentResolver.unregisterContentObserver(configObserver)
        sendMedia(null)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun notificationInput(sbn: StatusBarNotification, lifecycle: Lifecycle, initial: Boolean) =
        NotificationInput(
            packageName = sbn.packageName,
            channelId = if (android.os.Build.VERSION.SDK_INT >= 26) sbn.notification.channelId else null,
            title = sbn.notification.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.take(4_097)?.toString(),
            body = (sbn.notification.extras?.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)
                ?: sbn.notification.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT))?.take(4_097)?.toString(),
            notificationKey = sbn.key,
            lifecycle = lifecycle,
            groupSummary = sbn.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0,
            fromInitialSnapshot = initial,
        )

    private fun enqueue(block: () -> Unit) {
        val currentGeneration = generation
        worker.execute { if (connected && generation == currentGeneration) block() }
    }

    private fun loadNotificationRules(): List<Rule> = runCatching {
        AppPrefs.loadRules(this).filter { rule ->
            rule.enabled && rule.notificationConditions().isNotEmpty()
        }
    }.getOrDefault(emptyList())

    private fun Rule.notificationConditions() =
        (conditions + if (mode == RuleMode.STATEFUL) exitConditions else emptyList())
            .flatMap { it.leaves() }.filter { it.type == ConditionType.NOTIFICATION }.distinct()

    private fun matchNotification(rules: List<Rule>, input: NotificationInput) {
        for (rule in rules) {
            for (condition in rule.notificationConditions()) {
                val spec = NotificationEditorSpec.parse(condition.param, rule.id) ?: continue
                val filter = spec.filter.copy(ruleId = "${rule.id}:${SignalKey.filter(condition.param.orEmpty())}")
                val matcher = runCatching { NotificationMatcher.compile(filter, packageName, deduper) }.getOrNull() ?: continue
                matcher.match(input, android.os.SystemClock.elapsedRealtime()) ?: continue
                if (connected && input.lifecycle in spec.lifecycle) sendRuleSignal(rule, condition.param.orEmpty())
            }
        }
    }

    private fun sendRuleSignal(rule: Rule, filterJson: String) {
        runCatching {
            val event = Event(
                type = EventTypes.NOTIFICATION_MATCH,
                value = SignalKey.filter(filterJson),
                value2 = rule.updatedAt.toString(),
            )
            contentResolver.call(RuleConfigContract.URI, RuleConfigContract.APP_SIGNAL, rule.id,
                Bundle().apply { putString("event", event.toJson()) })
        }
    }

    private fun refreshMediaDemand() = enqueue {
        val needed = runCatching {
            val rules = AppPrefs.loadRules(this).filter { it.enabled }
            rules.any { r -> (r.conditions + r.exitConditions).any { root ->
                root.leaves().any { it.type == ConditionType.MEDIA_STATE }
            } } || (rules.flatMap { it.actions + it.restoreActions } + AppPrefs.loadTasks(this).flatMap { it.actions })
                .any { root -> root.leaves().any { it.wait?.condition?.type == ConditionType.MEDIA_STATE } }
        }.getOrDefault(false)
        val currentGeneration = generation
        mediaHandler.post {
            if (connected && generation == currentGeneration) {
                if (needed) registerMediaListener()
                else if (mediaListener != null) {
                    unregisterMediaListener()
                    sendMedia(null)
                }
            }
        }
    }

    private fun registerMediaListener() {
        if (mediaListener != null) return
        val manager = getSystemService(MediaSessionManager::class.java) ?: return
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            if (connected && mediaListener != null) watchMedia(controllers.orEmpty())
        }
        runCatching {
            manager.addOnActiveSessionsChangedListener(listener,
                ComponentName(this, AutomationNotificationListener::class.java), mediaHandler)
            mediaManager = manager
            mediaListener = listener
            refreshMediaSessions()
        }.onFailure {
            unregisterMediaListener()
            sendMedia(null)
        }
    }

    private fun unregisterMediaListener() {
        mediaHandler.removeCallbacks(mediaRefresh)
        mediaListener?.let { runCatching { mediaManager?.removeOnActiveSessionsChangedListener(it) } }
        mediaListener = null
        mediaManager = null
        watchedSessions.values.forEach { (controller, cb) -> runCatching { controller.unregisterCallback(cb) } }
        watchedSessions.clear()
    }

    private fun refreshMediaSessions() {
        val manager = mediaManager ?: return
        runCatching { manager.getActiveSessions(ComponentName(this, AutomationNotificationListener::class.java)) }
            .onSuccess(::watchMedia)
            .onFailure { unregisterMediaListener(); sendMedia(null) }
    }

    private fun watchMedia(sessions: List<MediaController>) {
        val wanted = sessions.take(32).associateBy { it.sessionToken }
        watchedSessions.keys.toList().filterNot(wanted::containsKey).forEach { token ->
            watchedSessions.remove(token)?.let { (controller, cb) -> runCatching { controller.unregisterCallback(cb) } }
        }
        for ((token, controller) in wanted) {
            if (token in watchedSessions) continue
            val callback = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) { if (token in watchedSessions) publishMediaSnapshot() }
                override fun onSessionDestroyed() { if (token in watchedSessions) refreshMediaSessions() }
            }
            runCatching { controller.registerCallback(callback, mediaHandler) }
                .onSuccess { watchedSessions[token] = controller to callback }
        }
        publishMediaSnapshot()
    }

    private fun publishMediaSnapshot() {
        val states = watchedSessions.values.mapNotNull { (controller, _) ->
            val snapshot = runCatching { MediaSessionSnapshot.from(controller) }.getOrNull() ?: return@mapNotNull null
            val state = when (snapshot.playback) {
                MediaSessionSnapshot.Playback.PLAYING -> "playing"
                MediaSessionSnapshot.Playback.PAUSED -> "paused"
                MediaSessionSnapshot.Playback.STOPPED -> "stopped"
                else -> null
            } ?: return@mapNotNull null
            snapshot.packageName to state
        }.groupBy({ it.first }, { it.second })
        val json = JSONObject().apply {
            states.forEach { (pkg, values) -> put(pkg, values.distinct().joinToString(",")) }
        }
        enqueue { sendMedia(json.toString()) }
        mediaHandler.removeCallbacks(mediaRefresh)
        mediaHandler.postDelayed(mediaRefresh, 30_000L)
    }

    private fun sendMedia(payload: String?) {
        runCatching {
            contentResolver.call(RuleConfigContract.URI, RuleConfigContract.APP_SIGNAL, null,
                Bundle().apply { putString("event", Event(EventTypes.MEDIA_STATE, value = payload).toJson()) })
        }
    }

    companion object {
        /** Used by the system-side action bridge; never guesses among multiple player sessions. */
        fun control(context: Context, packageAndOperation: String?, command: String): Pair<Boolean, String> {
            val packageName = packageAndOperation?.takeIf(String::isNotBlank)
            val manager = context.getSystemService(MediaSessionManager::class.java)
                ?: return false to "媒体会话服务不可用"
            val controllers = runCatching {
                manager.getActiveSessions(ComponentName(context, AutomationNotificationListener::class.java))
            }.getOrElse { return false to "媒体会话授权不可用：${it.message ?: "请检查通知访问权限"}" }
            val snapshots = controllers.mapNotNull { runCatching { MediaSessionSnapshot.from(it) }.getOrNull() }
            val resolution = resolveMediaTarget(snapshots, packageName)
            val selected = when (resolution) {
                is MediaTargetResolution.Selected -> resolution.session
                MediaTargetResolution.NoSession -> return false to "当前没有可控制的媒体会话"
                is MediaTargetResolution.NotFound -> return false to "没有找到播放器 ${resolution.packageName} 的媒体会话"
                is MediaTargetResolution.Ambiguous -> return false to "有多个活动播放器会话，请指定播放器应用"
            }
            val requested = when (command.lowercase()) {
                "play" -> MediaSessionSnapshot.Control.PLAY
                "pause" -> MediaSessionSnapshot.Control.PAUSE
                "toggle", "play_pause" -> MediaSessionSnapshot.Control.PLAY_PAUSE
                "next" -> MediaSessionSnapshot.Control.NEXT
                "previous" -> MediaSessionSnapshot.Control.PREVIOUS
                "stop" -> MediaSessionSnapshot.Control.STOP
                else -> return false to "不支持的媒体命令：$command"
            }
            if (!selected.supports(requested)) return false to "${selected.packageName} 不支持 $command 操作"
            val controller = controllers.firstOrNull { it.packageName == selected.packageName }
                ?: return false to "播放器会话已结束"
            return runCatching {
                when (requested) {
                        MediaSessionSnapshot.Control.PLAY -> controller.transportControls.play()
                        MediaSessionSnapshot.Control.PAUSE -> controller.transportControls.pause()
                        MediaSessionSnapshot.Control.PLAY_PAUSE -> {
                            if (selected.playback == MediaSessionSnapshot.Playback.PLAYING) controller.transportControls.pause()
                            else controller.transportControls.play()
                        }
                        MediaSessionSnapshot.Control.NEXT -> controller.transportControls.skipToNext()
                        MediaSessionSnapshot.Control.PREVIOUS -> controller.transportControls.skipToPrevious()
                        MediaSessionSnapshot.Control.STOP -> controller.transportControls.stop()
                }
                true to "已向 ${selected.packageName} 提交 $command 控制"
            }.getOrElse { false to "播放器拒绝控制或会话已结束" }
        }

    }
}

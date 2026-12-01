package com.devingo.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.devingo.app.notification.ACTIVITY_DATA_KEYS
import com.devingo.app.notification.ACTIVITY_MAX_ROWS
import com.devingo.app.notification.ActivityPresentation
import com.devingo.app.notification.ActivityPhase
import com.devingo.app.notification.ActivitySnapshot
import com.devingo.app.notification.DONE_VISIBLE_MS
import com.devingo.app.notification.KEY_ACTIVE
import com.devingo.app.notification.activityLineKey
import com.devingo.app.notification.activityRows

/**
 * Keeps the process (and therefore the WebSocket to the bridge) alive while
 * a Devin session is open. The persistent notification doubles as the
 * Android Live Updates surface: [ACTION_UPDATE] rebuilds it from the latest
 * aggregate snapshot — a single live session gets the rich per-session card
 * (chronometer + indeterminate progress + approval actions); ≥2 sessions get
 * the multi-session aggregate. Idle/reconnecting states never promote.
 */
class SessionService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleRepost: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /**
     * The application-level ACP connection owner. Getting it here pins the
     * singleton to the keep-alive service's lifetime — service restarts reuse
     * the same manager/socket instead of spinning up a duplicate.
     */
    private lateinit var connectionManager: ConnectionManager

    override fun onCreate() {
        super.onCreate()
        connectionManager = ConnectionManager.get(application)
        connectionManager.startLiveActivityPipeline()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                idleRepost?.let(mainHandler::removeCallbacks)
                idleRepost = null
                releaseWakeLocks()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                lastStatus = LiveStatus(
                    state = runCatching {
                        LiveStatus.State.valueOf(intent.getStringExtra(EXTRA_STATE).orEmpty())
                    }.getOrDefault(LiveStatus.State.Idle),
                    title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "DevinGo" },
                    detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty(),
                    startedAtMillis = intent.getLongExtra(EXTRA_STARTED_AT, 0L),
                    promoteOngoing = intent.getBooleanExtra(EXTRA_PROMOTE, false),
                    allowLabel = intent.getStringExtra(EXTRA_ALLOW_LABEL) ?: "允许",
                    denyLabel = intent.getStringExtra(EXTRA_DENY_LABEL) ?: "拒绝",
                    sessionId = intent.getStringExtra(Notifier.EXTRA_SESSION_ID),
                    permissionRequestId = intent.getLongExtra(EXTRA_REQUEST_ID, 0L),
                    permissionToolCallId = intent.getStringExtra(EXTRA_TOOL_CALL_ID),
                    pendingCount = intent.getIntExtra(EXTRA_PENDING_COUNT, 0),
                    action = intent.getStringExtra(EXTRA_ACTION),
                    steps = intent.getIntExtra(EXTRA_STEPS, 0),
                    filesChanged = intent.getIntExtra(EXTRA_FILES_CHANGED, 0),
                    added = intent.getIntExtra(EXTRA_ADDED, 0),
                    removed = intent.getIntExtra(EXTRA_REMOVED, 0),
                    planDone = intent.getIntExtra(EXTRA_PLAN_DONE, 0),
                    planTotal = intent.getIntExtra(EXTRA_PLAN_TOTAL, 0),
                    planCurrent = intent.getStringExtra(EXTRA_PLAN_CURRENT),
                    queued = intent.getIntExtra(EXTRA_QUEUED, 0),
                    errorSummary = intent.getStringExtra(EXTRA_ERROR_SUMMARY),
                    finishedElapsedMs = intent.getLongExtra(EXTRA_FINISHED_ELAPSED, 0L),
                )
                lastActivity = readActivity(intent)
            }
        }
        // Rearm on every redelivery — a sticky restart with a surviving
        // terminal lastStatus still needs the timeout repost.
        scheduleIdleRepost()
        // null intent = START_STICKY restart: repost whatever we last knew.
        startForegroundWithType(buildNotification())
        holdWakeLocks()
        return START_STICKY
    }

    /**
     * The service keeps the process alive but not the CPU: in doze the
     * OkHttp ping scheduler sleeps with it, the bridge's ping watchdog
     * (25s + 10s) then drops the socket as half-open — the next wake
     * surfaces as "连接断开: EOFException". A battery-whitelist exemption
     * lifts doze's network restriction, never the sleep itself. Held for
     * the service's whole life — that lifetime already means "socket
     * stays up" (connected/reconnecting + keepAlive). The WiFi high-perf
     * lock keeps LAN pings out of power-save batching.
     */
    private fun holdWakeLocks() {
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "devingo:session")
                .apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld != true) wakeLock?.acquire()
        if (wifiLock == null) {
            wifiLock = (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "devingo:session")
                ?.apply { setReferenceCounted(false) }
        }
        if (wifiLock?.isHeld != true) runCatching { wifiLock?.acquire() }
    }

    private fun releaseWakeLocks() {
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (wifiLock?.isHeld == true) wifiLock?.release()
    }

    override fun onDestroy() {
        releaseWakeLocks()
        super.onDestroy()
    }

    /**
     * A finished card (Done/Failed) clears itself via setTimeoutAfter; when
     * that fires the FGS must still show something, so repost plain idle text.
     */
    private fun scheduleIdleRepost() {
        idleRepost?.let(mainHandler::removeCallbacks)
        idleRepost = null
        val s = lastStatus
        // Terminal card: the single-session Done/Failed card, or an
        // aggregate whose rows all finished ("active" extra unset).
        val terminal = lastActivity?.let { it[KEY_ACTIVE] == "false" }
            ?: (s?.state == LiveStatus.State.Done || s?.state == LiveStatus.State.Failed)
        if (s != null && terminal) {
            val r = Runnable {
                idleRepost = null
                lastStatus = LiveStatus(
                    state = LiveStatus.State.Idle,
                    title = s.title,
                    detail = "等待指令",
                    startedAtMillis = s.startedAtMillis,
                )
                lastActivity = null
                startForegroundWithType(buildNotification())
            }
            idleRepost = r
            mainHandler.postDelayed(r, DONE_VISIBLE_MS)
        }
    }

    /**
     * Rebuild the aggregate extras map pushed on an ACTION_UPDATE — the
     * string-only shape that lets a START_STICKY restart re-render the
     * same card. Null when this update is a single-session card.
     */
    private fun readActivity(intent: Intent): Map<String, String>? {
        if (intent.getStringExtra(activityLineKey(0)) == null) return null
        return buildMap {
            (0 until ACTIVITY_MAX_ROWS).forEach { i ->
                intent.getStringExtra(activityLineKey(i))?.let { put(activityLineKey(i), it) }
            }
            ACTIVITY_DATA_KEYS.forEach { key ->
                intent.getStringExtra(key)?.let { put(key, it) }
            }
        }
    }

    /** dataSync hit its daily quota (API 35+): stop cleanly, don't crash. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseWakeLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val status = lastStatus
            ?: LiveStatus(
                state = LiveStatus.State.Idle,
                title = fallbackTitle ?: "DevinGo",
                detail = "等待指令",
                startedAtMillis = 0L,
            )
        val builder = NotificationCompat.Builder(this, Notifier.CHANNEL_SESSION)
            .setSmallIcon(R.drawable.ic_stat_devingo)
            .setOngoing(true)
            // T6.5: no "打开" action — the card body itself is the way in.
            .setOnlyAlertOnce(true)
            .setSilent(true)
            // Colorized notifications can't be promoted to Live Updates.
            .setColorized(false)
            .setContentIntent(openIntent(REQ_CONTENT, status))

        // ≥2 live session rows switch the card to the multi-session
        // aggregate; a single session keeps the rich per-session card.
        val activity = lastActivity
        if (activity != null && activityRows(activity).size >= 2) {
            applyAggregate(builder, activity, status)
        } else {
            builder
                .setContentTitle(notificationTitle(status))
                .setContentText(notificationText(status))
            applyStatusStyle(builder, status)
        }

        // Broadcast actions answer the exact request in the background —
        // but only when it is THE pending approval; with several waiting the
        // card shows the count and tapping opens the app to handle them.
        // On an aggregated card [status] is the hero row — its identity
        // keys these PendingIntents.
        if (status.state == LiveStatus.State.NeedsPermission && status.pendingCount <= 1) {
            builder
                .addAction(
                    0, status.allowLabel,
                    broadcastIntent(requestKey(status) * 2, PermissionActionReceiver.ACTION_ALLOW, status),
                )
                .addAction(
                    0, status.denyLabel,
                    broadcastIntent(requestKey(status) * 2 + 1, PermissionActionReceiver.ACTION_DENY, status),
                )
        }
        // T6.5: a running turn offers 停止 — same broadcast pattern as the
        // permission actions (no activity trampoline), keyed per session.
        if (status.state == LiveStatus.State.Working) {
            builder.addAction(
                0, "停止",
                PendingIntent.getBroadcast(
                    this, REQ_STOP_BASE + (status.sessionId?.hashCode() ?: 0),
                    Intent(this, PermissionActionReceiver::class.java)
                        .setAction(PermissionActionReceiver.ACTION_STOP_TURN)
                        .putExtra(Notifier.EXTRA_SESSION_ID, status.sessionId),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
        // T6.5: a finished turn with an actual diff offers 查看改动 — opens
        // the session and asks ChatScreen for the review sheet.
        if (status.state == LiveStatus.State.Done && status.filesChanged > 0) {
            builder.addAction(
                0, "查看改动",
                PendingIntent.getActivity(
                    this, REQ_REVIEW_BASE + (status.sessionId?.hashCode() ?: 0),
                    Intent(this, MainActivity::class.java)
                        .putExtra(Notifier.EXTRA_SESSION_ID, status.sessionId)
                        .putExtra(EXTRA_OPEN_REVIEW, true),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        }
        return builder.build()
    }

    /** The single-session card — the layered shape T6.4 specifies. */
    private fun applyStatusStyle(builder: NotificationCompat.Builder, status: LiveStatus) {
        when (status.state) {
            LiveStatus.State.Working -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .setUsesChronometer(true)
                    .setWhen(
                        status.startedAtMillis.takeIf { it > 0 }
                            ?: System.currentTimeMillis(),
                    )
                    // A plan maps onto the API-36 segmented bar (one segment
                    // per entry, filled to done/total); no plan → the same
                    // indeterminate bar as before. androidx.core 1.18 carries
                    // ProgressStyle/Segment — no legacy fallback needed.
                    .setStyle(
                        if (status.planTotal > 0) {
                            NotificationCompat.ProgressStyle()
                                .setProgressSegments(
                                    List(status.planTotal) {
                                        NotificationCompat.ProgressStyle.Segment(1)
                                    },
                                )
                                .setProgress(status.planDone * 100 / status.planTotal)
                        } else {
                            NotificationCompat.ProgressStyle()
                                .setProgressIndeterminate(true)
                        },
                    )
                    .setShortCriticalText(
                        if (status.planTotal > 0) {
                            "${status.planDone}/${status.planTotal}"
                        } else {
                            "工作中"
                        },
                    )
                    .setSubText(liveSubText(status))
                    .setRequestPromotedOngoing(status.promoteOngoing)
            }
            LiveStatus.State.NeedsPermission -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setShortCriticalText("待授权")
                    .setRequestPromotedOngoing(status.promoteOngoing)
            }
            LiveStatus.State.NeedsInput -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setShortCriticalText("待回答")
                    .setRequestPromotedOngoing(status.promoteOngoing)
            }
            LiveStatus.State.Reconnecting -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setRequestPromotedOngoing(false)
            }
            LiveStatus.State.Done -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setShortCriticalText("已完成")
                    .setRequestPromotedOngoing(status.promoteOngoing)
                    .setTimeoutAfter(DONE_VISIBLE_MS)
            }
            LiveStatus.State.Failed -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setShortCriticalText("失败")
                    .setSubText(elapsedSubText(status))
                    .setRequestPromotedOngoing(status.promoteOngoing)
                    .setTimeoutAfter(DONE_VISIBLE_MS)
            }
            LiveStatus.State.Idle -> {
                builder
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setRequestPromotedOngoing(false)
            }
        }
    }

    /** Working third line: 第 N 步 · +A −R · 排队 Q — only what's known. */
    private fun liveSubText(status: LiveStatus): CharSequence? = listOfNotNull(
        if (status.steps > 0) "第 ${status.steps} 步" else null,
        if (status.added > 0 || status.removed > 0) {
            "+${status.added} −${status.removed}"
        } else {
            null
        },
        if (status.queued > 0) "排队 ${status.queued}" else null,
    ).joinToString(" · ").takeIf { it.isNotBlank() }

    /** The Failed card's third line: how long the turn lasted. */
    private fun elapsedSubText(status: LiveStatus): CharSequence? =
        status.finishedElapsedMs.takeIf { it > 0 }?.let {
            val s = it / 1000
            "用时 ${s / 60}:${(s % 60).toString().padStart(2, '0')}"
        }

    /**
     * The multi-session aggregate (N6.3, port of t3code's agent-activity
     * card): tinted title + one colored status row per session. [hero] is
     * the leading session's [LiveStatus] — its promote flag and approval
     * identity apply to the whole card.
     */
    private fun applyAggregate(
        builder: NotificationCompat.Builder,
        data: Map<String, String>,
        hero: LiveStatus,
    ) {
        val active = data[KEY_ACTIVE] != "false"
        val presentation = ActivityPresentation(data, active)
        presentation.applyTo(builder, this)
        // The liveUpdates pref still gates promotion — but the aggregate
        // only earns the Live Updates slot for a needs-user or running
        // hero; a batch of finished cards isn't worth promoting.
        val promote = hero.promoteOngoing &&
            (presentation.phase?.needsUser == true ||
                presentation.phase == ActivityPhase.RUNNING)
        builder
            .setCategory(
                if (presentation.phase == ActivityPhase.RUNNING) {
                    NotificationCompat.CATEGORY_PROGRESS
                } else {
                    NotificationCompat.CATEGORY_SERVICE
                },
            )
            .setShortCriticalText(presentation.chip)
            .setRequestPromotedOngoing(promote)
        // All rows finished: the card self-expires like the single
        // Done/Failed card, then the repost shows plain idle text.
        if (!active) builder.setTimeoutAfter(DONE_VISIBLE_MS)
    }

    private fun notificationTitle(status: LiveStatus): String = when (status.state) {
        // T6.4: the session name headlines its own running card; the action
        // is the body and 第 N 步/+A −R/排队 lives in subText.
        LiveStatus.State.Working -> status.title
        LiveStatus.State.NeedsPermission -> "需要你的授权"
        LiveStatus.State.NeedsInput -> "需要你的回答"
        LiveStatus.State.Reconnecting -> "正在重连…"
        LiveStatus.State.Done, LiveStatus.State.Failed -> status.title
        LiveStatus.State.Idle -> status.title
    }

    private fun notificationText(status: LiveStatus): String = when (status.state) {
        LiveStatus.State.Working -> status.detail.ifBlank { "处理中" }
        LiveStatus.State.NeedsPermission -> if (status.pendingCount > 1) {
            "${status.pendingCount} 个审批待处理"
        } else {
            status.detail.ifBlank { "等待授权" }
        }
        LiveStatus.State.NeedsInput -> status.detail.ifBlank { "Devin 有问题需要你回答" }
        LiveStatus.State.Reconnecting -> "连接中断，正在重试"
        LiveStatus.State.Done, LiveStatus.State.Failed -> status.detail
        LiveStatus.State.Idle -> "等待指令"
    }

    // The hero session's id rides the tap so an aggregated card lands on
    // the session that's actually asking/working, not wherever the user
    // last looked (t3's activity_path deep link).
    private fun openIntent(requestCode: Int, status: LiveStatus): PendingIntent =
        PendingIntent.getActivity(
            this, requestCode,
            Intent(this, MainActivity::class.java)
                .putExtra(Notifier.EXTRA_SESSION_ID, status.sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /**
     * The permission actions fire a broadcast, not the activity: the
     * receiver answers the exact (sessionId, requestId, toolCallId) request
     * in the background and refreshes this card itself.
     */
    /**
     * Per-request PendingIntent identity: a stale rendered card keeps ITS
     * request's extras instead of having them overwritten by the next
     * buildNotification — a tap then resolves nothing and opens the app.
     * (Extras don't count toward PendingIntent identity; requestCode does.)
     */
    private fun requestKey(status: LiveStatus): Int =
        31 * (status.sessionId?.hashCode() ?: 0) + status.permissionRequestId.hashCode()

    private fun broadcastIntent(
        requestCode: Int,
        action: String,
        status: LiveStatus,
    ): PendingIntent = PendingIntent.getBroadcast(
        this, requestCode,
        Intent(this, PermissionActionReceiver::class.java)
            .setAction(action)
            .putExtra(Notifier.EXTRA_SESSION_ID, status.sessionId)
            .putExtra(PermissionActionReceiver.EXTRA_REQUEST_ID, status.permissionRequestId)
            .putExtra(PermissionActionReceiver.EXTRA_TOOL_CALL_ID, status.permissionToolCallId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun startForegroundWithType(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(ID, notification)
        }
    }

    companion object {
        private const val ID = 1000
        const val ACTION_STOP = "com.devingo.app.STOP_SESSION_SERVICE"
        const val ACTION_UPDATE = "com.devingo.app.UPDATE_SESSION_SERVICE"
        const val EXTRA_NOTIFICATION_ACTION = "live_notification_action"
        const val EXTRA_ACTION_ALLOW = "allow"
        const val EXTRA_ACTION_DENY = "deny"
        /** T6.5: "查看改动" opens the session AND asks for its review sheet. */
        const val EXTRA_OPEN_REVIEW = "live_open_review"
        private const val REQ_CONTENT = 0
        // Per-session PendingIntent identity — a stale card's action still
        // carries ITS session (extras aren't part of the identity).
        private const val REQ_STOP_BASE = 10_000
        private const val REQ_REVIEW_BASE = 20_000
        private const val EXTRA_STATE = "live_state"
        private const val EXTRA_TITLE = "live_title"
        private const val EXTRA_DETAIL = "live_detail"
        private const val EXTRA_STARTED_AT = "live_started_at"
        private const val EXTRA_PROMOTE = "live_promote"
        private const val EXTRA_ALLOW_LABEL = "live_allow_label"
        private const val EXTRA_DENY_LABEL = "live_deny_label"
        private const val EXTRA_REQUEST_ID = "live_permission_request_id"
        private const val EXTRA_TOOL_CALL_ID = "live_permission_tool_call_id"
        private const val EXTRA_PENDING_COUNT = "live_pending_count"
        // T6.3: the full LiveStatus survives START_STICKY redelivery.
        private const val EXTRA_ACTION = "live_action"
        private const val EXTRA_STEPS = "live_steps"
        private const val EXTRA_FILES_CHANGED = "live_files_changed"
        private const val EXTRA_ADDED = "live_added"
        private const val EXTRA_REMOVED = "live_removed"
        private const val EXTRA_PLAN_DONE = "live_plan_done"
        private const val EXTRA_PLAN_TOTAL = "live_plan_total"
        private const val EXTRA_PLAN_CURRENT = "live_plan_current"
        private const val EXTRA_QUEUED = "live_queued"
        private const val EXTRA_ERROR_SUMMARY = "live_error_summary"
        private const val EXTRA_FINISHED_ELAPSED = "live_finished_elapsed"

        /** Survives START_STICKY restarts while the process lives — the
         *  hero card's status (the aggregate's leading session). */
        @Volatile internal var lastStatus: LiveStatus? = null

        /** The aggregate card's relay extras; null = single-session card. */
        @Volatile private var lastActivity: Map<String, String>? = null
        @Volatile private var fallbackTitle: String? = null

        fun start(context: Context, title: String?) {
            fallbackTitle = title
            // Starting a service from the background throws — a stopped
            // activity's collectors can still push. Skip silently; the next
            // foreground pass re-pushes (FGS presence also exempts this).
            runCatching {
                context.startForegroundService(
                    Intent(context, SessionService::class.java),
                )
            }
        }

        /**
         * Push the aggregate snapshot: [ActivitySnapshot.hero] fills the
         * long-lived extras (state/approval identity) and [ActivitySnapshot.extras]
         * the relay-shaped `activity_*` lines — strings only, so an
         * ACTION_UPDATE restart rebuilds the identical card.
         */
        internal fun update(context: Context, snapshot: ActivitySnapshot) {
            val status = snapshot.hero
            lastStatus = status
            lastActivity = snapshot.extras.takeIf { it.isNotEmpty() }
            runCatching { context.startService(
                Intent(context, SessionService::class.java)
                    .setAction(ACTION_UPDATE)
                    .putExtra(EXTRA_STATE, status.state.name)
                    .putExtra(EXTRA_TITLE, status.title)
                    .putExtra(EXTRA_DETAIL, status.detail)
                    .putExtra(EXTRA_STARTED_AT, status.startedAtMillis)
                    .putExtra(EXTRA_PROMOTE, status.promoteOngoing)
                    .putExtra(EXTRA_ALLOW_LABEL, status.allowLabel)
                    .putExtra(EXTRA_DENY_LABEL, status.denyLabel)
                    .putExtra(Notifier.EXTRA_SESSION_ID, status.sessionId)
                    .putExtra(EXTRA_REQUEST_ID, status.permissionRequestId)
                    .putExtra(EXTRA_TOOL_CALL_ID, status.permissionToolCallId)
                    .putExtra(EXTRA_PENDING_COUNT, status.pendingCount)
                    .putExtra(EXTRA_ACTION, status.action)
                    .putExtra(EXTRA_STEPS, status.steps)
                    .putExtra(EXTRA_FILES_CHANGED, status.filesChanged)
                    .putExtra(EXTRA_ADDED, status.added)
                    .putExtra(EXTRA_REMOVED, status.removed)
                    .putExtra(EXTRA_PLAN_DONE, status.planDone)
                    .putExtra(EXTRA_PLAN_TOTAL, status.planTotal)
                    .putExtra(EXTRA_PLAN_CURRENT, status.planCurrent)
                    .putExtra(EXTRA_QUEUED, status.queued)
                    .putExtra(EXTRA_ERROR_SUMMARY, status.errorSummary)
                    .putExtra(EXTRA_FINISHED_ELAPSED, status.finishedElapsedMs)
                    .apply {
                        snapshot.extras.forEach { (k, v) -> putExtra(k, v) }
                    },
            ) }
        }

        fun stop(context: Context) {
            lastStatus = null
            lastActivity = null
            runCatching {
                context.startService(
                    Intent(context, SessionService::class.java)
                        .setAction(ACTION_STOP),
                )
            }
        }
    }
}

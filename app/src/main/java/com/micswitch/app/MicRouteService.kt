package com.micswitch.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock

/**
 * Keeps the selected microphone in use by other apps while they record.
 *
 * There is no root and no public API to force another app's input device directly.
 * What this service does:
 *  - watches AudioRecordingCallback / activeRecordingConfigurations to know when
 *    some other app is capturing audio;
 *  - while that happens, becomes the audio mode owner (MODE_IN_COMMUNICATION) and
 *    selects the matching communication sink via AudioManager.setCommunicationDevice()
 *    (Android 12+). The platform pairs that sink with its matching source, e.g.
 *    built-in speaker -> built-in microphone, which overrides the "USB headset" default;
 *  - re-asserts the route if a VoIP app or the system changes it;
 *  - never holds its own AudioRecord in the background (otherwise Android would
 *    silence the other app's capture);
 *  - releases mode/route as soon as the other app stops recording.
 */
class MicRouteService : Service() {

    companion object {
        const val ACTION_START = "com.micswitch.app.action.START"
        const val ACTION_STOP = "com.micswitch.app.action.STOP"
        const val ACTION_TARGET_CHANGED = "com.micswitch.app.action.TARGET_CHANGED"

        private const val CHANNEL_ID = "micswitch_status"
        private const val NOTIF_ID = 1
        private const val WATCHDOG_MS = 1000L
        private const val DISENGAGE_DELAY_MS = 700L
        private const val LOG_THROTTLE_MS = 8000L
        private const val WARN_THROTTLE_MS = 15000L

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var engineText: String = ""
    }

    private lateinit var am: AudioManager
    private lateinit var nm: NotificationManager
    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var active = false
    @Volatile private var externalRecording = false
    @Volatile private var engaged = false
    @Volatile private var modeOwnedByUs = false
    @Volatile private var legacySpeakerOn = false

    private var commListener: Any? = null
    private var lastStateKey = ""
    private var lastNotifText = ""
    private var lastOtherSummary = ""
    private var lastEnforceLogAt = 0L
    private var lastWarnLogAt = 0L
    private var disengageRunnable: Runnable? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            val src = added.filter { it.isSource }
            if (src.isNotEmpty()) Logger.log("Подключено: " + src.joinToString { typeName(it.type) })
            handler.post { onDevicesChanged() }
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val src = removed.filter { it.isSource }
            if (src.isNotEmpty()) Logger.log("Отключено: " + src.joinToString { typeName(it.type) })
            handler.post { onDevicesChanged() }
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (!active) return
            val list: List<AudioRecordingConfiguration> = configs
            handleConfigs(list)
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!active || !engaged) return
            if (!externalRecording) {
                scheduleDisengage("запись других приложений завершена")
                return
            }
            enforce()
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        registerCallbacks()
        Logger.log("Служба создана")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TARGET_CHANGED -> {
                if (!active) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundFg()
                onTargetChanged()
                return START_NOT_STICKY
            }
            else -> {
                engineText = ""
                active = true
                isRunning = true
                startForegroundFg()
                Logger.log("Служба запущена")
                updateState("waiting", waitingText(), forceLog = true)
                Logger.onStatus?.invoke(true)
                val current: List<AudioRecordingConfiguration> = try {
                    am.activeRecordingConfigurations
                } catch (e: Exception) {
                    emptyList()
                }
                handleConfigs(current)
                return START_NOT_STICKY
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        active = false
        cancelDisengage()
        handler.removeCallbacks(watchdog)
        if (engaged) {
            engaged = false
            Logger.log("Служба остановлена — возвращаю обычный режим")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) releaseLegacy()
        legacySpeakerOn = false
        try {
            if (modeOwnedByUs && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
        modeOwnedByUs = false
        unregisterCallbacks()
        isRunning = false
        engineText = ""
        lastStateKey = ""
        lastNotifText = ""
        lastOtherSummary = ""
        lastEnforceLogAt = 0L
        lastWarnLogAt = 0L
        try {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        Logger.log("Служба остановлена")
        Logger.onStatus?.invoke(false)
        Logger.onLevel?.invoke(0)
        Logger.onRouted?.invoke("—")
        super.onDestroy()
    }

    private fun registerCallbacks() {
        try {
            am.registerAudioDeviceCallback(deviceCallback, handler)
        } catch (e: Exception) {
            Logger.log("Не удалось подписаться на устройства: ${e.message}")
        }
        try {
            am.registerAudioRecordingCallback(recordingCallback, handler)
        } catch (e: Exception) {
            Logger.log("Не удалось подписаться на записи: ${e.message}")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val l = AudioManager.OnCommunicationDeviceChangedListener { _ -> onSystemRouteChanged() }
                am.addOnCommunicationDeviceChangedListener(mainExecutor, l)
                commListener = l
            } catch (e: Exception) {
                Logger.log("Не удалось подписаться на смену маршрута: ${e.message}")
            }
        }
    }

    private fun unregisterCallbacks() {
        try {
            am.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        try {
            am.unregisterAudioRecordingCallback(recordingCallback)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val l = commListener as? AudioManager.OnCommunicationDeviceChangedListener
                if (l != null) am.removeOnCommunicationDeviceChangedListener(l)
            } catch (_: Exception) {
            }
        }
        commListener = null
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "MicSwitch", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Состояние переключателя микрофона"
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundFg() {
        val text = engineText.ifEmpty { "Запуск…" }
        val notif = buildNotification(text)
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, MicRouteService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIcon = Icon.createWithResource(this, android.R.drawable.ic_media_pause)
        val stopAction = Notification.Action.Builder(stopIcon, getString(R.string.notif_action_stop), stopPi).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun targetLabel(): String =
        AudioDevices.resolve(am, this)?.let { AudioDevices.label(it) } ?: "нет микрофона"

    private fun waitingText(): String = "Ожидание записи · цель: ${targetLabel()}"

    private fun updateState(key: String, text: String, forceLog: Boolean = false) {
        engineText = text
        if (forceLog || key != lastStateKey) {
            lastStateKey = key
            Logger.log(text)
        }
        Logger.onEngine?.invoke(text)
        if (text != lastNotifText) {
            lastNotifText = text
            try {
                nm.notify(NOTIF_ID, buildNotification(text))
            } catch (_: Exception) {
            }
        }
    }

    private fun handleConfigs(configs: List<AudioRecordingConfiguration>) {
        val others = configs.filter { !CaptureSessions.contains(it.clientAudioSessionId) }
        val wasExternal = externalRecording
        externalRecording = others.isNotEmpty()

        val summary = others.map { c ->
            val dev = c.audioDevice
            val sil = if (c.isClientSilenced) " [тишина]" else ""
            "${sourceName(c.clientAudioSource)} → ${dev?.let { typeName(it.type) } ?: "?"}$sil"
        }.distinct().sorted().joinToString("; ")
        if (summary.isNotEmpty()) {
            if (summary != lastOtherSummary) {
                lastOtherSummary = summary
                Logger.log("Пишут другие приложения: $summary")
            }
        } else {
            lastOtherSummary = ""
        }

        if (externalRecording) {
            cancelDisengage()
            if (!engaged) {
                engage(if (wasExternal) "продолжение записи" else "обнаружена запись другого приложения")
            }
        } else if (wasExternal) {
            scheduleDisengage("другие приложения перестали писать")
        }
    }

    private fun onSystemRouteChanged() {
        handler.post {
            if (active && engaged && externalRecording) {
                enforce()
                scheduleWatchdog()
            }
        }
    }

    private fun onDevicesChanged() {
        if (!active) return
        if (externalRecording) {
            if (engaged) enforce() else engage("изменение списка устройств")
        } else {
            updateState("waiting", waitingText())
        }
    }

    private fun onTargetChanged() {
        val target = AudioDevices.resolve(am, this)
        if (target == null) {
            Logger.log("Новая цель: микрофон не найден")
            if (engaged) updateState("no-target", "Нет доступного микрофона")
            return
        }
        Logger.log("Новая цель: ${AudioDevices.label(target)} (тип ${target.type}, id ${target.id})")
        if (externalRecording) {
            engage("смена цели")
        } else {
            updateState("waiting", waitingText())
        }
    }

    private fun engage(reason: String) {
        val target = AudioDevices.resolve(am, this)
        if (target == null) {
            engaged = true
            updateState("no-target", "Нет доступного микрофона")
            scheduleWatchdog()
            return
        }
        val mode = try {
            am.mode
        } catch (e: Exception) {
            AudioManager.MODE_NORMAL
        }
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            engaged = true
            updateState("call", "Идёт звонок — не вмешиваюсь в маршрут")
            scheduleWatchdog()
            return
        }
        cancelDisengage()
        Logger.log("Перехват ($reason): ${AudioDevices.label(target)}; режим до перехвата: $mode")

        val modeOk = setCommMode()
        if (modeOk) {
            modeOwnedByUs = true
        } else {
            Logger.log("Не удалось включить режим связи (MODE_IN_COMMUNICATION)")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sink = AudioDevices.findCommSink(am, target)
            if (sink != null) {
                val ok = setSink(sink)
                val cur = try {
                    am.communicationDevice
                } catch (e: Exception) {
                    null
                }
                Logger.log("setCommunicationDevice(${typeName(sink.type)}) -> $ok; сейчас: ${cur?.let { typeName(it.type) } ?: "не задано"}")
            } else {
                Logger.log("Не найдено устройство связи для «${AudioDevices.label(target)}»")
            }
            if (target.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) stopLegacySco()
        } else {
            applyLegacy(target)
        }

        engaged = true
        updateState("holding:" + target.type + ":" + target.id, "Удерживаю: ${AudioDevices.label(target)}")
        scheduleWatchdog()
    }

    private fun enforce() {
        if (!active || !engaged || !externalRecording) return
        val target = AudioDevices.resolve(am, this)
        if (target == null) {
            updateState("no-target", "Нет доступного микрофона")
            return
        }
        val mode = try {
            am.mode
        } catch (e: Exception) {
            AudioManager.MODE_NORMAL
        }
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            updateState("call", "Идёт звонок — не вмешиваюсь в маршрут")
            return
        }
        var acted = false

        if (mode != AudioManager.MODE_IN_COMMUNICATION) {
            if (setCommMode()) {
                modeOwnedByUs = true
                acted = true
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sink = AudioDevices.findCommSink(am, target)
            if (sink != null) {
                val cur = try {
                    am.communicationDevice
                } catch (e: Exception) {
                    null
                }
                val matches = cur != null && cur.id == sink.id && cur.type == sink.type
                if (!matches) {
                    // Re-take mode ownership first: priority belongs to the latest app that set
                    // MODE_IN_COMMUNICATION, so a VoIP app that took over gets outranked again.
                    if (setCommMode()) modeOwnedByUs = true
                    val res = setSink(sink)
                    val now = try {
                        am.communicationDevice
                    } catch (e: Exception) {
                        null
                    }
                    if (now == null || now.id != sink.id) {
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastWarnLogAt > WARN_THROTTLE_MS) {
                            lastWarnLogAt = t
                            Logger.log("Система пока не принимает маршрут «${typeName(sink.type)}» (setCommunicationDevice=$res)")
                        }
                    }
                    acted = true
                }
            }
        } else {
            applyLegacy(target)
            acted = true
        }

        if (acted) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastEnforceLogAt > LOG_THROTTLE_MS) {
                lastEnforceLogAt = now
                Logger.log("Маршрут переподтверждён: ${AudioDevices.label(target)}")
            }
        }
        updateState("holding:" + target.type + ":" + target.id, "Удерживаю: ${AudioDevices.label(target)}")
    }

    private fun scheduleWatchdog() {
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private fun scheduleDisengage(reason: String) {
        cancelDisengage()
        val r = Runnable {
            disengageRunnable = null
            if (active && !externalRecording) disengage(reason)
        }
        disengageRunnable = r
        handler.postDelayed(r, DISENGAGE_DELAY_MS)
    }

    private fun cancelDisengage() {
        disengageRunnable?.let { handler.removeCallbacks(it) }
        disengageRunnable = null
    }

    private fun disengage(reason: String) {
        handler.removeCallbacks(watchdog)
        if (!engaged) return
        engaged = false
        Logger.log("Возврат в обычный режим ($reason)")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        } catch (e: Exception) {
            Logger.log("clearCommunicationDevice: ${e.message}")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) releaseLegacy()
        legacySpeakerOn = false
        try {
            if (modeOwnedByUs && am.mode == AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = AudioManager.MODE_NORMAL
            }
        } catch (e: Exception) {
            Logger.log("Возврат режима: ${e.message}")
        }
        modeOwnedByUs = false
        if (active) updateState("waiting", waitingText())
    }

    private fun setCommMode(): Boolean = try {
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        true
    } catch (e: Exception) {
        false
    }

    private fun setSink(sink: AudioDeviceInfo): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            am.setCommunicationDevice(sink)
        } catch (e: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun applyLegacy(target: AudioDeviceInfo) {
        try {
            when (target.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> {
                    am.isSpeakerphoneOn = true
                    legacySpeakerOn = true
                }
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                    am.isSpeakerphoneOn = false
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                }
                else -> {
                    am.isSpeakerphoneOn = false
                }
            }
        } catch (e: Exception) {
            Logger.log("Маршрут (legacy): ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun stopLegacySco() {
        try {
            if (am.isBluetoothScoOn) {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseLegacy() {
        try {
            if (legacySpeakerOn) am.isSpeakerphoneOn = false
        } catch (_: Exception) {
        }
        stopLegacySco()
    }
}

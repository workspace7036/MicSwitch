package com.micswitch.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        private const val REQ_PERMS = 1001
        private const val TEST_MS = 5000L
    }

    private lateinit var am: AudioManager
    private lateinit var inflater: LayoutInflater

    private lateinit var deviceList: LinearLayout
    private lateinit var toggleBtn: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var testBtn: TextView
    private lateinit var clearLogBtn: TextView
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var statusSub: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var levelText: TextView
    private lateinit var routedText: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingAction: String? = null
    @Volatile private var testing = false
    @Volatile private var testRun = 0
    private var lastReportedRoute = ""
    private var deviceCallbackRegistered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            val src = added.filter { it.isSource }
            if (src.isNotEmpty() && !MicRouteService.isRunning) {
                Logger.log("Подключено: " + src.joinToString { typeName(it.type) })
            }
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            val src = removed.filter { it.isSource }
            if (src.isNotEmpty() && !MicRouteService.isRunning) {
                Logger.log("Отключено: " + src.joinToString { typeName(it.type) })
            }
            refreshDevices()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        inflater = LayoutInflater.from(this)

        deviceList = findViewById(R.id.deviceList)
        toggleBtn = findViewById(R.id.toggleBtn)
        refreshBtn = findViewById(R.id.refreshBtn)
        testBtn = findViewById(R.id.testBtn)
        clearLogBtn = findViewById(R.id.clearLogBtn)
        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        statusSub = findViewById(R.id.statusSub)
        levelBar = findViewById(R.id.levelBar)
        levelText = findViewById(R.id.levelText)
        routedText = findViewById(R.id.routedText)
        logView = findViewById(R.id.logView)
        logScroll = findViewById(R.id.logScroll)

        toggleBtn.setOnClickListener {
            if (MicRouteService.isRunning) {
                stopSwitch()
            } else {
                requestAndRun("start")
            }
        }

        refreshBtn.setOnClickListener {
            Logger.log("Обновление списка микрофонов")
            refreshDevices()
        }

        testBtn.setOnClickListener {
            if (testing) {
                stopTest()
            } else {
                requestAndRun("test")
            }
        }

        clearLogBtn.setOnClickListener {
            Logger.clear()
            logView.text = ""
        }
    }

    override fun onResume() {
        super.onResume()

        Logger.onLog = { line -> runOnUiThread { appendLog(line) } }
        Logger.onLevel = { pct -> runOnUiThread { setLevel(pct) } }
        Logger.onStatus = { _ -> runOnUiThread { updateStatusUi() } }
        Logger.onEngine = { _ -> runOnUiThread { updateStatusUi() } }
        Logger.onRouted = { v -> runOnUiThread { showRouted(v) } }

        try {
            am.registerAudioDeviceCallback(deviceCallback, mainHandler)
            deviceCallbackRegistered = true
        } catch (e: Exception) {
            Logger.log("Не удалось подписаться на устройства: ${e.message}")
        }

        populateLog()
        refreshDevices()
        updateStatusUi()

        if (!testing) {
            testBtn.setText(R.string.test_start)
            setLevel(0)
            routedText.setText(R.string.routed_none)
        }
    }

    override fun onPause() {
        super.onPause()
        if (testing) stopTest()
        if (deviceCallbackRegistered) {
            try {
                am.unregisterAudioDeviceCallback(deviceCallback)
            } catch (_: Exception) {
            }
            deviceCallbackRegistered = false
        }
        Logger.onLog = null
        Logger.onLevel = null
        Logger.onStatus = null
        Logger.onEngine = null
        Logger.onRouted = null
    }

    private fun isGranted(perm: String): Boolean =
        checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun needsBtPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            AudioDevices.resolve(am, this)?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    private fun requestAndRun(action: String) {
        pendingAction = action
        val need = mutableListOf<String>()
        if (!isGranted(Manifest.permission.RECORD_AUDIO)) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needsBtPermission() && !isGranted(Manifest.permission.BLUETOOTH_CONNECT)) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (action == "start" && Build.VERSION.SDK_INT >= 33 &&
            !Prefs.wasNotifAsked(this) && !isGranted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            Prefs.markNotifAsked(this)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isEmpty()) {
            pendingAction = null
            runAction(action)
            return
        }
        requestPermissions(need.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val action = pendingAction ?: return
        pendingAction = null

        val audioOk = isGranted(Manifest.permission.RECORD_AUDIO)
        val btOk = !needsBtPermission() || isGranted(Manifest.permission.BLUETOOTH_CONNECT)
        if (!audioOk || !btOk) {
            val what = when {
                !audioOk && !btOk -> "микрофон и Bluetooth"
                !audioOk -> "микрофон"
                else -> "Bluetooth"
            }
            Logger.log("Нужно разрешение ($what) — нажмите кнопку ещё раз и разрешите доступ")
            updateStatusUi()
            return
        }
        runAction(action)
    }

    private fun runAction(action: String) {
        when (action) {
            "start" -> startSwitch()
            "test" -> startTest()
        }
    }

    private fun startSwitch() {
        val target = AudioDevices.resolve(am, this)
        if (target == null) {
            Logger.log("Не найден ни один микрофон — запуск отменён")
            return
        }
        if (MicRouteService.isRunning) return
        Logger.log("Включаю переключатель, цель: ${AudioDevices.label(target)}")
        try {
            startForegroundService(
                Intent(this, MicRouteService::class.java).setAction(MicRouteService.ACTION_START)
            )
        } catch (e: Exception) {
            Logger.log("Не удалось запустить службу: ${e.message}")
        }
    }

    private fun stopSwitch() {
        Logger.log("Выключаю переключатель")
        try {
            stopService(Intent(this, MicRouteService::class.java))
        } catch (e: Exception) {
            Logger.log("Не удалось остановить службу: ${e.message}")
        }
        mainHandler.post { updateStatusUi() }
    }

    private fun refreshDevices() {
        val list = AudioDevices.inputs(am)
        val target = AudioDevices.resolve(am, this)

        if (target != null) {
            val savedType = Prefs.savedType(this)
            val savedAddr = Prefs.savedAddr(this).trim()
            val targetAddr = (target.address ?: "").trim()
            if (savedType != target.type || savedAddr != targetAddr) {
                if (savedType != AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    Logger.log("Ранее выбранный микрофон недоступен — выбран: ${AudioDevices.label(target)}")
                }
                Prefs.saveTarget(this, target)
            }
        }

        deviceList.removeAllViews()
        if (list.isEmpty()) {
            val tv = TextView(this)
            tv.text = getString(R.string.no_devices) + "\n" + getString(R.string.no_devices_desc)
            tv.setTextColor(getColor(R.color.text_muted))
            tv.textSize = 13f
            val pad = dp(10)
            tv.setPadding(0, pad, 0, pad)
            deviceList.addView(tv)
            return
        }

        for (d in list) {
            val row = inflater.inflate(R.layout.item_device, deviceList, false)
            val radio = row.findViewById<ImageView>(R.id.radioIcon)
            val name = row.findViewById<TextView>(R.id.deviceName)
            val desc = row.findViewById<TextView>(R.id.deviceDesc)
            val selected = target != null && d.id == target.id && d.type == target.type
            radio.setImageResource(if (selected) R.drawable.ic_radio_on else R.drawable.ic_radio_off)
            name.text = AudioDevices.label(d)
            desc.text = AudioDevices.description(d)
            row.setOnClickListener { onDeviceSelected(d) }
            row.isActivated = selected
            deviceList.addView(row)
        }
    }

    private fun onDeviceSelected(d: AudioDeviceInfo) {
        val savedType = Prefs.savedType(this)
        val savedAddr = Prefs.savedAddr(this).trim()
        val addr = (d.address ?: "").trim()
        if (savedType == d.type && savedAddr == addr) return
        Prefs.saveTarget(this, d)
        Logger.log("Выбран микрофон: ${AudioDevices.label(d)} (${AudioDevices.description(d)})")
        refreshDevices()
        if (MicRouteService.isRunning) {
            try {
                startForegroundService(
                    Intent(this, MicRouteService::class.java).setAction(MicRouteService.ACTION_TARGET_CHANGED)
                )
            } catch (e: Exception) {
                Logger.log("Не удалось сообщить службе о смене цели: ${e.message}")
            }
        }
    }

    private fun updateStatusUi() {
        val running = MicRouteService.isRunning
        statusDot.setBackgroundResource(if (running) R.drawable.dot_on else R.drawable.dot_off)
        statusText.setText(if (running) R.string.status_on else R.string.status_off)
        toggleBtn.setText(if (running) R.string.btn_disable else R.string.btn_enable)
        toggleBtn.setBackgroundResource(if (running) R.drawable.bg_btn_danger else R.drawable.bg_btn_primary)
        toggleBtn.setTextColor(getColor(R.color.white))
        if (running) {
            val t = MicRouteService.engineText
            statusSub.text = if (t.isEmpty()) getString(R.string.status_waiting_sub) else t
        } else {
            statusSub.setText(R.string.status_off_sub)
        }
    }

    private fun startTest() {
        val target = AudioDevices.resolve(am, this)
        if (target == null) {
            Logger.log("Проверка: микрофон не найден")
            return
        }
        testing = false
        val run = ++testRun
        testing = true
        lastReportedRoute = ""
        testBtn.setText(R.string.test_stop)
        setLevel(0)
        routedText.setText(R.string.routed_none)
        Logger.log("Проверка: 5 с, цель — ${AudioDevices.label(target)}")
        val t = Thread { runTest(target, run) }
        t.isDaemon = true
        t.start()
    }

    private fun stopTest() {
        if (!testing) return
        testing = false
        testRun++
        testBtn.setText(R.string.test_start)
        setLevel(0)
        Logger.log("Проверка остановлена")
    }

    private fun createRecord(src: Int): AudioRecord? {
        val rate = 16000
        val ch = AudioFormat.CHANNEL_IN_MONO
        val enc = AudioFormat.ENCODING_PCM_16BIT
        try {
            val minBuf = AudioRecord.getMinBufferSize(rate, ch, enc)
            if (minBuf <= 0) {
                Logger.log("Проверка: getMinBufferSize -> $minBuf")
                return null
            }
            val r = AudioRecord(src, rate, ch, enc, Math.max(minBuf * 2, 4096))
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                Logger.log("Проверка: AudioRecord не инициализирован (${sourceName(src)})")
                return null
            }
            return r
        } catch (e: Exception) {
            Logger.log("Проверка: AudioRecord не создан (${sourceName(src)}): ${e.message}")
            return null
        }
    }

    private fun runTest(target: AudioDeviceInfo, run: Int) {
        var rec: AudioRecord? = null
        var listener: AudioRouting.OnRoutingChangedListener? = null
        try {
            for (src in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
                val r = createRecord(src)
                if (r != null) {
                    val ok = try {
                        r.setPreferredDevice(target)
                    } catch (e: Exception) {
                        Logger.log("Проверка: setPreferredDevice — ${e.message}")
                        false
                    }
                    Logger.log("Проверка: источник ${sourceName(src)}, setPreferredDevice -> $ok")
                    rec = r
                    break
                }
            }
            val r = rec
            if (r == null) {
                Logger.log("Проверка: не удалось создать AudioRecord (нет разрешения или микрофон занят)")
                return
            }
            CaptureSessions.add(r.audioSessionId)
            val l = AudioRouting.OnRoutingChangedListener { router -> reportRoute(router.routedDevice) }
            listener = l
            r.addOnRoutingChangedListener(l, mainHandler)
            try {
                r.startRecording()
            } catch (e: Exception) {
                Logger.log("Проверка: startRecording — ${e.message}")
                return
            }
            CaptureSessions.add(r.audioSessionId)
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Logger.log("Проверка: запись не запустилась")
                return
            }
            reportRoute(r.routedDevice)

            val buf = ShortArray(1024)
            val t0 = SystemClock.elapsedRealtime()
            var lastPct = 0
            while (testing && testRun == run) {
                val n = try {
                    r.read(buf, 0, buf.size)
                } catch (e: Exception) {
                    Logger.log("Проверка: ошибка чтения — ${e.message}")
                    -1
                }
                if (n > 0) {
                    var sum = 0.0
                    for (i in 0 until n) {
                        val v = buf[i].toDouble()
                        sum += v * v
                    }
                    val rms = Math.sqrt(sum / n)
                    val db = 20.0 * Math.log10(rms / 32768.0 + 1e-9)
                    lastPct = ((db + 70.0) / 55.0 * 100.0).toInt().coerceIn(0, 100)
                    Logger.onLevel?.invoke(lastPct)
                } else if (n < 0) {
                    break
                }
                if (SystemClock.elapsedRealtime() - t0 >= TEST_MS) break
            }
            if (testing && testRun == run) {
                Logger.log("Проверка завершена, последний уровень: $lastPct%")
            }
            try {
                r.stop()
            } catch (_: Exception) {
            }
        } catch (e: Exception) {
            Logger.log("Проверка: ошибка — ${e.message}")
        } finally {
            if (rec != null) {
                listener?.let {
                    try {
                        rec?.removeOnRoutingChangedListener(it)
                    } catch (_: Exception) {
                    }
                }
                try {
                    rec?.release()
                } catch (_: Exception) {
                }
            }
            if (testRun == run) {
                testing = false
                mainHandler.post {
                    if (testRun == run) {
                        testBtn.setText(R.string.test_start)
                    }
                }
            }
        }
    }

    private fun reportRoute(dev: AudioDeviceInfo?) {
        val label = dev?.let { AudioDevices.label(it) } ?: "неизвестно"
        Logger.onRouted?.invoke(label)
        if (label != lastReportedRoute) {
            lastReportedRoute = label
            Logger.log("Проверка: фактический маршрут — $label")
        }
    }

    private fun showRouted(v: String) {
        if (v.isEmpty() || v == "—") {
            routedText.setText(R.string.routed_none)
        } else {
            routedText.text = getString(R.string.routed_fmt, v)
        }
    }

    private fun setLevel(pct: Int) {
        val p = pct.coerceIn(0, 100)
        levelBar.progress = p
        levelText.text = "$p%"
    }

    private fun appendLog(line: String) {
        if (logView.text.isNotEmpty()) logView.append("\n")
        logView.append(line)
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun populateLog() {
        val lines = Logger.snapshot()
        logView.text = lines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

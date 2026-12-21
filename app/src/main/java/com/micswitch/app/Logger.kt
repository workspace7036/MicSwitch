package com.micswitch.app

import android.media.AudioDeviceInfo
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

object Logger {
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lines = ArrayDeque<String>()

    @Volatile var onLog: ((String) -> Unit)? = null
    @Volatile var onLevel: ((Int) -> Unit)? = null
    @Volatile var onStatus: ((Boolean) -> Unit)? = null
    @Volatile var onEngine: ((String) -> Unit)? = null
    @Volatile var onRouted: ((String) -> Unit)? = null

    fun log(m: String) {
        val line = "${fmt.format(Date())}  $m"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > 300) lines.removeFirst()
        }
        onLog?.invoke(line)
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() {
        synchronized(lines) { lines.clear() }
    }
}

fun typeName(t: Int): String = when (t) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "микрофон телефона"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "проводная гарнитура"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "проводные наушники"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-гарнитура"
    AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-устройство"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth-гарнитура"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth (A2DP)"
    AudioDeviceInfo.TYPE_TELEPHONY -> "телефония"
    AudioDeviceInfo.TYPE_FM_TUNER -> "FM-тюнер"
    else -> "устройство (тип $t)"
}

fun sourceName(s: Int): String = when (s) {
    1 -> "MIC"
    2 -> "VOICE_UPLINK"
    3 -> "VOICE_DOWNLINK"
    4 -> "VOICE_CALL"
    5 -> "CAMCORDER"
    6 -> "VOICE_RECOGNITION"
    7 -> "VOICE_COMMUNICATION"
    9 -> "UNPROCESSED"
    10 -> "VOICE_PERFORMANCE"
    else -> "источник $s"
}

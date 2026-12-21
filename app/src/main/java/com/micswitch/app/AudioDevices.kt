package com.micswitch.app

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import java.util.Collections

object Prefs {
    private const val FILE = "micswitch"
    private const val KEY_TYPE = "target_type"
    private const val KEY_ADDR = "target_addr"
    private const val KEY_NAME = "target_name"
    private const val KEY_NOTIF_ASKED = "notif_asked"

    fun saveTarget(ctx: Context, d: AudioDeviceInfo) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(KEY_TYPE, d.type)
            .putString(KEY_ADDR, d.address ?: "")
            .putString(KEY_NAME, d.productName?.toString() ?: "")
            .apply()
    }

    fun savedType(ctx: Context): Int =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getInt(KEY_TYPE, AudioDeviceInfo.TYPE_BUILTIN_MIC)

    fun savedAddr(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_ADDR, "") ?: ""

    fun savedName(ctx: Context): String =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_NAME, "") ?: ""

    fun wasNotifAsked(ctx: Context): Boolean =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOTIF_ASKED, false)

    fun markNotifAsked(ctx: Context) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_NOTIF_ASKED, true)
            .apply()
    }
}

/**
 * Audio session ids created by this app (the 5 second in-app mic test).
 * The background routing service must not treat our own test capture as "another app recording".
 */
object CaptureSessions {
    private val ids: MutableSet<Int> = Collections.synchronizedSet(mutableSetOf())

    fun add(id: Int) {
        if (id > 0) ids.add(id)
    }

    fun contains(id: Int): Boolean = ids.contains(id)
}

object AudioDevices {

    fun inputs(am: AudioManager): List<AudioDeviceInfo> = try {
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter { it.isSource }
    } catch (e: Exception) {
        emptyList()
    }

    fun resolve(am: AudioManager, ctx: Context): AudioDeviceInfo? =
        resolve(am, Prefs.savedType(ctx), Prefs.savedAddr(ctx), Prefs.savedName(ctx))

    fun resolve(am: AudioManager, type: Int, addr: String, name: String): AudioDeviceInfo? {
        val list = inputs(am)
        if (list.isEmpty()) return null
        val a = addr.trim()
        val n = name.trim()
        if (a.isNotEmpty()) {
            list.firstOrNull { it.type == type && (it.address ?: "").trim() == a }?.let { return it }
        }
        if (n.isNotEmpty()) {
            list.firstOrNull { it.type == type && (it.productName?.toString() ?: "").trim() == n }?.let { return it }
        }
        list.firstOrNull { it.type == type }?.let { return it }
        list.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.let { return it }
        return list.firstOrNull()
    }

    /**
     * Android only lets an app select a sink (output) as the communication device;
     * the platform then picks the matching source (microphone) automatically.
     * So to force the built-in mic we select the built-in speaker, to force a USB/wired/BT
     * headset mic we select the matching headset output.
     */
    fun findCommSink(am: AudioManager, target: AudioDeviceInfo): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val comm: List<AudioDeviceInfo> = try {
            am.availableCommunicationDevices
        } catch (e: Exception) {
            emptyList()
        }
        val wanted: List<Int> = when (target.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> listOf(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            )
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> listOf(AudioDeviceInfo.TYPE_USB_HEADSET)
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET
            )
            else -> emptyList()
        }
        for (t in wanted) {
            comm.firstOrNull { it.type == t }?.let { return it }
        }
        return null
    }

    fun label(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Микрофон телефона"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Проводная гарнитура"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-гарнитура"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth-гарнитура"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-устройство"
        AudioDeviceInfo.TYPE_TELEPHONY -> "Телефония"
        else -> typeName(d.type).replaceFirstChar { it.uppercase() }
    }

    fun description(d: AudioDeviceInfo): String {
        val prod = d.productName?.toString()?.trim().orEmpty()
        val parts = mutableListOf<String>()
        if (prod.isNotEmpty()) parts.add(prod)
        parts.add("тип ${d.type}")
        parts.add("id ${d.id}")
        return parts.joinToString(" · ")
    }
}

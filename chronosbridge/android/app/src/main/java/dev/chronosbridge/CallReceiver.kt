package dev.chronosbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import android.util.Log
import dev.chronosbridge.protocol.ChronosPackets

/**
 * Входящие звонки: PHONE_STATE. Номер приходит только при разрешениях READ_PHONE_STATE и READ_CALL_LOG
 * (Android 9+), а на части прошивок отдельным вторым событием, поэтому повторное RINGING с номером тоже шлём.
 */
class CallReceiver : BroadcastReceiver() {

    companion object {
        private var lastNumber: String? = null
        private var ringing = false
    }

    /** Имя контакта по номеру (нужно разрешение READ_CONTACTS); null, если номера нет в контактах. */
    private fun contactName(ctx: Context, number: String): String? {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0)?.takeIf { n -> n.isNotBlank() } else null
            }
        } catch (t: Throwable) {
            Log.e("CallReceiver", "contact lookup failed", t)
            null
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        try {
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            @Suppress("DEPRECATION")
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            val ble = BridgeListenerService.ble
            when (state) {
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    val num = number?.takeIf { it.isNotBlank() }
                    val name = num?.let { contactName(context, it) }
                    // с именем: "Имя\nномер" (плата показывает имя крупно, номер под ним)
                    val text = when {
                        num == null -> "Неизвестный номер"
                        name != null -> "$name\n$num"
                        else -> num
                    }
                    if (!ringing || text != lastNumber) {
                        ringing = true
                        lastNumber = text
                        ble?.send(ChronosPackets.ringer(text, true))
                        BridgeListenerService.lastEvent = "звонок: $text"
                    }
                }
                TelephonyManager.EXTRA_STATE_OFFHOOK, TelephonyManager.EXTRA_STATE_IDLE -> {
                    if (ringing) {
                        ringing = false
                        ble?.send(ChronosPackets.ringer(lastNumber ?: "", false))
                        BridgeListenerService.lastEvent = "звонок завершён"
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e("CallReceiver", "error", t)
        }
    }
}

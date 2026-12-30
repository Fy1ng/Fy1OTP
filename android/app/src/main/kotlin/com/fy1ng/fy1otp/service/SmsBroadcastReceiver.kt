package com.fy1ng.fy1otp.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import com.fy1ng.fy1otp.Fy1OtpApp
import com.fy1ng.fy1otp.core.WakeLockHelper
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real-time incoming SMS broadcast receiver.
 * - Direct-Boot safe: exits cleanly before first user unlock.
 * - Never calls startForegroundService() (decoupled from Android 12+ background FGS restrictions & 5s timeout).
 * - Reassembles multi-part SMS PDUs by sender and extracts physical SIM slot defensively without READ_PHONE_STATE.
 */
class SmsBroadcastReceiver : BroadcastReceiver() {

    private data class ReassembledSms(
        val sender: String,
        val fullBody: String,
        val earliestTimestampMs: Long,
    )

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!Fy1OtpApp.isUserUnlocked(context)) return
        if (!Fy1OtpApp.hasReceiveSmsPermission(context)) return

        val container = Fy1OtpApp.containerOrNull(context) ?: return
        if (!container.relayEngine.isActiveGateOpen()) return

        val pdus = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Exception) {
            null
        }
        if (pdus.isNullOrEmpty()) return

        // Group multi-part SMS segments by originating address while preserving segment order.
        val grouped = LinkedHashMap<String, Pair<StringBuilder, Long>>()
        for (part in pdus) {
            if (part == null) continue
            val sender = (part.displayOriginatingAddress ?: part.originatingAddress).orEmpty().trim()
            val text = (part.displayMessageBody ?: part.messageBody).orEmpty()
            if (text.isEmpty()) continue
            val ts = part.timestampMillis
            val current = grouped[sender]
            if (current == null) {
                grouped[sender] = StringBuilder(text) to ts
            } else {
                current.first.append(text)
                val minTs = if (ts > 0L && (current.second <= 0L || ts < current.second)) ts else current.second
                grouped[sender] = current.first to minTs
            }
        }
        if (grouped.isEmpty()) return

        val simSlot = extractPhysicalSimSlot1Based(intent.extras)
        val messages = grouped.map { (sender, pair) ->
            ReassembledSms(
                sender = sender,
                fullBody = pair.first.toString(),
                earliestTimestampMs = pair.second,
            )
        }

        val pendingResult = goAsync()
        // Synchronously acquire per-message bounded partial wake locks on the broadcast callback thread
        // so Doze cannot re-suspend CPU before the coroutine schedules or during 1s/2.5s/6s HTTP retries.
        val messagesWithLeases = messages.map { sms ->
            sms to WakeLockHelper.acquireBounded(context, "Fy1OTP:SmsBroadcastRelay", 15_000L)
        }
        container.appScope.launch {
            try {
                // Submit onto engine's own appScope first so broadcast timeout never cancels
                // the engine's retry scheduling or WakeLease ownership.
                val deferreds = messagesWithLeases.map { (sms, lease) ->
                    container.relayEngine.submitIncomingSms(
                        sender = sms.sender,
                        body = sms.fullBody,
                        simSlot = simSlot,
                        wakeLease = lease,
                    )
                }
                withTimeoutOrNull(5_500L) {
                    for (d in deferreds) {
                        d.await()
                    }
                }
            } finally {
                try {
                    pendingResult.finish()
                } catch (_: Exception) {
                }
            }
        }
    }

    companion object {
        private val slotIndexKeys = listOf(
            "android.telephony.extra.SLOT_INDEX",
            "slot",
            "phone",
            "simId",
            "slot_id",
        )

        /**
         * Parses 0-based physical slot extras into 1-based SIM slot (1 or 2), or 0 when unknown.
         * Deliberately ignores subscription DB IDs (`subscription` / `sub_id`) which can exceed 0..1.
         */
        fun extractPhysicalSimSlot1Based(extras: Bundle?): Int {
            if (extras == null) return 0
            for (key in slotIndexKeys) {
                if (!extras.containsKey(key)) continue
                val intVal = extras.getInt(key, -99)
                val resolved = if (intVal != -99) {
                    intVal
                } else {
                    val longVal = extras.getLong(key, -99L)
                    if (longVal != -99L) {
                        longVal.toInt()
                    } else {
                        extras.getString(key)?.toIntOrNull() ?: -1
                    }
                }
                if (resolved == 0 || resolved == 1) {
                    return resolved + 1
                }
            }
            return 0
        }
    }
}

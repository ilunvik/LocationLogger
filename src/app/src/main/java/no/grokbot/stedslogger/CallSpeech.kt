package no.grokbot.stedslogger

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.telecom.TelecomManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Read-aloud must not talk over an active call (1.52).
 *
 * RINGING alone is not an active call: the existing "Anrop fra …" announcement
 * still plays while the phone is ringing. OFFHOOK, [AudioManager.MODE_IN_CALL]
 * and [AudioManager.MODE_IN_COMMUNICATION] (VoIP such as Messenger/WhatsApp)
 * do suppress speech, including a second incoming call (call waiting).
 * Popups are unchanged.
 */
object CallSpeech {
    const val KEY_SILENCE_IN_CALL = "comm_tts_silence_in_call"

    fun enabled(ctx: Context) = LogStore.prefs(ctx).getBoolean(KEY_SILENCE_IN_CALL, true)

    /**
     * Pure decision used by tests: true when speech should stay silent.
     * [telecomInCall] is also true while ringing, so it only counts when this
     * is not merely a ring.
     */
    fun shouldSilence(
        settingOn: Boolean,
        audioMode: Int,
        telecomInCall: Boolean,
        anyOffhook: Boolean,
        anyRinging: Boolean,
    ): Boolean {
        if (!settingOn) return false
        return inActiveCall(audioMode, telecomInCall, anyOffhook, anyRinging)
    }

    fun inActiveCall(
        audioMode: Int,
        telecomInCall: Boolean,
        anyOffhook: Boolean,
        anyRinging: Boolean,
    ): Boolean {
        if (audioMode == AudioManager.MODE_IN_CALL || audioMode == AudioManager.MODE_IN_COMMUNICATION) return true
        if (anyOffhook) return true
        if (telecomInCall && !anyRinging && audioMode != AudioManager.MODE_RINGTONE) return true
        return false
    }

    fun shouldSilenceTts(ctx: Context): Boolean {
        if (!enabled(ctx)) return false
        val s = snapshot(ctx)
        return inActiveCall(s.audioMode, s.telecomInCall, s.anyOffhook, s.anyRinging)
    }

    data class Snapshot(
        val audioMode: Int,
        val telecomInCall: Boolean,
        val anyOffhook: Boolean,
        val anyRinging: Boolean,
    )

    fun snapshot(ctx: Context): Snapshot {
        val audioMode = try {
            (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode
        } catch (_: Exception) {
            AudioManager.MODE_NORMAL
        }
        var anyOffhook = false
        var anyRinging = audioMode == AudioManager.MODE_RINGTONE
        try {
            val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            if (tm != null) {
                for (state in cellularStates(ctx, tm)) {
                    if (state == TelephonyManager.CALL_STATE_OFFHOOK) anyOffhook = true
                    if (state == TelephonyManager.CALL_STATE_RINGING) anyRinging = true
                }
            }
        } catch (_: Exception) { }
        val telecomInCall = try {
            ctx.getSystemService(TelecomManager::class.java)?.isInCall == true
        } catch (_: Exception) {
            false
        }
        return Snapshot(audioMode, telecomInCall, anyOffhook, anyRinging)
    }

    /** Cellular call state per active SIM; OFFHOOK on any line wins. */
    fun cellularStates(ctx: Context, tm: TelephonyManager): List<Int> {
        if (Build.VERSION.SDK_INT >= 31) {
            val ids = try {
                ctx.getSystemService(SubscriptionManager::class.java)
                    ?.activeSubscriptionInfoList
                    ?.map { it.subscriptionId }
                    ?.filter { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            } catch (_: Exception) { null }
            if (!ids.isNullOrEmpty()) {
                return ids.map { id ->
                    try {
                        tm.createForSubscriptionId(id).getCallStateForSubscription()
                    } catch (_: Exception) {
                        TelephonyManager.CALL_STATE_IDLE
                    }
                }
            }
            return listOf(
                try {
                    tm.getCallStateForSubscription()
                } catch (_: Exception) {
                    @Suppress("DEPRECATION")
                    tm.callState
                },
            )
        }
        @Suppress("DEPRECATION")
        return listOf(tm.callState)
    }

    private val watching = AtomicBoolean(false)
    private var modeListener: AudioManager.OnModeChangedListener? = null
    private var telephonyCallback: TelephonyCallback? = null

    /**
     * Stop ongoing TTS when a cellular or VoIP call becomes active.
     * Safe to call often; registers once. API 31+ (Fold6 is well above).
     */
    fun watch(ctx: Context) {
        if (Build.VERSION.SDK_INT < 31) return
        if (!watching.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val listener = AudioManager.OnModeChangedListener { _ -> Announcer.stopIfInCall(app) }
            modeListener = listener
            am.addOnModeChangedListener(app.mainExecutor, listener)
        } catch (e: Exception) {
            EventLog.error(app, "Lytting etter samtalemodus feilet", e)
        }
        try {
            val tm = app.getSystemService(TelephonyManager::class.java) ?: return
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    if (state == TelephonyManager.CALL_STATE_OFFHOOK) Announcer.stopIfInCall(app)
                }
            }
            telephonyCallback = cb
            tm.registerTelephonyCallback(app.mainExecutor, cb)
        } catch (e: Exception) {
            EventLog.error(app, "Lytting etter samtalestatus feilet", e)
        }
    }
}

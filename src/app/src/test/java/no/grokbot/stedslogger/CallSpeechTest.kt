package no.grokbot.stedslogger

import android.media.AudioManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision table only (no device, no numbers). RINGING must still allow the
 * incoming-caller announcement; OFFHOOK and VoIP audio modes must not.
 */
class CallSpeechTest {

    private fun silence(
        audioMode: Int = AudioManager.MODE_NORMAL,
        telecomInCall: Boolean = false,
        anyOffhook: Boolean = false,
        anyRinging: Boolean = false,
        settingOn: Boolean = true,
    ) = CallSpeech.shouldSilence(settingOn, audioMode, telecomInCall, anyOffhook, anyRinging)

    @Test fun idleDoesNotSilence() {
        assertFalse(silence())
    }

    @Test fun ringingAllowsIncomingAnnouncement() {
        assertFalse(silence(audioMode = AudioManager.MODE_RINGTONE, telecomInCall = true, anyRinging = true))
        assertFalse(silence(telecomInCall = true, anyRinging = true))
        assertFalse(silence(anyRinging = true))
    }

    @Test fun offhookSilences() {
        assertTrue(silence(anyOffhook = true))
        assertTrue(silence(audioMode = AudioManager.MODE_IN_CALL, anyOffhook = true, telecomInCall = true))
    }

    @Test fun voipAudioModeSilences() {
        assertTrue(silence(audioMode = AudioManager.MODE_IN_COMMUNICATION))
        assertTrue(silence(audioMode = AudioManager.MODE_IN_CALL))
    }

    @Test fun callWaitingWhileOffhookIsSilenced() {
        // Second caller rings while the first call is already answered
        assertTrue(silence(audioMode = AudioManager.MODE_IN_CALL, telecomInCall = true, anyOffhook = true, anyRinging = true))
        assertTrue(silence(anyOffhook = true, anyRinging = true, telecomInCall = true))
    }

    @Test fun telecomInCallWithoutRingIsTreatedAsActive() {
        // Self-managed VoIP via Telecom can report isInCall without a cellular state
        assertTrue(silence(telecomInCall = true))
    }

    @Test fun telecomInCallDuringRingtoneAloneIsNotActive() {
        assertFalse(silence(audioMode = AudioManager.MODE_RINGTONE, telecomInCall = true))
    }

    @Test fun settingOffNeverSilences() {
        assertFalse(silence(settingOn = false, anyOffhook = true))
        assertFalse(silence(settingOn = false, audioMode = AudioManager.MODE_IN_COMMUNICATION, telecomInCall = true))
        assertFalse(silence(settingOn = false, audioMode = AudioManager.MODE_IN_CALL, anyOffhook = true, anyRinging = true))
    }

    @Test fun otherAudioModesDoNotSilence() {
        assertFalse(silence(audioMode = AudioManager.MODE_NORMAL))
        assertFalse(silence(audioMode = AudioManager.MODE_RINGTONE))
        assertFalse(silence(audioMode = AudioManager.MODE_NORMAL, anyRinging = true))
    }
}

package org.survos.stonecam

import android.media.AudioManager
import android.media.MediaActionSound
import android.media.ToneGenerator

/**
 * Every cue the photographer needs when the screen can't be seen (phone upside down on a
 * monopod). Tones play on the ALARM stream at a level set in the app, because the volume
 * keys are the remote shutter and can't be used to turn the beeps up.
 */
class Sounds(volumePercent: Int) {
    private var tone = ToneGenerator(AudioManager.STREAM_ALARM, volumePercent.coerceIn(0, 100))
    private val shutter = MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }

    fun setVolume(percent: Int) {
        runCatching { tone.release() }
        tone = ToneGenerator(AudioManager.STREAM_ALARM, percent.coerceIn(0, 100))
    }

    private fun play(t: Int, ms: Int) = runCatching { tone.startTone(t, ms) }

    /** Parking-sensor tick while the phone settles on a stone. */
    fun tick() = play(ToneGenerator.TONE_PROP_BEEP, 40)

    /** Auto capture fired: shutter click + one clear high beep. */
    fun autoShot() { shutter.play(MediaActionSound.SHUTTER_CLICK); play(ToneGenerator.TONE_CDMA_HIGH_L, 180) }

    /** Remote or on-screen shutter: shutter click + a short two-note ack, so the source is audible. */
    fun manualShot() { shutter.play(MediaActionSound.SHUTTER_CLICK); play(ToneGenerator.TONE_PROP_ACK, 160) }

    /** The photo is safely on disk. */
    fun saved() = play(ToneGenerator.TONE_CDMA_PIP, 120)

    /** Capture refused or failed: reshoot. */
    fun failed() = play(ToneGenerator.TONE_CDMA_LOW_L, 500)

    /** GPS lost or stale: occasional low double tone. */
    fun gpsLost() = play(ToneGenerator.TONE_CDMA_ALERT_INCALL_LITE, 300)

    fun release() { runCatching { tone.release() }; runCatching { shutter.release() } }
}

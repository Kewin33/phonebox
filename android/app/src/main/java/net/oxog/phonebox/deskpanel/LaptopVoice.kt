package net.oxog.phonebox.deskpanel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * "Hey Claude" → laptop: instead of opening the phone's assistant, the wake word (or the Hey Claude widget) hands over
 * here when a laptop address is set on the Phone bridge screen. A soft ping says the phone listens; one request is
 * heard with the phone's speech recognizer, sent as plain text to that address (claude-voice's phone_bridge.py, over
 * Tailscale or the home network), and what was said plus the reply show in a box at the bottom of the panel.
 * After a reply it pings and listens once more for a follow-up question; silence ends the conversation.
 * Tap the box to close it (and stop listening).
 *
 * [onDone] runs when the conversation is over (the wake word takes the microphone back). Nothing is stored but the address.
 */
class LaptopVoice(private val activity: Activity, private val onDone: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var busy = false          // a conversation is running (listening or waiting for the laptop)
    private var box: TextView? = null
    private var shown = ""            // the last exchange, kept on screen while listening for a follow-up
    private val hide = Runnable { box?.let { (it.parent as? ViewGroup)?.removeView(it) }; box = null; shown = "" }

    /** Takes over after the wake word; false when no laptop address is set (the assistant opens as before). */
    fun takeOver(): Boolean {
        if (busy) return true
        if (address(activity).isBlank() || !SpeechRecognizer.isRecognitionAvailable(activity)) return false
        busy = true
        shown = ""
        listen(followUp = false)
        return true
    }

    private fun listen(followUp: Boolean) {
        show(prefix() + "🎙")
        ping()
        // start after the ping, so the recognizer does not hear it
        main.postDelayed({ if (busy) startRecognizer(followUp) }, 250)
    }

    private fun startRecognizer(followUp: Boolean) {
        val r = SpeechRecognizer.createSpeechRecognizer(activity)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(partial: Bundle?) = first(partial).let { if (it.isNotBlank()) show(prefix() + "🎙 " + it) }
            override fun onResults(results: Bundle?) { release(); first(results).let { if (it.isBlank()) end(followUp) else send(it) } }
            override fun onError(error: Int) {
                release()
                val silence = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                if (!silence) shown = prefix() + "Speech error $error"
                end(followUp || !silence)
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName))
    }

    private fun send(said: String) {
        show("„$said“\n\n…")
        val url = address(activity)
        Thread {
            val reply = try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 5_000
                c.readTimeout = 300_000   // Claude may work on the phone for a while
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                c.outputStream.use { it.write(said.toByteArray()) }
                val stream = if (c.responseCode < 400) c.inputStream else c.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
                runCatching { JSONObject(body).getString("reply") }.getOrDefault("HTTP ${c.responseCode}")
            } catch (e: Exception) {
                "Laptop not reachable (${e.javaClass.simpleName})"
            }
            main.post {
                if (!busy) return@post
                shown = "„$said“\n\n$reply"
                show(shown)
                // the laptop switches the phone back to the panel; listen for a follow-up once it is in front again
                main.postDelayed({ if (busy) { if (activity.hasWindowFocus()) listen(followUp = true) else end(true) } }, 900)
            }
        }.start()
    }

    /** The conversation is over; [keep] leaves the last exchange on screen for a while. */
    private fun end(keep: Boolean) {
        busy = false
        if (keep && shown.isNotBlank()) { show(shown); main.postDelayed(hide, SHOW_MS) } else hide.run()
        onDone()
    }

    private fun release() { recognizer?.destroy(); recognizer = null }

    /** Panel paused (screen off, another app): stop listening; a request already sent still shows its reply later. */
    fun cancel() { if (recognizer != null) { release(); end(true) } }

    private fun prefix() = if (shown.isBlank()) "" else "$shown\n\n"

    private fun show(text: String) {
        main.removeCallbacks(hide)
        val view = box ?: TextView(activity).apply {
            textSize = 17f
            setTextColor(0xFFFFFFFF.toInt())
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(0xE0202020.toInt()); cornerRadius = pad.toFloat() }
            setOnClickListener { if (recognizer != null) { release(); busy = false; onDone() }; hide.run() }
            (activity.findViewById<ViewGroup>(android.R.id.content)).addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(pad, pad, pad, pad * 2) })
            box = this
        }
        view.text = text
    }

    private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""

    companion object {
        private const val SHOW_MS = 60_000L
        private const val RATE = 22050

        /** A soft "ping": a quiet 1 kHz sine with a short attack and a smooth decay, ~0.25 s. */
        private val PING: ShortArray by lazy {
            val n = RATE / 4
            ShortArray(n) { i ->
                val t = i.toDouble() / RATE
                val env = Math.min(1.0, t / 0.008) * Math.exp(-t * 14)
                (Math.sin(2 * Math.PI * 1046.5 * t) * env * 0.22 * Short.MAX_VALUE).toInt().toShort()
            }
        }

        private fun ping() = runCatching {
            if (android.os.Build.VERSION.SDK_INT < 23) return@runCatching // AudioTrack.Builder; no ping on Android 5
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(PING.size * 2).build()
            track.write(PING, 0, PING.size)
            track.play()
            Handler(Looper.getMainLooper()).postDelayed({ track.release() }, 600)
        }

        private fun prefs(context: Context) = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE)
        fun address(context: Context): String = prefs(context).getString("laptop", "") ?: ""
        fun setAddress(context: Context, url: String) { prefs(context).edit().putString("laptop", url.trim()).apply() }
    }
}

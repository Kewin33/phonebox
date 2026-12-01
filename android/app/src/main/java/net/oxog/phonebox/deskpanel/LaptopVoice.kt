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
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * "Hey Claude" → laptop: instead of opening the phone's assistant, the wake word (or the Hey Claude key) hands over
 * here when a laptop address is set on the Phone bridge screen. A soft ping says the phone listens; one request is
 * heard with the phone's speech recognizer, sent as plain text to that address (claude-voice's phone_bridge.py, over
 * Tailscale or the home network), and what was said plus the reply show in a box at the bottom of the panel while
 * the reply is read aloud. Then it pings and listens once more for a follow-up question; silence ends the conversation.
 * Tap the box to close it (stops listening and speaking).
 *
 * While Claude works in other apps this app is in the background and the system may cut its connection; the request
 * carries an id, so it is simply asked again once the panel is back in front and the laptop answers from its result.
 *
 * [onDone] runs when the conversation is over (the wake word takes the microphone back). Nothing is stored but the address.
 */
class LaptopVoice(private val activity: Activity, private val onDone: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var busy = false // a conversation is running (listening, waiting for the laptop or speaking)
    private var box: TextView? = null
    private var shown = ""            // the last exchange, kept on screen while listening for a follow-up
    private val hide = Runnable { box?.let { (it.parent as? ViewGroup)?.removeView(it) }; box = null; shown = "" }
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile private var waiting = false // the laptop works on a request: a tap on the box stops it there

    /** Takes over after the wake word; false when no laptop address is set (the assistant opens as before). */
    fun takeOver(): Boolean {
        if (busy) return true
        if (address(activity).isBlank() || !SpeechRecognizer.isRecognitionAvailable(activity)) return false
        if (tts == null) tts = TextToSpeech(activity.applicationContext) { ttsReady = it == TextToSpeech.SUCCESS; if (ttsReady) pickVoice() }
        busy = true
        shown = ""
        listen(followUp = false)
        return true
    }

    private fun listen(followUp: Boolean) {
        show(prefix() + "🎙")
        ping()
        // start after the ping, so the recognizer does not hear it
        main.postDelayed({ if (busy) startRecognizer(followUp) }, 400)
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
            override fun onEndOfSpeech() { ping() }   // a soft ping: what you said is heard
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName))
    }

    private fun send(said: String) {
        waiting = true
        show("„$said“\n\n…  (tippen zum Stoppen)")
        val url = address(activity) + "?id=" + UUID.randomUUID()
        Thread {
            var reply = ""
            for (attempt in 1..5) {
                if (!busy) return@Thread
                try {
                    reply = post(url, said)
                    break
                } catch (e: IOException) {
                    reply = "Laptop not reachable (${e.javaClass.simpleName})"
                    // in the background the connection is cut: ask again (same id) once the panel is in front
                    Thread.sleep(1_000)
                    var waited = 0
                    while (busy && !activity.hasWindowFocus() && waited < 300) { Thread.sleep(1_000); waited++ }
                }
            }
            main.post {
                waiting = false
                if (!busy) return@post
                shown = "„$said“\n\n$reply"
                show(shown)
                speak(reply) { if (busy) { if (activity.hasWindowFocus()) listen(followUp = true) else end(true) } }
            }
        }.start()
    }

    private fun post(url: String, said: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 600_000   // Claude may work on the phone for a while
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
        c.outputStream.use { it.write(said.toByteArray()) }
        val stream = if (c.responseCode < 400) c.inputStream else c.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return runCatching { JSONObject(body).getString("reply") }.getOrDefault("HTTP ${c.responseCode}")
    }

    /**
     * The most natural voice for the phone's language: the engine's highest quality (Google's network voices sound far more
     * natural than the offline ones; without a connection the engine falls back by itself).
     */
    private fun pickVoice() = runCatching {
        val t = tts ?: return@runCatching
        val voices = germanVoices(t)
        val chosen = voices.firstOrNull { it.name == voiceName(activity) }   // the one picked with the Stimme button
            ?: voices.maxWithOrNull(compareBy({ FEMALE.containsMatchIn(it.name) }, { it.quality }, { it.isNetworkConnectionRequired }, { !it.name.contains("-local") }))
        chosen?.let { t.voice = it }
    }

    /** Reads [text] aloud, then runs [then] (also when there is no text-to-speech). */
    private fun speak(text: String, then: () -> Unit) {
        val t = tts
        if (t == null || !ttsReady) { then(); return }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { main.post(then) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { main.post(then) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { main.post(then) }
        })
        if (t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply") != TextToSpeech.SUCCESS) then()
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

    fun shutdown() { tts?.shutdown(); tts = null }

    private fun prefix() = if (shown.isBlank()) "" else "$shown\n\n"

    private fun show(text: String) {
        main.removeCallbacks(hide)
        val view = box ?: TextView(activity).apply {
            textSize = 17f
            setTextColor(0xFFFFFFFF.toInt())
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(0xE0202020.toInt()); cornerRadius = pad.toFloat() }
            setOnClickListener {
                val wasBusy = busy
                if (waiting) { waiting = false; stopOnLaptop() }
                busy = false
                release()
                tts?.stop()
                hide.run()
                if (wasBusy) onDone()
            }
            (activity.findViewById<ViewGroup>(android.R.id.content)).addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(pad, pad, pad, pad * 2) })
            box = this
        }
        view.text = text
    }

    /** Tells the laptop's phone bridge to stop the answer that runs now (POST …/stop next to …/ask). */
    private fun stopOnLaptop() {
        val url = address(activity).replace(Regex("/ask$"), "/stop")
        Thread {
            runCatching {
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 5_000
                c.readTimeout = 5_000
                c.requestMethod = "POST"
                c.doOutput = true
                c.outputStream.close()
                c.responseCode
                c.disconnect()
            }
        }.start()
    }

    private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""

    companion object {
        private const val SHOW_MS = 60_000L
        private const val RATE = 22050
        /** Google's German voices are named by letter (de-de-x-dea-network); a, c, e and f are the female ones. */
        private val FEMALE = Regex("-d[acef]-")

        /** A soft "ping": a 1 kHz sine with a short attack and a smooth decay, ~0.3 s. */
        private val PING: ShortArray by lazy {
            val n = RATE * 3 / 10
            ShortArray(n) { i ->
                val t = i.toDouble() / RATE
                val env = Math.min(1.0, t / 0.008) * Math.exp(-t * 12)
                (Math.sin(2 * Math.PI * 1046.5 * t) * env * 0.35 * Short.MAX_VALUE).toInt().toShort()
            }
        }

        // media volume (like the spoken reply): the system/notification volume is often muted or silenced by the recognizer
        private fun ping() = runCatching {
            if (android.os.Build.VERSION.SDK_INT < 23) return@runCatching // AudioTrack.Builder; no ping on Android 5
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(PING.size * 2).build()
            track.write(PING, 0, PING.size)
            track.play()
            Handler(Looper.getMainLooper()).postDelayed({ track.release() }, 800)
        }

        private fun prefs(context: Context) = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE)
        private const val VOICE_PREF = "voice"
        private fun germanVoices(t: TextToSpeech): List<Voice> =
            t.voices?.filter { it.locale.language == "de" && !it.features.contains("notInstalled") }?.sortedBy { it.name }.orEmpty()

        fun voiceName(context: Context): String = prefs(context).getString(VOICE_PREF, "") ?: ""
        fun voiceLabel(context: Context): String = "Stimme: " + voiceName(context).ifBlank { "Standard" } + " (tippen zum Wechseln)"

        /** Speaks a sample in the next German voice and keeps it; [show] gets the button text (called on the TTS thread). */
        fun tryNextVoice(context: Context, show: (String) -> Unit) {
            lateinit var engine: TextToSpeech
            engine = TextToSpeech(context.applicationContext) { status ->
                val voices = if (status == TextToSpeech.SUCCESS) germanVoices(engine) else emptyList()
                if (voices.isEmpty()) { show("Keine deutsche Stimme installiert"); engine.shutdown(); return@TextToSpeech }
                val saved = voiceName(context)
                val next = voices[(voices.indexOfFirst { it.name == saved } + 1) % voices.size]
                prefs(context).edit().putString(VOICE_PREF, next.name).apply()
                engine.voice = next
                show(voiceLabel(context))
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { engine.shutdown() }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) { engine.shutdown() }
                })
                engine.speak("Hallo, so klinge ich jetzt.", TextToSpeech.QUEUE_FLUSH, null, "sample")
            }
        }
        fun address(context: Context): String = prefs(context).getString("laptop", "") ?: ""
        fun setAddress(context: Context, url: String) { prefs(context).edit().putString("laptop", url.trim()).apply() }
    }
}

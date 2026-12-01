package net.oxog.phonebox.deskpanel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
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
 * "Hey Claude" → laptop: instead of opening the phone's assistant, the wake word hands over here when a laptop address
 * is set on the Phone bridge screen. One request is heard with the phone's speech recognizer, sent as plain text to
 * that address (claude-voice's phone_bridge.py, reached over Tailscale or the home network), and both what was said
 * and the reply are shown in a small box at the bottom of the panel. Tap the box to close it.
 *
 * [onDone] runs when the exchange is over (the wake word takes the microphone back). Nothing is stored but the address.
 */
class LaptopVoice(private val activity: Activity, private val onDone: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var box: TextView? = null
    private val hide = Runnable { box?.let { (it.parent as? ViewGroup)?.removeView(it) }; box = null }

    /** Takes over after the wake word; false when no laptop address is set (the assistant opens as before). */
    fun takeOver(): Boolean {
        val url = address(activity)
        if (url.isBlank() || !SpeechRecognizer.isRecognitionAvailable(activity)) return false
        show("…")
        val r = SpeechRecognizer.createSpeechRecognizer(activity)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = show("🎙")
            override fun onPartialResults(partial: Bundle?) = first(partial).let { if (it.isNotBlank()) show(it) }
            override fun onResults(results: Bundle?) { release(); first(results).let { if (it.isBlank()) finish("") else send(url, it) } }
            override fun onError(error: Int) { release(); finish(if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "" else "Speech error $error") }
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
        return true
    }

    private fun send(url: String, said: String) {
        show("$said\n\n…")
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
            main.post { finish("$said\n\n$reply") }
        }.start()
    }

    private fun finish(text: String) {
        if (text.isBlank()) hide.run() else { show(text); main.postDelayed(hide, SHOW_MS) }
        onDone()
    }

    private fun release() { recognizer?.destroy(); recognizer = null }

    /** Panel paused (screen off, another app): stop listening; a request already sent still shows its reply later. */
    fun cancel() { if (recognizer != null) { release(); hide.run(); onDone() } }

    private fun show(text: String) {
        main.removeCallbacks(hide)
        val view = box ?: TextView(activity).apply {
            textSize = 17f
            setTextColor(0xFFFFFFFF.toInt())
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply { setColor(0xE0202020.toInt()); cornerRadius = pad.toFloat() }
            setOnClickListener { hide.run() }
            (activity.findViewById<ViewGroup>(android.R.id.content)).addView(this, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(pad, pad, pad, pad * 2) })
            box = this
        }
        view.text = text
    }

    private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""

    companion object {
        private const val SHOW_MS = 60_000L
        private fun prefs(context: Context) = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE)
        fun address(context: Context): String = prefs(context).getString("laptop", "") ?: ""
        fun setAddress(context: Context, url: String) { prefs(context).edit().putString("laptop", url.trim()).apply() }
    }
}

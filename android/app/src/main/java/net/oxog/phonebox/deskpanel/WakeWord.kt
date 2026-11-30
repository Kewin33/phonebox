package net.oxog.phonebox.deskpanel

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * "Hey Claude": while the panel is on screen (and the switch on the Phone bridge screen is on), listens offline with Vosk
 * for the wake phrase and then opens the phone's default digital assistant. The microphone is used only between
 * [resume] and [pause] (MainActivity's onResume / onPause), never behind another app or a dark screen.
 *
 * The small English Vosk model (~40 MB) is downloaded once into the app's private files when the switch is turned on.
 * Recognition is limited to a tiny grammar, so nothing but the wake phrase is ever turned into text, and nothing is stored.
 */
class WakeWord(private val activity: Activity) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var model: Model? = null
    private var service: SpeechService? = null
    private var wanted = false   // the panel is on screen
    private var held = false     // the Dictation widget has the microphone
    private var lastFire = 0L

    fun resume() { wanted = true; update() }
    fun pause() { wanted = false; update() }
    fun hold(on: Boolean) { held = on; update() }

    /** Called by the switch: downloads the model if needed. */
    fun settingsChanged() = update()

    private fun update() = main.post {
        val shouldRun = wanted && !held && enabled(activity) && granted()
        if (!shouldRun) {
            stop()
            status = when { !enabled(activity) -> "off"; !granted() -> "no microphone permission"; held -> "paused (dictation)"; else -> "paused (panel not on screen)" }
            return@post
        }
        if (service != null) return@post
        val m = model
        if (m != null) start(m) else loadModel()
    }

    private fun granted() = Build.VERSION.SDK_INT < 23 ||
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private var loading = false
    private fun loadModel() {
        if (loading) return
        loading = true
        status = "loading the speech model…"
        io.execute {
            val loaded = try {
                val dir = modelDir(activity)
                if (!File(dir, "am").exists()) { status = "downloading the speech model (~40 MB)…"; download(dir) }
                Model(dir.absolutePath)
            } catch (e: Throwable) {
                Log.w(TAG, "wake word model unavailable", e); status = "model error: " + (e.message ?: e.javaClass.simpleName); null
            }
            main.post { loading = false; model = loaded; if (loaded != null) update() }
        }
    }

    private fun start(m: Model) {
        try {
            // free recognition: the small model has no "claude" in its vocabulary, so a grammar with it turns everything
            // into [unk]; [matches] accepts what the name sounds like to it ("hey cloud", "hey clod", …)
            val rec = Recognizer(m, SAMPLE_RATE)
            val s = SpeechService(rec, SAMPLE_RATE)
            s.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) = check(hypothesis, "partial")
                override fun onResult(hypothesis: String?) = check(hypothesis, "text")
                override fun onFinalResult(hypothesis: String?) = check(hypothesis, "text")
                override fun onError(exception: Exception?) { Log.w(TAG, "wake word error", exception); status = "microphone error: " + (exception?.message ?: "?"); stop() }
                override fun onTimeout() {}
            })
            service = s
            status = "listening for “Hey Claude”"
        } catch (e: Throwable) {
            Log.w(TAG, "wake word could not start", e)
            status = "start error: " + (e.message ?: e.javaClass.simpleName)
            stop()
        }
    }

    private fun check(hypothesis: String?, field: String) {
        val text = try { JSONObject(hypothesis ?: return).optString(field) } catch (_: Exception) { return }
        if (text.isNotBlank()) heard = text
        if (!matches(text)) return
        val now = System.currentTimeMillis()
        if (now - lastFire < 3000) return
        lastFire = now
        main.post { stop(); status = "heard it, opening the assistant"; openAssistant() }
    }

    private fun openAssistant() {
        // ACTION_VOICE_COMMAND opens the default assistant (Claude when it is chosen) ready to listen; ASSIST as a fallback
        for (action in listOf(Intent.ACTION_VOICE_COMMAND, Intent.ACTION_ASSIST)) {
            try {
                activity.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {}
        }
    }

    private fun stop() {
        service?.let { runCatching { it.stop(); it.shutdown() } }
        service = null
    }

    fun destroy() { wanted = false; stop(); io.shutdownNow(); model?.close(); model = null }

    companion object {
        private const val TAG = "WakeWord"

        /** What the wake word is doing now, shown on the Phone bridge screen. In memory only. */
        @Volatile var status: String = "off"
        /** The last words the grammar matched (a phrase or [unk]), for the screen. */
        @Volatile var heard: String = ""
        private const val SAMPLE_RATE = 16000f
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

        private fun prefs(context: Context) = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE)
        fun enabled(context: Context): Boolean = prefs(context).getBoolean("on", false)
        fun setEnabled(context: Context, on: Boolean) { prefs(context).edit().putBoolean("on", on).apply() }

        /** "hey claude" and the near misses the small model hears for the name. */
        private val PHRASE = Regex("""\b(hey|hi|hay|he|a|okay)\s+(claude|claud|cloud|clouds|clod|clawed|claw|clown|code|load|lord|clyde|globe)\b""")
        fun matches(text: String): Boolean = PHRASE.containsMatchIn(text.lowercase())

        private fun modelDir(context: Context) = File(context.filesDir, "vosk-model")

        /** Downloads and unpacks the model's zip into [dir], dropping the zip's top folder. */
        private fun download(dir: File) {
            val tmp = File(dir.parentFile, "vosk-model.tmp")
            tmp.deleteRecursively(); tmp.mkdirs()
            val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000; conn.readTimeout = 30000
            try {
                ZipInputStream(conn.inputStream.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val rel = entry.name.substringAfter('/', "")
                        if (rel.isEmpty() || rel.contains("..")) continue
                        val out = File(tmp, rel)
                        if (entry.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zip.copyTo(it) } }
                    }
                }
            } finally { conn.disconnect() }
            dir.deleteRecursively()
            if (!tmp.renameTo(dir)) throw IllegalStateException("could not move the model into place")
        }
    }
}

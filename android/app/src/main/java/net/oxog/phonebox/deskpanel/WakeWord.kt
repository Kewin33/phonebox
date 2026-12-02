package net.oxog.phonebox.deskpanel

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.FloatBuffer

/**
 * "Hey Claude": while the panel is on screen (and the switch on the Phone bridge screen is on), listens offline for the
 * wake phrase and then opens the phone's default digital assistant. The microphone is used only between [resume] and
 * [pause] (MainActivity's onResume / onPause), never behind another app or a dark screen.
 *
 * Detection is openWakeWord: three small ONNX models shipped in the app's assets (melspectrogram → speech embedding →
 * a "hey claude" classifier trained for this fork). Audio never leaves the phone, no text is produced, nothing is stored.
 */
class WakeWord(private val activity: Activity, private val handOff: () -> Boolean = { false }) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    @Volatile private var running = false
    private var wanted = false   // the panel is on screen
    private var held = false     // the Dictation widget has the microphone
    private var lastFire = 0L

    fun resume() { wanted = true; update() }
    fun pause() { wanted = false; update() }
    fun hold(on: Boolean) { held = on; update() }

    /** Called by the switch. */
    fun settingsChanged() = update()

    private fun update() = main.post {
        val shouldRun = wanted && !held && enabled(activity) && granted()
        if (!shouldRun) {
            stop()
            status = when { !enabled(activity) -> "off"; !granted() -> "no microphone permission"; held -> "paused (dictation)"; else -> "paused (panel not on screen)" }
            return@post
        }
        if (worker == null) start()
    }

    private fun granted() = Build.VERSION.SDK_INT < 23 ||
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun start() {
        running = true
        status = "starting…"
        worker = Thread({ listen() }, "wake-word").also { it.start() }
    }

    @SuppressLint("MissingPermission") // checked by granted() before start()
    private fun listen() {
        var rec: AudioRecord? = null
        try {
            val detector = Detector(activity)
            val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, CHUNK * 4))
            rec.startRecording()
            status = "listening for “Hey Claude”"
            val chunk = ShortArray(CHUNK)
            detector.use {
                while (running) {
                    var got = 0
                    while (got < CHUNK && running) {
                        val n = rec.read(chunk, got, CHUNK - got)
                        if (n < 0) throw IllegalStateException("microphone read $n")
                        got += n
                    }
                    if (!running) break
                    var sum = 0.0
                    for (v in chunk) sum += v.toDouble() * v
                    level = Math.sqrt(sum / CHUNK).toInt()
                    chunks++
                    val score = it.process(chunk)
                    if (score > best) best = score
                    if (score >= THRESHOLD) {
                        val now = System.currentTimeMillis()
                        if (now - lastFire > 3000) {
                            lastFire = now
                            heard = "Hey Claude (%.2f)".format(score)
                            main.post { fire() }
                            break
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "wake word stopped", e)
            lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
            status = "error: " + lastError
        } finally {
            rec?.let { runCatching { it.stop() }; it.release() }
        }
    }

    /** The wake phrase was heard, or the Hey Claude widget tapped. Main thread. handOff (LaptopVoice) may take the
     *  request instead of the phone's assistant. */
    fun fire() {
        stop()
        status = "heard it"
        if (!handOff()) openAssistant()
    }

    private fun openAssistant() {
        // ACTION_ASSIST aimed at the app chosen as the digital assistant (Settings › Assistant), so no chooser appears.
        // ACTION_VOICE_COMMAND is no use here: on MIUI it opens the assistant settings instead.
        val assistant = assistantPackage(activity)
        // As the phone's home app the panel may start other apps' shortcuts, Claude's "voice mode" one included
        if (assistant != null && startVoiceShortcutAsLauncher(assistant)) return
        val tries = listOfNotNull(
            // the assistant's own "voice mode" app shortcut (Claude: "Sprachmodus starten"), straight into voice mode
            assistant?.let { voiceShortcut(activity, it) },
            assistant?.let { Intent(Intent.ACTION_ASSIST).setPackage(it) },
            assistant?.let { activity.packageManager.getLaunchIntentForPackage(it) },
            Intent(Intent.ACTION_ASSIST),
        )
        for (intent in tries) {
            try {
                activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                opened = intent.action + (intent.dataString?.let { " $it" } ?: "") + (intent.component?.let { " ${it.className}" } ?: "")
                return
            } catch (e: ActivityNotFoundException) {
                lastError = "open: " + e.javaClass.simpleName
            } catch (e: SecurityException) {
                lastError = "open: SecurityException (${intent.component?.className ?: intent.action})"
            }
        }
    }

    /**
     * Starts [pkg]'s "voice" shortcut through LauncherApps, which Android allows only the default home app to do.
     * Returns false (and leaves the reason on the screen) when the panel is not the home app or there is no such shortcut.
     */
    private fun startVoiceShortcutAsLauncher(pkg: String): Boolean {
        if (Build.VERSION.SDK_INT < 25) return false
        val apps = activity.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? android.content.pm.LauncherApps ?: return false
        return try {
            if (!apps.hasShortcutHostPermission()) { lastError = "Sprachmodus: PhoneBox ist nicht der Startbildschirm"; return false }
            val q = android.content.pm.LauncherApps.ShortcutQuery().setPackage(pkg).setQueryFlags(
                android.content.pm.LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    android.content.pm.LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    android.content.pm.LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED)
            val all = apps.getShortcuts(q, android.os.Process.myUserHandle()).orEmpty()
            shortcutSeen = all.joinToString(" | ") { "${it.id}: ${it.shortLabel}" }.take(300)
            val voice = all.firstOrNull { s -> listOf(s.id, s.shortLabel?.toString(), s.longLabel?.toString()).any { t -> t != null && ("voice" in t.lowercase() || "sprach" in t.lowercase()) } }
                ?: run { lastError = "Sprachmodus: keine Verknüpfung gefunden"; return false }
            apps.startShortcut(pkg, voice.id, null, null, android.os.Process.myUserHandle())
            opened = "Verknüpfung ${voice.id}"
            true
        } catch (e: Exception) {
            lastError = "Sprachmodus: " + e.javaClass.simpleName + " " + (e.message ?: "")
            false
        }
    }

    /**
     * The static app shortcut of [pkg] whose id or label says voice ("voice", "Sprach"), read from the shortcuts XML
     * the app declares on its launcher activity — the same entry the launcher shows on a long press.
     */
    private fun voiceShortcut(context: Context, pkg: String): Intent? = runCatching {
        val pm = context.packageManager
        val launcher = pm.getLaunchIntentForPackage(pkg)?.component ?: return null
        val info = pm.getActivityInfo(launcher, PackageManager.GET_META_DATA)
        val parser = info.loadXmlMetaData(pm, "android.app.shortcuts") ?: return null
        val res = pm.getResourcesForApplication(pkg)
        val ns = "http://schemas.android.com/apk/res/android"
        fun text(name: String): String {
            val id = parser.getAttributeResourceValue(ns, name, 0)
            return if (id != 0) runCatching { res.getString(id) }.getOrDefault("") else parser.getAttributeValue(ns, name) ?: ""
        }
        var voice = false
        var found: Intent? = null
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && found == null) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG) when (parser.name) {
                "shortcut" -> {
                    val label = (text("shortcutId") + " " + text("shortcutShortLabel") + " " + text("shortcutLongLabel")).lowercase()
                    voice = "voice" in label || "sprach" in label
                    shortcutSeen = (shortcutSeen + " | " + label.trim()).take(300)
                }
                "intent" -> if (voice) {
                    val i = Intent(parser.getAttributeValue(ns, "action") ?: Intent.ACTION_VIEW)
                    parser.getAttributeValue(ns, "data")?.let { i.data = android.net.Uri.parse(it) }
                    val target = parser.getAttributeValue(ns, "targetClass")
                    i.setPackage(parser.getAttributeValue(ns, "targetPackage") ?: pkg)
                    if (target != null) i.setClassName(parser.getAttributeValue(ns, "targetPackage") ?: pkg, target)
                    found = i
                }
            }
            event = parser.next()
        }
        found
    }.onFailure { lastError = "shortcut: " + it.javaClass.simpleName + " " + (it.message ?: "") }.getOrNull()

    /** The package of the default digital assistant, from the secure settings Android keeps it in. */
    private fun assistantPackage(context: Context): String? {
        for (key in listOf("assistant", "voice_interaction_service")) {
            val value = runCatching { android.provider.Settings.Secure.getString(context.contentResolver, key) }.getOrNull()
            val component = value?.takeIf { it.isNotBlank() }?.let { android.content.ComponentName.unflattenFromString(it) }
            if (component != null) return component.packageName
        }
        return null
    }

    private fun stop() {
        running = false
        worker?.let { if (it !== Thread.currentThread()) runCatching { it.join(500) } }
        worker = null
    }

    fun destroy() { wanted = false; stop() }

    /**
     * openWakeWord's streaming pipeline, as in its Python reference: every 80 ms chunk adds melspectrogram frames,
     * the newest 76 frames become one 96-value speech embedding, and the newest 16 embeddings are scored.
     */
    private class Detector(private val context: Context) : AutoCloseable {
        private val env = OrtEnvironment.getEnvironment()
        private fun session(name: String): OrtSession =
            env.createSession(context.assets.open("wakeword/$name").use { it.readBytes() }, OrtSession.SessionOptions())
        private val mel = session("melspectrogram.onnx")
        private val emb = session("embedding_model.onnx")
        private val cls = session("hey_claude.onnx")

        private val raw = FloatArray(CHUNK + 480)              // this chunk and the 3 frames of overlap before it
        private val melFrames = ArrayDeque<FloatArray>()       // newest last, each 32 values
        private val features = ArrayDeque<FloatArray>()        // newest last, each 96 values

        init {
            // the reference starts with a buffer of ones (76 frames) so the first embeddings exist at once
            repeat(76) { melFrames.addLast(FloatArray(32) { 1f }) }
        }

        fun process(chunk: ShortArray): Float {
            System.arraycopy(raw, CHUNK, raw, 0, 480)
            for (i in 0 until CHUNK) raw[480 + i] = chunk[i].toFloat()
            // melspectrogram of the chunk (with overlap): [1, n] → [1, 1, frames, 32], scaled like the reference
            OnnxTensor.createTensor(env, FloatBuffer.wrap(raw), longArrayOf(1, raw.size.toLong())).use { input ->
                mel.run(mapOf(mel.inputNames.first() to input)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val frames = (out[0].value as Array<Array<Array<FloatArray>>>)[0][0]
                    for (f in frames) { melFrames.addLast(FloatArray(32) { f[it] / 10f + 2f }); if (melFrames.size > 970) melFrames.removeFirst() }
                }
            }
            // one embedding from the newest 76 frames: [1, 76, 32, 1] → [1, 1, 1, 96]
            val window = FloatArray(76 * 32)
            val start = melFrames.size - 76
            for (i in 0 until 76) System.arraycopy(melFrames.elementAt(start + i), 0, window, i * 32, 32)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, 76, 32, 1)).use { input ->
                emb.run(mapOf(emb.inputNames.first() to input)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    val e = (out[0].value as Array<Array<Array<FloatArray>>>)[0][0][0]
                    features.addLast(e.copyOf()); if (features.size > 16) features.removeFirst()
                }
            }
            if (features.size < 16) return 0f
            // the classifier: [1, 16, 96] → [1, 1]
            val x = FloatArray(16 * 96)
            features.forEachIndexed { i, f -> System.arraycopy(f, 0, x, i * 96, 96) }
            OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, 16, 96)).use { input ->
                cls.run(mapOf(cls.inputNames.first() to input)).use { out ->
                    @Suppress("UNCHECKED_CAST")
                    return (out[0].value as Array<FloatArray>)[0][0]
                }
            }
        }

        override fun close() { mel.close(); emb.close(); cls.close() }
    }

    companion object {
        private const val TAG = "WakeWord"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK = 1280          // 80 ms, openWakeWord's frame
        private const val THRESHOLD = 0.5f

        /** What the wake word is doing now, shown on the Phone bridge screen. In memory only. */
        @Volatile var status: String = "off"
        /** The last detection, for the screen. */
        @Volatile var heard: String = ""
        /** The highest score since the app started, to judge the threshold. */
        @Volatile var best: Float = 0f
        /** Diagnostics for the screen: 80 ms chunks scored, the microphone's last RMS level, the last failure. */
        @Volatile var chunks: Long = 0
        @Volatile var level: Int = 0
        @Volatile var lastError: String = ""
        /** What the wake word last opened, and the shortcuts it read from the assistant, for the screen. */
        @Volatile var opened: String = ""
        @Volatile var shortcutSeen: String = ""

        private fun prefs(context: Context) = context.getSharedPreferences("wakeword", Context.MODE_PRIVATE)
        fun enabled(context: Context): Boolean = prefs(context).getBoolean("on", false)
        fun setEnabled(context: Context, on: Boolean) { prefs(context).edit().putBoolean("on", on).apply() }
    }
}

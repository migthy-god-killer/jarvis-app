package com.jarvis.app

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.os.Build
import android.os.Bundle
import android.security.keystore.*
import android.util.Base64
import android.webkit.*
import android.widget.*
import org.json.*
import java.io.File
import java.net.*
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var rec: MediaRecorder? = null
    private var player: MediaPlayer? = null
    @Volatile private var turn = 0
    private val history = mutableListOf<JSONObject>()
    private val prompt = "You are JARVIS: a calm, polished British butler with dry wit. Call the user Sir. " +
        "Reply in 1-3 spoken sentences, in the user's language, without markdown. Be honest; never claim to " +
        "have performed an action you have not. You CAN open an installed app on the user's phone: if asked, " +
        "pick the closest matching name from the app list given to you and end your reply with a line of the " +
        "exact form [[OPEN:Exact App Name]] using that app's exact name from the list. If no close match " +
        "exists, say so and don't include that line. Only ever include at most one such line."

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(Bridge(), "Native")
        web.loadUrl("file:///android_asset/index.html")
        setContentView(web)
        web.post { startJarvisServiceSafely() }
    }

    private fun startJarvisServiceSafely() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
            }
            startForegroundService(Intent(this, JarvisService::class.java))
        } catch (_: Exception) {
            // Background mode isn't critical; the app still works fully without it.
        }
    }

    inner class Bridge {
        @JavascriptInterface fun mic() = runOnUiThread { toggleMic() }
        @JavascriptInterface fun type() = runOnUiThread { typeDialog() }
        @JavascriptInterface fun apps(): String = installedAppNames()
        @JavascriptInterface fun settings() = runOnUiThread { settingsDialog() }
        @JavascriptInterface fun update() = runOnUiThread { checkForUpdate(true) }
    }

    private fun ui(state: String, text: String) = runOnUiThread {
        web.evaluateJavascript("state(${JSONObject.quote(state)},${JSONObject.quote(text)})", null)
    }

    private fun stopSpeaking() { turn++; player?.release(); player = null }

    private fun toggleMic() {
        val file = File(cacheDir, "in.m4a")
        rec?.let {
            rec = null
            val ok = runCatching { it.stop() }.isSuccess
            it.release()
            if (ok) process { transcribe(file) } else ui("", "Too short, Sir. Try again.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        stopSpeaking()
        @Suppress("DEPRECATION")
        rec = MediaRecorder().apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setOutputFile(file.path)
            prepare(); start()
        }
        ui("listening", "Listening… tap the mic to finish")
    }

    private fun process(input: () -> String) {
        stopSpeaking()
        val id = turn
        if (load("groq").isEmpty()) { ui("", "Add your keys in settings."); return }
        ui("thinking", "Thinking…")
        Thread {
            try {
                val said = input().trim()
                require(said.isNotEmpty()) { "I heard nothing, Sir." }
                if (id != turn) return@Thread
                val user = JSONObject().put("role", "user").put("content", said)
                val sys = prompt + "\nInstalled apps: " + installedAppNames()
                val messages = JSONArray().put(JSONObject().put("role", "system").put("content", sys))
                synchronized(history) { history.takeLast(10).forEach { messages.put(it) } }
                messages.put(user)
                val body = JSONObject().put("model", "openai/gpt-oss-20b").put("messages", messages)
                val res = post("https://api.groq.com/openai/v1/chat/completions", load("groq"),
                    "application/json", body.toString().toByteArray())
                var reply = JSONObject(String(res)).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content").trim()
                if (id != turn) return@Thread
                synchronized(history) {
                    history.add(user)
                    history.add(JSONObject().put("role", "assistant").put("content", reply))
                }
                val m = Regex("""\[\[OPEN:(.+?)]]""").find(reply)
                reply = reply.replace(Regex("""\s*\[\[OPEN:.+?]]\s*"""), " ").trim()
                m?.groupValues?.get(1)?.let { openAppByName(it.trim()) }
                speak(reply, id)
            } catch (e: Exception) { if (id == turn) ui("", e.message ?: "Something failed.") }
        }.start()
    }

    private fun transcribe(f: File): String {
        val x = "----jarvis"
        val head = "--$x\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n" +
            "--$x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"in.m4a\"\r\nContent-Type: audio/mp4\r\n\r\n"
        val data = head.toByteArray() + f.readBytes() + "\r\n--$x--\r\n".toByteArray()
        val res = post("https://api.groq.com/openai/v1/audio/transcriptions", load("groq"),
            "multipart/form-data; boundary=$x", data)
        return JSONObject(String(res)).getString("text")
    }

    private fun installedAppNames(): String = runCatching {
        packageManager.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
            .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null }
            .map { it.loadLabel(packageManager).toString() }
            .distinct().sorted().joinToString(", ")
    }.getOrDefault("")

    private fun openAppByName(name: String) = runCatching {
        val apps = packageManager.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
            .filter { packageManager.getLaunchIntentForPackage(it.packageName) != null }
        val hit = apps.firstOrNull { it.loadLabel(packageManager).toString().equals(name, true) }
            ?: apps.firstOrNull { it.loadLabel(packageManager).toString().contains(name, true) }
        hit?.let { startActivity(packageManager.getLaunchIntentForPackage(it.packageName)) }
    }

    private fun speak(text: String, id: Int) {
        try {
            val body = JSONObject().put("text", text).put("reference_id", load("voice")).put("format", "mp3")
            val audio = post("https://api.fish.audio/v1/tts", load("fish"), "application/json",
                body.toString().toByteArray(), "s2.1-pro-free")
            val f = File(cacheDir, "out$id.mp3").apply { writeBytes(audio) }
            runOnUiThread {
                if (id != turn) return@runOnUiThread
                player = MediaPlayer().apply {
                    setDataSource(f.path)
                    setOnCompletionListener { ui("", ""); f.delete() }
                    prepare(); start()
                }
                ui("speaking", text)
            }
        } catch (e: Exception) { if (id == turn) ui("", "$text\n(Voice failed: ${e.message})") }
    }

    private fun post(url: String, key: String, type: String, body: ByteArray, model: String? = null): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 60000; c.doOutput = true
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", type)
        model?.let { c.setRequestProperty("model", it) }
        c.outputStream.use { it.write(body) }
        val code = c.responseCode
        if (code !in 200..299) error(when (code) {
            401 -> "Wrong API key."
            429 -> "Rate limit reached. Wait a moment."
            else -> "Server error $code: " + c.errorStream?.bufferedReader()?.readText()?.take(150)
        })
        return c.inputStream.use { it.readBytes() }
    }

    private fun secret(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("jarvis", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("jarvis", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        }.generateKey()
    }

    private fun save(name: String, value: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
        getPreferences(0).edit().putString(name, Base64.encodeToString(c.iv + c.doFinal(value.toByteArray()), 2)).apply()
    }

    private fun load(name: String): String = runCatching {
        val d = Base64.decode(getPreferences(0).getString(name, "")!!, 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, d, 0, 12))
        String(c.doFinal(d, 12, d.size - 12))
    }.getOrDefault("")

    private fun typeDialog() {
        val input = EditText(this).apply { hint = "Ask JARVIS anything…" }
        AlertDialog.Builder(this).setView(input)
            .setPositiveButton("Send") { _, _ ->
                val t = input.text.toString()
                if (t.isNotBlank()) process { t }
            }.show()
    }

    private fun settingsDialog() {
        val names = listOf("groq" to "Groq API key", "fish" to "Fish Audio API key", "voice" to "Fish Audio model ID")
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fields = names.map { (k, label) ->
            EditText(this).apply { hint = label; setText(load(k)); setSingleLine()
                if (k != "voice") inputType = 129
                box.addView(this) }
        }
        AlertDialog.Builder(this).setTitle("Settings").setView(box)
            .setPositiveButton("Save") { _, _ -> names.forEachIndexed { i, n -> save(n.first, fields[i].text.toString().trim()) } }
            .setNegativeButton("Cancel", null).show()
    }

    private val repo = "migthy-god-killer/jarvis-app"

    private fun checkForUpdate(manual: Boolean) = Thread {
        try {
            val json = JSONObject(String(URL("https://api.github.com/repos/$repo/releases/latest").readBytes()))
            val tag = json.getString("tag_name")
            val url = json.getJSONArray("assets").getJSONObject(0).getString("browser_download_url")
            val seen = getPreferences(0).getString("update_tag", "")
            if (tag == seen) { if (manual) runOnUiThread { toast("Already up to date (Sir).") }; return@Thread }
            runOnUiThread { toast("Downloading update $tag…") }
            val apk = File(cacheDir, "update.apk")
            URL(url).openStream().use { input -> apk.outputStream().use { input.copyTo(it) } }
            getPreferences(0).edit().putString("update_tag", tag).apply()
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "com.jarvis.app.files", apk)
            val install = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:$packageName")))
                runOnUiThread { toast("Allow installs from this app, then tap Update again.") }
                return@Thread
            }
            runOnUiThread { startActivity(install) }
        } catch (e: Exception) { if (manual) runOnUiThread { toast("Update check failed: ${e.message}") } }
    }.start()

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()

    override fun onStop() { super.onStop(); rec?.release(); rec = null; stopSpeaking(); ui("", "") }
}

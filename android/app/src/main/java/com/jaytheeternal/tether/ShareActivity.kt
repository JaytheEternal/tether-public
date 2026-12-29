package com.jaytheeternal.tether

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * "Share > Tether" from any app: a link, some text, a photo or a screenshot goes to Claude (kept 48 hours
 * on the Worker). No screen of its own: a short "Sending to Claude" message, then it's gone. Text has codes
 * and card-like numbers hidden like notifications do, pictures are shrunk to about 1 MB, and nothing is
 * taken from bank, payment or password apps.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        val from = sourceApp()
        when {
            prefs.paused -> done("Tether is paused, so nothing was sent.")
            prefs.token.length < 32 || !prefs.server.startsWith("http") -> done("Finish setting up Tether first.")
            from != null && Filters.isSecret(from, Collectors.label(this, from)) -> done("Tether doesn't send anything from password or authenticator apps.")
            else -> {
                Toast.makeText(this, "Sending to Claude…", Toast.LENGTH_SHORT).show()
                val fromLabel = from?.let { Collectors.label(this, it) }
                // The picture is read while this screen is open, since that's when Android lets Tether read it.
                thread {
                    val msg = runCatching { send(prefs, fromLabel) }.getOrElse { "Couldn't send to Claude: ${it.message}" }
                    runOnUiThread { done(msg) }
                }
            }
        }
    }

    private fun done(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        finish()
    }

    /** The app the share came from, when Android says. */
    private fun sourceApp(): String? = runCatching {
        val pkg = (if (Build.VERSION.SDK_INT >= 34) launchedFromPackage else null)
            ?: referrer?.takeIf { it.scheme == "android-app" }?.host
        // The share sheet itself isn't the source.
        pkg?.takeUnless { it == "android" || it.contains("intentresolver") || it == packageName }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun send(prefs: Prefs, fromApp: String?): String {
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
        val images = buildList<Uri> {
            if (intent.action == Intent.ACTION_SEND_MULTIPLE) intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { addAll(it) }
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { add(it) }
        }.filter { (contentResolver.getType(it) ?: intent.type ?: "").startsWith("image/") }

        if (images.isNotEmpty()) {
            val pics = images.take(5)
            pics.forEachIndexed { i, uri ->
                val body = JSONObject().put("kind", "image").put("mime", "image/jpeg").put("data", jpegBase64(uri))
                    .put("at", System.currentTimeMillis())
                // Any caption goes with the first picture only.
                if (i == 0 && text.isNotEmpty()) body.put("text", Filters.redact(text).take(4000))
                if (subject.isNotEmpty()) body.put("subject", Filters.redact(subject).take(200))
                fromApp?.let { body.put("fromApp", it) }
                post(prefs, body)
            }
            val skipped = images.size - pics.size
            return "Sent ${pics.size} picture${if (pics.size > 1) "s" else ""} to Claude" + if (skipped > 0) " ($skipped more left out: 5 at a time)." else "."
        }
        if (text.isEmpty()) return "There was nothing Tether could send."
        val url = URL_RE.find(text)?.value
        val body = JSONObject()
            .put("kind", if (url != null && text.length - url.length < 200) "link" else "text")
            .put("text", Filters.redact(text).take(4000))
            .put("at", System.currentTimeMillis())
        // A link that carries a sign-in code or token is hidden by redact(); only a clean one is sent as the link.
        if (url != null && Filters.redact(url) == url) body.put("url", url)
        if (subject.isNotEmpty()) body.put("subject", Filters.redact(subject).take(200))
        fromApp?.let { body.put("fromApp", it) }
        post(prefs, body)
        return if (body.getString("kind") == "link") "Sent the link to Claude." else "Sent to Claude."
    }

    /** Reads a picture, turns it upright, shrinks it to 1600 px on its long side and under about 1 MB of JPEG. */
    private fun jpegBase64(uri: Uri): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) sample *= 2
        var bmp = contentResolver.openInputStream(uri)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("that picture couldn't be opened")
        val rotate = runCatching {
            contentResolver.openInputStream(uri)!!.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        }.getOrDefault(0f)
        val scale = minOf(1f, 1600f / maxOf(bmp.width, bmp.height))
        if (scale < 1f || rotate != 0f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotate) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        var quality = 85
        var bytes: ByteArray
        do {
            bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
            quality -= 15
        } while (bytes.size > 1_000_000 && quality >= 40)
        if (bytes.size > 1_100_000) throw IllegalStateException("that picture is too large even after shrinking")
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun post(prefs: Prefs, body: JSONObject) {
        val conn = URL("${prefs.server}/device/share").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer ${prefs.token}")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException(if (code == 401) "the device token is wrong" else "HTTP $code $msg".trim())
            }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private val URL_RE = Regex("https?://\\S+")
    }
}

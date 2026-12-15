package com.sai.privateiptv

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import coil.ImageLoader
import coil.ImageLoaderFactory
import okhttp3.OkHttpClient
import java.io.File

class App : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }

    /**
     * Posters and logos: some image servers refuse requests that don't look like they come
     * from a browser, so every image request carries browser-like headers. Posters are kept
     * on disk regardless of the server's cache headers.
     */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient {
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        chain.proceed(
                            chain.request().newBuilder()
                                .header("User-Agent", BROWSER_USER_AGENT)
                                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                                .build(),
                        )
                    }
                    .build()
            }
            .respectCacheHeaders(false)
            .build()

    companion object {
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; Google TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    }
}

/**
 * If the app crashes, the reason is saved to a file and shown on the next launch,
 * so it can be reported without a computer or developer tools.
 */
object CrashLog {
    private const val FILE = "last_crash.txt"

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                File(app.filesDir, FILE).writeText(report(app, thread, error))
            } catch (_: Throwable) {
                // nothing more we can do
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The saved report, once (it is deleted after reading). */
    fun takeReport(context: Context): String? {
        val f = File(context.filesDir, FILE)
        if (!f.exists()) return null
        val text = try {
            f.readText()
        } catch (_: Exception) {
            null
        }
        f.delete()
        return text
    }

    private fun report(context: Context, thread: Thread, error: Throwable): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val version = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        val header = buildString {
            append("App v").append(version).append('\n')
            append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            append(" · Android ").append(Build.VERSION.RELEASE).append('\n')
            append("Memory: app limit ").append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append(" MB")
            if (am != null) append(" (normal ").append(am.memoryClass).append(" / large ").append(am.largeMemoryClass).append(" MB)")
            append('\n').append("Thread: ").append(thread.name).append("\n\n")
        }
        val trace = Log.getStackTraceString(error).lineSequence().take(40).joinToString("\n")
        return (header + trace).take(6_000)
    }
}

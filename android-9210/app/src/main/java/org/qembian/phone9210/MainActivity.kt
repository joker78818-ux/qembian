package org.qembian.phone9210

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.text.method.ScrollingMovementMethod
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/** The 9210, full screen landscape (android-9210/README.md). The bundle
 *  (android-9210/tools/make_bundle.py, pushed to files/bundles/nokia9210/) says where the ROM is;
 *  this activity only: starts QEMU (Native.start, once per process), shows its screen (the
 *  native side pushes each frame as the guest draws it; the ImageView is fed on a thread),
 *  draws the 9210's keyboards
 *  (KeyboardView) and forwards a hardware keyboard's keys (KeyMap). Android's back is eaten (Esc
 *  is a drawn 9210 key, on the button strip); Exit is the floating button. The manifest's
 *  configChanges keep a rotation from recreating this activity under the running QEMU.
 *
 *  Failures on the import -> start path must never crash the app (2026-12-22: "after import
 *  crashes" — the first phone start on a real device died with no explanation): every step
 *  catches Throwable, persists the last problem to files/last-error.txt for the no-bundle
 *  screen, and a start-marker breadcrumb (written just before Native.start, cleared by the
 *  first screen frame) survives even a native abort so the next launch can say where it died. */
class MainActivity : Activity() {
    private lateinit var screen: ImageView
    private val softKeys = SoftKeyController { q, down ->
        try {
            Native.key(q, down)
        } catch (t: Throwable) {
            Log.e("qembian9210", "key $q down=$down failed", t)
        }
    }

    @Volatile
    private var quitting = false

    private var started = false

    /** True once Native.start has returned: a later failure must not offer a second start. */
    @Volatile
    private var nativeStarted = false

    private companion object {
        const val ARGS_NAME = "qemu-args.txt"
        const val REQ_IMPORT_ZIP = 9210

        @Volatile
        var crashHandlerInstalled = false
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        installCrashHandler()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        immersive()
        // a start marker left behind means the previous process died while bringing QEMU up,
        // before the first screen frame: show that instead of dying in a launch loop
        val diedStarting = consumeStartMarker()
        val bundle = findBundle()
        Log.i("qembian9210", "bundle: $bundle")
        when {
            diedStarting != null -> {
                noteError("the app died while starting the phone last time, before the first " +
                    "screen frame:\n$diedStarting")
                showNoBundle()
            }
            bundle == null -> showNoBundle()
            else -> startPhone(bundle)
        }
    }

    /** No bundle where the app looks (BundleFinder's layouts): say where it should be, both ways
     *  of putting it there, and offer Retry so importing the bundle needs no app restart. */
    private fun showNoBundle() {
        val msg = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setBackgroundColor(0xFF000000.toInt())
            setPadding(48, 96, 48, 48)
            textSize = 15f
            isVerticalScrollBarEnabled = true
            movementMethod = ScrollingMovementMethod.getInstance()
            val lastError = readLastError()
            val qemuTail = readQemuLogTail()
            text = "Build ${BuildConfig.GIT_HASH} (version ${BuildConfig.VERSION_NAME})\n\n" +
                (if (lastError != null) "Last problem: $lastError\n\n" else "") +
                (if (qemuTail != null) "QEMU log (tail):\n$qemuTail\n\n" else "") +
                (if (lastError?.contains("died while starting") == true)
                    "The phone didn't start.\n\n" else "No Nokia 9210 bundle found.\n\n") +
                "Import one, then tap Retry — or tap \"Import bundle zip…\" and pick the\n" +
                "downloaded artifact zip (no file-manager moving needed):\n\n" +
                "• No PC: GitHub → Actions → \"Android 9210 firmware bundle\" → download the\n" +
                "nokia9210-bundle artifact (a zip in a zip: extract twice), then put the\n" +
                "nokia9210 folder into\n" +
                "Android/data/org.qembian.phone9210/files/bundles/\n" +
                "so that .../bundles/nokia9210/qemu-args.txt exists, with rom/ROM.bin beside it.\n\n" +
                "• With a PC:\n" +
                "  python3 android-9210/tools/make_bundle.py <firmware dir>\n" +
                "  android-9210/tools/push_bundle.sh\n\n" +
                "(android-9210/README.md)\n\nLooked in:\n" +
                bundleRoots().joinToString("\n") { it.absolutePath }
        }
        val retry = Button(this).apply {
            text = "Retry"
            setOnClickListener {
                val b = findBundle()
                Log.i("qembian9210", "bundle retry: $b")
                if (b != null) {
                    startPhone(b)
                } else {
                    Toast.makeText(this@MainActivity, "Still no bundle found", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val importButton = Button(this).apply {
            text = "Import bundle zip…"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivityForResult(intent, REQ_IMPORT_ZIP)
            }
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(retry, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        buttons.addView(importButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(msg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        col.addView(buttons, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(col)
    }

    /** startPhoneInner, guarded: any failure (including Errors like UnsatisfiedLinkError when
     *  the native library will not load) becomes the no-bundle screen's Last problem text
     *  instead of a crash. */
    private fun startPhone(bundle: File) {
        if (started) return
        try {
            startPhoneInner(bundle)
        } catch (t: Throwable) {
            Log.e("qembian9210", "starting the phone failed", t)
            if (!nativeStarted) started = false
            noteError("starting the phone: ${t.javaClass.simpleName}: ${t.message}")
            showNoBundle()
        }
    }

    private fun startPhoneInner(bundle: File) {
        started = true
        val data = File(filesDir, "devices/nokia9210").apply { mkdirs() }
        // a seeded C: (make_bundle.py --flash-from flash.img) becomes the phone's DataFlash once;
        // without one the board creates the file blank and the phone formats it on first boot
        val seed = File(bundle, "flash.img")
        val flash = File(data, "9210.flash")
        if (seed.exists() && !flash.exists()) seed.copyTo(flash)
        Os.setenv("HOME", filesDir.absolutePath, true)
        Os.setenv("QEMBIAN_QEMU_LOG", File(data, "qemu.log").absolutePath, true)
        val args = File(bundle, "qemu-args.txt").readLines().filter { it.isNotEmpty() }
            .map { it.replace("@BUNDLE@", bundle.absolutePath).replace("@DATA@", data.absolutePath) }

        screen = ImageView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val keyboard = KeyboardView(this).apply {
            onKey = { key, down ->
                if (down) softKeys.press(key) else softKeys.release(key)
                postInvalidate()
            }
            latched = { softKeys.isLatched(it) }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(screen, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        col.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f))
        val root = FrameLayout(this)
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val exit = Button(this).apply {
            text = "Exit"
            alpha = 0.55f
            setOnClickListener { quitAll() }
        }
        root.addView(exit, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END))
        setContentView(root)

        // refuse to launch QEMU into a bundle that cannot boot (a missing ROM aborts the native
        // process outright): the error screen is recoverable, a SIGABRT is not
        val rom = File(bundle, "rom/ROM.bin")
        require(rom.isFile && rom.length() > 0) {
            "the bundle at ${bundle.absolutePath} has no rom/ROM.bin (contents: " +
                "${bundle.list()?.joinToString(", ")}) — re-import the bundle zip"
        }
        // breadcrumb for a native crash during start: consumed on the next launch (or cleared
        // by the screen poll's first frame / a clean Exit)
        startMarkerFile().writeText(
            "bundle: ${bundle.absolutePath}\nrom: ${rom.absolutePath} (${rom.length()} bytes)\n" +
                "args: ${args.joinToString(" ")}")
        Log.i("qembian9210", "starting QEMU: ${args.joinToString(" ")}")
        Native.start(args.toTypedArray())
        nativeStarted = true
        startScreenFeed()
    }

    /** The bundle search roots: internal files/bundles first (where push_bundle.sh puts it and
     *  the zip import below lands), then its parent files/, then the same two in the external
     *  files dir (where a manual copy may have gone one level up). BundleFinder tolerates the
     *  layouts within each root; the no-bundle screen lists these paths when it finds nothing. */
    private fun bundleRoots(): List<File> = listOfNotNull(
        File(filesDir, "bundles"),
        filesDir,
        getExternalFilesDir("bundles")?.let { File(it, "bundles") },
        getExternalFilesDir(null),
    )

    private fun findBundle(): File? = try {
        BundleFinder.find(bundleRoots())
    } catch (t: Throwable) {
        Log.e("qembian9210", "bundle search failed", t)
        null
    }

    /** The last failure, persisted so it survives a crash and can be read back on the
     *  no-bundle screen next launch (logcat tag qembian9210 has the stack traces). */
    private fun noteError(msg: String) {
        Log.e("qembian9210", msg)
        try {
            lastErrorFile().writeText(msg)
        } catch (t: Throwable) {
            // reporting must never crash either
        }
    }

    private fun readLastError(): String? = try {
        lastErrorFile().takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
    } catch (t: Throwable) {
        null
    }

    private fun lastErrorFile() = File(filesDir, "last-error.txt")

    /** Tail of the QEMU log file (the native side tees QEMU's stdout/stderr there): on a native
     *  crash during start this is where QEMU's fatal message is — shown so it can be read off
     *  the screen, no PC/logcat needed. */
    private fun readQemuLogTail(): String? = try {
        val f = File(filesDir, "devices/nokia9210/qemu.log")
        when {
            !f.isFile -> "MISSING (the native side never opened the log)"
            f.length() == 0L -> "EMPTY (QEMU printed nothing before dying)"
            else -> f.readLines().takeLast(20).joinToString("\n").takeIf { it.isNotBlank() }
        }
    } catch (t: Throwable) {
        null
    }

    /** Last-resort reporter for anything the guarded paths missed (a throw on the UI thread,
     *  e.g. while drawing): persist the stack trace to last-error.txt, then let the process die
     *  as usual — next launch shows it on the no-bundle screen. */
    private fun installCrashHandler() {
        if (crashHandlerInstalled) return
        crashHandlerInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                noteError("crash on thread ${thread.name}:\n${e.stackTraceToString().take(2500)}")
            } catch (t: Throwable) {
                // nothing more we can do
            }
            prev?.uncaughtException(thread, e)
        }
    }

    /** The "QEMU is starting" breadcrumb: written just before Native.start, deleted by the
     *  screen poll on the first frame and by a clean Exit. Finding it at launch means the
     *  previous process died during the start (native abort, library load failure, ...). */
    private fun startMarkerFile() = File(filesDir, "start-marker.txt")

    private fun consumeStartMarker(): String? {
        val f = startMarkerFile()
        if (!f.isFile) return null
        val text = try {
            f.readText()
        } catch (t: Throwable) {
            ""
        }
        f.delete()
        return text.ifBlank { "(unreadable marker)" }
    }

    /** The picked bundle zip (the no-PC import): read it, unwrap the GitHub artifact's
     *  zip-in-a-zip if needed, and extract the bundle into internal files/bundles/nokia9210/ —
     *  the app's own storage, so no file-manager write into Android/data/ is involved. */
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT_ZIP || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread(name = "bundle-import") {
            // Throwable, not Exception: an OutOfMemoryError here must surface as text, not a crash
            val err: Throwable? = try {
                importBundleZip(uri)
                null
            } catch (t: Throwable) {
                t
            }
            runOnUiThread {
                if (err == null) {
                    val b = findBundle()
                    Log.i("qembian9210", "bundle imported: $b")
                    if (b != null) {
                        startPhone(b)
                    } else {
                        noteError("imported, but no bundle found afterwards (looked in: " +
                            bundleRoots().joinToString(", ") { it.absolutePath } + ")")
                        showNoBundle()
                    }
                } else {
                    Log.e("qembian9210", "bundle import failed", err)
                    noteError("importing the bundle zip: ${err.javaClass.simpleName}: ${err.message}")
                    showNoBundle()
                }
            }
        }
    }

    private fun importBundleZip(uri: Uri) {
        // streamed to a temp file first: the picked zip (and its contents) never sit in the heap
        // as byte arrays — that was one OutOfMemoryError away from a crash during import
        val picked = File(cacheDir, "import-bundle.zip")
        val inner = File(cacheDir, "import-bundle-inner.zip")
        try {
            picked.delete()
            val input = contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("cannot read the picked file")
            input.use { ins -> picked.outputStream().use { ins.copyTo(it) } }
            Log.i("qembian9210", "picked zip: ${picked.length()} bytes")
            val target = File(filesDir, "bundles/nokia9210").apply { mkdirs() }
            if (extractBundleZip(picked, target)) return
            // the GitHub artifact download wraps our bundle zip in another zip: unwrap one level
            inner.delete()
            if (extractNestedZip(picked, inner) && extractBundleZip(inner, target)) return
            throw IllegalArgumentException(
                "no qemu-args.txt in that zip — pick the downloaded nokia9210-bundle artifact zip")
        } finally {
            picked.delete()
            inner.delete()
        }
    }

    /** Extracts the bundle found in [zip] into [target]: the entry ending in qemu-args.txt sets
     *  the prefix (nokia9210/) stripped from every entry under it; the rest (rom/ROM.bin,
     *  bundle.json, flash.img) lands beside it, streamed entry by entry. True when
     *  qemu-args.txt was among the entries. */
    private fun extractBundleZip(zip: File, target: File): Boolean {
        val sep = 92.toChar()   // backslash, normalized to / (zip entries should already use /)
        ZipFile(zip).use { zf ->
            val entries = mutableListOf<ZipEntry>()
            val en = zf.entries()
            while (en.hasMoreElements()) entries.add(en.nextElement())
            val argsEntry = entries.firstOrNull {
                it.name.replace(sep, '/').endsWith(ARGS_NAME)
            } ?: return false
            val prefix = argsEntry.name.replace(sep, '/').removeSuffix(ARGS_NAME)
            val base = target.canonicalPath
            for (e in entries) {
                val name = e.name.replace(sep, '/')
                if (e.isDirectory || !name.startsWith(prefix)) continue
                val rel = name.removePrefix(prefix)
                if (rel.isEmpty()) continue
                val out = File(target, rel)
                if (!out.canonicalPath.startsWith(base + File.separator)) continue   // zip-slip guard
                out.parentFile?.mkdirs()
                zf.getInputStream(e).use { ins -> out.outputStream().use { ins.copyTo(it) } }
                Log.i("qembian9210", "extracted $name -> ${out.absolutePath} (${out.length()} bytes)")
            }
        }
        return true
    }

    /** Copies the first *.zip entry of [outer] to [innerFile]; false when there is none. */
    private fun extractNestedZip(outer: File, innerFile: File): Boolean {
        ZipFile(outer).use { zf ->
            val en = zf.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (!e.isDirectory && e.name.replace(92.toChar(), '/').endsWith(".zip")) {
                    zf.getInputStream(e).use { ins -> innerFile.outputStream().use { ins.copyTo(it) } }
                    Log.i("qembian9210", "unwrapped ${e.name}: ${innerFile.length()} bytes")
                    return true
                }
            }
        }
        return false
    }

    /** The screen, pushed by the native side (ngage_android.c's DisplayChangeListener on
     *  console 0): awaitFrame blocks until the guest draws the next frame — animations
     *  included, at their own pace — then its pixels are copied into a reused buffer and
     *  set into one reused Bitmap. (The old QMP-screendump-to-PPM poll ran at a fixed
     *  150 ms, quantized animations to ~7 fps, allocated a Bitmap per frame, and stalled
     *  QEMU's main loop writing a file every dump.) Two pixel buffers ping-pong so a slow
     *  UI thread never reads the array being overwritten. */
    private fun startScreenFeed() {
        thread(name = "screen-feed") {
            var seen = 0L
            var firstFrame = true
            var bitmap: Bitmap? = null
            val buffers = arrayOfNulls<IntArray>(2)
            var nextBuffer = 0
            while (!quitting) {
                try {
                    val version = Native.awaitFrame(seen, 250)   // timeout: re-check quitting
                    if (version == seen) continue
                    seen = version
                    val size = Native.frameSize()
                    if (size == 0) continue
                    val w = size ushr 16
                    val h = size and 0xffff
                    val slot = nextBuffer
                    nextBuffer = 1 - nextBuffer
                    val existing = buffers[slot]
                    val frame = if (existing != null && existing.size == w * h) existing
                        else IntArray(w * h).also { buffers[slot] = it }
                    if (Native.copyFrame(frame) <= 0) continue
                    runOnUiThread {
                        try {
                            if (!quitting) {
                                var bmp = bitmap
                                if (bmp == null || bmp.width != w || bmp.height != h) {
                                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    bitmap = bmp
                                }
                                bmp.setPixels(frame, 0, w, 0, 0, w, h)
                                // DIAG (remove once the logo freeze is understood): the
                                // native frame version, top-left — if it keeps advancing,
                                // frames are flowing and the guest is what stands still
                                Canvas(bmp).drawText(version.toString(), 2f, 14f,
                                    Paint().apply { color = Color.RED; textSize = 14f })
                                // re-set every frame: with only invalidate(), a mutated
                                // Bitmap's GPU texture can go stale (the frozen logo)
                                screen.setImageBitmap(bmp)
                            }
                        } catch (t: Throwable) {
                            Log.e("qembian9210", "showing a screen frame failed", t)
                        }
                    }
                    if (firstFrame) {
                        firstFrame = false
                        // the phone is up: clear the start breadcrumb and any old error
                        startMarkerFile().delete()
                        lastErrorFile().delete()
                        Log.i("qembian9210", "first screen frame (${w}x${h})")
                    }
                } catch (t: Throwable) {
                    // a feed failure must never take the app down with the phone still booting
                    Log.e("qembian9210", "screen feed", t)
                    try {
                        Thread.sleep(300)
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    /** A hardware keyboard (USB/Bluetooth): the 9210's keys go to the board as key down/up events
     *  exactly like the desktop window's host keys; auto-repeat downs are not forwarded (the
     *  matrix bit is already set). Unmapped keys (volume, the phone's own) are left alone. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val qcode = KeyMap.androidKeyToQcode(event.keyCode) ?: return super.dispatchKeyEvent(event)
        try {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) Native.key(qcode, true)
                KeyEvent.ACTION_UP -> Native.key(qcode, false)
            }
        } catch (t: Throwable) {
            Log.e("qembian9210", "hardware key $qcode failed", t)
        }
        return true
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // eaten: Esc is a drawn key (button strip); leaving is the Exit button's job
    }

    private fun quitAll() {
        if (quitting) return
        quitting = true
        startMarkerFile().delete()   // a clean exit is not a died-while-starting
        try {
            Native.quit()
        } catch (t: Throwable) {
            Log.e("qembian9210", "quit failed", t)
        }
        // QEMU exits the process when its main loop ends (ngage_android.c); make sure we still go
        // away if the machine ignores the shutdown request.
        Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 2000)
    }

    private fun immersive() {
        window.decorView.windowInsetsController?.let {
            it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

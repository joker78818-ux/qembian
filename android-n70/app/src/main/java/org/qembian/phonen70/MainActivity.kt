package org.qembian.phonen70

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

/** The Nokia N70, full screen portrait (android-n70/README.md). The bundle
 *  (android-n70/tools/make_bundle.py, pushed to files/bundles/nokian70/) says where the ROM is;
 *  this activity only: starts QEMU (Native.start, once per process), shows its screen (the
 *  native side pushes each frame as the guest draws it; the ImageView is fed on a thread),
 *  draws the N70's keypad
 *  (KeyboardView) and forwards a hardware keyboard's keys (KeyMap). Android's back is eaten (End
 *  is a drawn N70 key); Exit is the floating button. The manifest's
 *  configChanges keep a rotation from recreating this activity under the running QEMU.
 *
 *  The bundle can also be built here, on the phone, from the firmware zip
 *  (FirmwareBuilder: the make_bundle.py pipeline in Kotlin).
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
            Log.e("qembiann70", "key $q down=$down failed", t)
        }
    }

    @Volatile
    private var quitting = false

    private var started = false

    /** The no-bundle screen's message/actions while it is up, so a bundle build can narrate
     *  into them and disable the buttons; cleared when the phone screen replaces it. */
    private var noBundleMessage: TextView? = null
    private var buildActions: List<Button> = emptyList()

    /** True once Native.start has returned: a later failure must not offer a second start. */
    @Volatile
    private var nativeStarted = false

    private companion object {
        const val ARGS_NAME = "qemu-args.txt"
        const val REQ_IMPORT_ZIP = 70
        const val REQ_BUILD_ZIP = 71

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
        Log.i("qembiann70", "bundle: $bundle")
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
                    "The phone didn't start.\n\n" else "No Nokia N70 bundle found.\n\n") +
                "Make a bundle, then tap Retry — or tap \"Import bundle zip…\" and pick a\n" +
                "bundle zip (a zip holding the nokian70/ folder, made on a PC; no\n" +
                "file-manager moving needed) — or tap \"Build bundle from firmware\n" +
                "zip…\" and pick the Nokia N70 firmware zip and the app builds the\n" +
                "bundle itself:\n\n" +
                "• In the app: the firmware zip (RM84_51003301.C0 + .V05 inside;\n" +
                "  the app checks their hashes, then builds ROM.bin and the NAND here)\n\n" +
                "• With a PC (firmware dir = the RM84_51003301.C0 + .V05 files):\n" +
                "  python3 android-n70/tools/make_bundle.py <firmware dir>\n" +
                "  android-n70/tools/push_bundle.sh\n\n" +
                "• Or put the nokian70 folder into\n" +
                "Android/data/org.qembian.phonen70/files/bundles/\n" +
                "so that .../bundles/nokian70/qemu-args.txt exists, with rom/ beside it\n" +
                "(ROM.bin and nand.img).\n\n" +
                "(android-n70/README.md)\n\nLooked in:\n" +
                bundleRoots().joinToString("\n") { it.absolutePath }
        }
        val retry = Button(this).apply {
            text = "Retry"
            setOnClickListener {
                val b = findBundle()
                Log.i("qembiann70", "bundle retry: $b")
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
        val buildButton = Button(this).apply {
            text = "Build bundle from firmware zip…"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "application/zip", "application/x-zip-compressed", "application/octet-stream"))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivityForResult(intent, REQ_BUILD_ZIP)
            }
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (b in listOf(retry, importButton, buildButton)) {
            buttons.addView(b, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        noBundleMessage = msg
        buildActions = listOf(retry, importButton, buildButton)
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
            Log.e("qembiann70", "starting the phone failed", t)
            if (!nativeStarted) started = false
            noteError("starting the phone: ${t.javaClass.simpleName}: ${t.message}")
            showNoBundle()
        }
    }

    private fun startPhoneInner(bundle: File) {
        started = true
        noBundleMessage = null
        buildActions = emptyList()
        val data = File(filesDir, "devices/nokian70").apply { mkdirs() }
        // a seeded NAND (make_bundle.py --flash-from flash.img) becomes the phone's kept flash
        // once; without one the board seeds n70.flash from the bundle's pristine rom/nand.img
        // on first start (nokia9500.c rm1_nand_init)
        val seed = File(bundle, "flash.img")
        val flash = File(data, "n70.flash")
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
        col.addView(screen, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.85f))
        col.addView(keyboard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.3f))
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
        // the board also refuses a missing/wrong-size NAND image (it exits during machine
        // init): refuse here too, where the error screen can say it in words
        val nand = File(bundle, "rom/nand.img")
        require(nand.isFile && nand.length() == 69206016L) {
            "the bundle at ${bundle.absolutePath} has no usable rom/nand.img " +
                "(${if (nand.isFile) "${nand.length()} bytes" else "missing"}; the N70 NAND is " +
                "69206016 bytes) — re-import the bundle zip"
        }
        // breadcrumb for a native crash during start: consumed on the next launch (or cleared
        // by the screen poll's first frame / a clean Exit)
        startMarkerFile().writeText(
            "bundle: ${bundle.absolutePath}\nrom: ${rom.absolutePath} (${rom.length()} bytes)\n" +
                "args: ${args.joinToString(" ")}")
        Log.i("qembiann70", "starting QEMU: ${args.joinToString(" ")}")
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
        Log.e("qembiann70", "bundle search failed", t)
        null
    }

    /** The last failure, persisted so it survives a crash and can be read back on the
     *  no-bundle screen next launch (logcat tag qembiann70 has the stack traces). */
    private fun noteError(msg: String) {
        Log.e("qembiann70", msg)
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
        val f = File(filesDir, "devices/nokian70/qemu.log")
        when {
            !f.isFile -> "MISSING (the native side never opened the log)"
            f.length() == 0L -> "EMPTY (QEMU printed nothing before dying)"
            else -> f.readLines().takeLast(48).joinToString("\n").takeIf { it.isNotBlank() }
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

    /** The picked bundle zip (the no-PC import): read it, unwrap a zip-in-a-zip if needed,
     *  and extract the bundle into internal files/bundles/nokian70/ — the app's own storage,
     *  so no file-manager write into Android/data/ is involved. */
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_BUILD_ZIP -> buildBundleFromZip(uri)
            REQ_IMPORT_ZIP -> importPickedBundle(uri)
        }
    }

    private fun importPickedBundle(uri: Uri) {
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
                    Log.i("qembiann70", "bundle imported: $b")
                    if (b != null) {
                        startPhone(b)
                    } else {
                        noteError("imported, but no bundle found afterwards (looked in: " +
                            bundleRoots().joinToString(", ") { it.absolutePath } + ")")
                        showNoBundle()
                    }
                } else {
                    Log.e("qembiann70", "bundle import failed", err)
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
            Log.i("qembiann70", "picked zip: ${picked.length()} bytes")
            val target = File(filesDir, "bundles/nokian70").apply { mkdirs() }
            if (extractBundleZip(picked, target)) return
            // a zip-in-a-zip (someone zipped the bundle zip): unwrap one level and retry
            inner.delete()
            if (extractNestedZip(picked, inner) && extractBundleZip(inner, target)) return
            throw IllegalArgumentException(
                "no qemu-args.txt in that zip — pick a nokian70 bundle zip (the folder make_bundle.py wrote, zipped)")
        } finally {
            picked.delete()
            inner.delete()
        }
    }

    /** Extracts the bundle found in [zip] into [target]: the entry ending in qemu-args.txt sets
     *  the prefix (nokian70/) stripped from every entry under it; the rest (rom/ROM.bin,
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
                Log.i("qembiann70", "extracted $name -> ${out.absolutePath} (${out.length()} bytes)")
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
                    Log.i("qembiann70", "unwrapped ${e.name}: ${innerFile.length()} bytes")
                    return true
                }
            }
        }
        return false
    }

    /** The picked firmware zip: build the bundle on the phone (FirmwareBuilder — the
     *  make_bundle.py pipeline in Kotlin), into files/bundles/nokian70/, then start. The
     *  no-bundle screen's message line narrates the stages and the buttons stay disabled
     *  meanwhile; a failure lands in Last problem like any other, never a crash. */
    private fun buildBundleFromZip(uri: Uri) {
        buildButtonsEnabled(false)
        setBuildStatus("Building the bundle on the phone…\nReading the picked zip…")
        val picked = File(cacheDir, "build-firmware.zip")
        thread(name = "bundle-build") {
            val err: Throwable? = try {
                try {
                    picked.delete()
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException("cannot read the picked file")
                    input.use { ins -> picked.outputStream().use { ins.copyTo(it) } }
                    Log.i("qembiann70", "picked firmware zip: ${picked.length()} bytes")
                    val isi = assets.open("isi-replies-rm84.txt").bufferedReader().use { it.readText() }
                    FirmwareBuilder.build(
                        picked, File(cacheDir, "build-work"), File(filesDir, "bundles/nokian70"), isi) { stage ->
                        runOnUiThread { setBuildStatus("Building the bundle on the phone…\n$stage") }
                    }
                } finally {
                    picked.delete()
                }
                null
            } catch (t: Throwable) {
                t
            }
            runOnUiThread {
                if (err == null) {
                    // build() verified the bundle landed intact at bundles/nokian70 — start
                    // from there directly (findBundle's search is for bundles placed by
                    // other means; a just-built one needs no searching)
                    val built = File(filesDir, "bundles/nokian70")
                    Log.i("qembiann70", "bundle built in the app: $built")
                    startPhone(built)
                } else {
                    Log.e("qembiann70", "building the bundle failed", err)
                    noteError("building the bundle: ${err.javaClass.simpleName}: ${err.message}")
                    showNoBundle()
                }
            }
        }
    }

    private fun setBuildStatus(text: String) {
        noBundleMessage?.text = text
    }

    private fun buildButtonsEnabled(enabled: Boolean) {
        for (b in buildActions) b.isEnabled = enabled
    }

    /** The screen, pushed by the native side (ngage_android.c's DisplayChangeListener on
     *  console 0): awaitFrame blocks until the guest draws the next frame — the boot
     *  animation included, at its own pace — then its pixels are copied into a reused
     *  buffer and set into one reused Bitmap. (The old QMP-screendump-to-PPM poll ran at
     *  a fixed 150 ms, quantized the animation to ~7 fps, allocated a Bitmap per frame,
     *  and stalled QEMU's main loop writing a file every dump.) Two pixel buffers
     *  ping-pong so a slow UI thread never reads the array being overwritten. */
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
                            Log.e("qembiann70", "showing a screen frame failed", t)
                        }
                    }
                    if (firstFrame) {
                        firstFrame = false
                        // the phone is up: clear the start breadcrumb and any old error
                        startMarkerFile().delete()
                        lastErrorFile().delete()
                        Log.i("qembiann70", "first screen frame (${w}x${h})")
                    }
                } catch (t: Throwable) {
                    // a feed failure must never take the app down with the phone still booting
                    Log.e("qembiann70", "screen feed", t)
                    try {
                        Thread.sleep(300)
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    /** A hardware keyboard (USB/Bluetooth): the N70's keys go to the board as key down/up events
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
            Log.e("qembiann70", "hardware key $qcode failed", t)
        }
        return true
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // eaten: End/C are drawn keys; leaving is the Exit button's job
    }

    private fun quitAll() {
        if (quitting) return
        quitting = true
        startMarkerFile().delete()   // a clean exit is not a died-while-starting
        try {
            Native.quit()
        } catch (t: Throwable) {
            Log.e("qembiann70", "quit failed", t)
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

package org.qembian.phone9210

import android.app.Activity
import android.graphics.Bitmap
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
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import java.io.File
import kotlin.concurrent.thread

/** The 9210, full screen landscape (android-9210/README.md). The bundle
 *  (android-9210/tools/make_bundle.py, pushed to files/bundles/nokia9210/) says where the ROM is;
 *  this activity only: starts QEMU (Native.start, once per process), shows its screen (QMP
 *  screendump -> PPM -> the ImageView, polled on a thread), draws the 9210's keyboards
 *  (KeyboardView) and forwards a hardware keyboard's keys (KeyMap). Android's back is eaten (Esc
 *  is a drawn 9210 key, on the button strip); Exit is the floating button. The manifest's
 *  configChanges keep a rotation from recreating this activity under the running QEMU. */
class MainActivity : Activity() {
    private lateinit var screen: ImageView
    private val softKeys = SoftKeyController { q, down -> Native.key(q, down) }

    @Volatile
    private var quitting = false

    private var started = false

    private companion object {
        const val ARGS_NAME = "qemu-args.txt"
        const val REQ_IMPORT_ZIP = 9210
    }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        immersive()
        val bundle = findBundle()
        Log.i("qembian9210", "bundle: $bundle")
        if (bundle == null) {
            showNoBundle()
        } else {
            startPhone(bundle)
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
            text = "No Nokia 9210 bundle found.\n\n" +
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

    private fun startPhone(bundle: File) {
        if (started) return
        started = true
        val data = File(filesDir, "devices/nokia9210").apply { mkdirs() }
        // a seeded C: (make_bundle.py --flash-from flash.img) becomes the phone's DataFlash once;
        // without one the board creates the file blank and the phone formats it on first boot
        val seed = File(bundle, "flash.img")
        val flash = File(data, "9210.flash")
        if (seed.exists() && !flash.exists()) seed.copyTo(flash)
        Os.setenv("HOME", filesDir.absolutePath, true)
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

        Native.start(args.toTypedArray())
        startScreenPoll(data)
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

    private fun findBundle(): File? = BundleFinder.find(bundleRoots())

    /** The picked bundle zip (the no-PC import): read it, unwrap the GitHub artifact's
     *  zip-in-a-zip if needed, and extract the bundle into internal files/bundles/nokia9210/ —
     *  the app's own storage, so no file-manager write into Android/data/ is involved. */
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT_ZIP || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread(name = "bundle-import") {
            val err = try {
                importBundleZip(uri)
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            runOnUiThread {
                if (err == null) {
                    val b = findBundle()
                    Log.i("qembian9210", "bundle imported: $b")
                    if (b != null) {
                        startPhone(b)
                    } else {
                        Toast.makeText(this, "Imported, but no bundle found — see README", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this, "Import failed: $err", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun importBundleZip(uri: Uri) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("cannot read the picked file")
        val target = File(filesDir, "bundles/nokia9210").apply { mkdirs() }
        if (importZip(bytes, target)) return
        // the GitHub artifact download wraps our bundle zip in another zip: unwrap one level
        ZipInputStream(ByteArrayInputStream(bytes)).use { outer ->
            var e = outer.nextEntry
            while (e != null && !e.name.endsWith(".zip")) {
                outer.closeEntry()
                e = outer.nextEntry
            }
            if (e != null && importZip(outer.readBytes(), target)) return
        }
        throw IllegalArgumentException("no qemu-args.txt in that zip — pick the nokia9210-bundle artifact zip")
    }

    /** Extracts a bundle zip into [target]: finds the entry ending in qemu-args.txt, strips its
     *  prefix (nokia9210/) from every entry under it, and writes the rest (rom/ROM.bin,
     *  bundle.json, flash.img) beside it. True when qemu-args.txt was among the entries. */
    private fun importZip(bytes: ByteArray, target: File): Boolean {
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (!e.isDirectory) entries.add(e.name.replace('\\', '/') to zin.readBytes())
                zin.closeEntry()
                e = zin.nextEntry
            }
        }
        val argsEntry = entries.firstOrNull { it.first.endsWith(ARGS_NAME) } ?: return false
        val prefix = argsEntry.first.removeSuffix(ARGS_NAME)
        val base = target.canonicalPath
        for ((name, data) in entries) {
            if (!name.startsWith(prefix)) continue
            val rel = name.removePrefix(prefix)
            if (rel.isEmpty()) continue
            val out = File(target, rel)
            if (!out.canonicalPath.startsWith(base + File.separator)) continue   // zip-slip guard
            out.parentFile?.mkdirs()
            out.writeBytes(data)
        }
        return true
    }

    /** The screen, the way the desktop window gets it (eka1/tools/ngage_phone.py): ask QEMU for a
     *  screendump of the board's console, decode the PPM, show it. Polled: the Series 80 Desk is
     *  mostly still, and a dump is a 640x200 PPM. */
    private fun startScreenPoll(data: File) {
        val ppm = File(data, "screen.ppm")
        thread(name = "screen-poll") {
            val qmp = QmpSocket(File(data, "qmp.sock").absolutePath)
            var connected = false
            while (!quitting) {
                if (!connected) {
                    connected = qmp.connect()
                    if (!connected) {
                        Thread.sleep(500)
                        continue
                    }
                }
                val ok = try {
                    qmp.screendump(ppm.absolutePath)
                } catch (e: Exception) {
                    false
                }
                if (!ok) {
                    connected = false
                    qmp.close()
                    continue
                }
                val img = try {
                    Ppm.decode(ppm.readBytes())
                } catch (e: Exception) {
                    null
                }
                if (img != null && !quitting) {
                    val bmp = Bitmap.createBitmap(img.argb, img.w, img.h, Bitmap.Config.ARGB_8888)
                    runOnUiThread { if (!quitting) screen.setImageBitmap(bmp) }
                }
                Thread.sleep(150)
            }
        }
    }

    /** A hardware keyboard (USB/Bluetooth): the 9210's keys go to the board as key down/up events
     *  exactly like the desktop window's host keys; auto-repeat downs are not forwarded (the
     *  matrix bit is already set). Unmapped keys (volume, the phone's own) are left alone. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val qcode = KeyMap.androidKeyToQcode(event.keyCode) ?: return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) Native.key(qcode, true)
            KeyEvent.ACTION_UP -> Native.key(qcode, false)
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
        Native.quit()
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

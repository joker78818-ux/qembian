package org.qembian.phone9210

import java.io.File

/** Where the phone bundle (make_bundle.py's output: qemu-args.txt + rom/ROM.bin) may be found
 *  under a bundles/ root, most exact layout first:
 *
 *   1. <root>/nokia9210/            the documented layout (push_bundle.sh, the README)
 *   2. <root>/ itself              the bundle's files dropped straight into bundles/
 *   3. <root>/<one folder>/         an unzip that wrapped it in its own folder
 *   4. two more levels down         the GitHub artifact is a zip in a zip: extracting the
 *                                   download gives nokia9210-bundle.zip, and extracting that
 *                                   one more level than intended is the common mistake
 *                                   (2026-12-22: "No Nokia 9210 bundle" with the bundle
 *                                   present, nested one folder too deep)
 *
 * A directory counts as the bundle when it holds qemu-args.txt (the file every layout's
 * arguments hang off: @BUNDLE@/rom sits beside it in all of them). Pure java.io: unit-tested
 * on the JVM (BundleFinderTest). */
object BundleFinder {
    private const val ARGS = "qemu-args.txt"

    fun find(roots: List<File>): File? {
        for (root in roots) {
            val exact = File(root, "nokia9210")
            if (File(exact, ARGS).isFile) return exact
            if (File(root, ARGS).isFile) return root
            var level = subdirs(root)
            // the wrapped layouts, shallowest first; nokia9210-named folders win within a level
            repeat(3) {
                level.firstOrNull { it.name.contains("9210") && File(it, ARGS).isFile }?.let { return it }
                level.firstOrNull { File(it, ARGS).isFile }?.let { return it }
                level = level.flatMap { subdirs(it) }
                if (level.isEmpty()) return@repeat
            }
        }
        return null
    }

    private fun subdirs(dir: File): List<File> =
        dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: emptyList()
}

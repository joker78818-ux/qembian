package org.qembian.phonen70

import java.io.File

/** Where the phone bundle (make_bundle.py's output: qemu-args.txt + rom/ROM.bin + rom/nand.img)
 *  may be found under a bundles/ root, most exact layout first:
 *
 *   1. <root>/nokian70/            the documented layout (push_bundle.sh, the README)
 *   2. <root>/ itself              the bundle's files dropped straight into bundles/
 *   3. <root>/<one folder>/         an unzip that wrapped it in its own folder
 *   4. two more levels down         a bundle zip extracted into itself (a zip-in-a-zip
 *                                   opened one level too deep is the common mistake)
 *
 * A directory counts as the bundle when it holds qemu-args.txt (the file every layout's
 * arguments hang off: @BUNDLE@/rom sits beside it in all of them). Pure java.io: unit-tested
 * on the JVM (BundleFinderTest). */
object BundleFinder {
    private const val ARGS = "qemu-args.txt"

    fun find(roots: List<File>): File? {
        for (root in roots) {
            val exact = File(root, "nokian70")
            if (File(exact, ARGS).isFile) return exact
            if (File(root, ARGS).isFile) return root
            var level = subdirs(root)
            // the wrapped layouts, shallowest first; nokian70-named folders win within a level
            repeat(4) {
                level.firstOrNull { it.name.contains("n70") && File(it, ARGS).isFile }?.let { return it }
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

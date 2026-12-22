package org.qembian.phone9210

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BundleFinderTest {
    private val roots = mutableListOf<File>()

    private fun root(): File =
        Files.createTempDirectory("bundles-test").toFile().also { roots += it }

    /** Creates dir/rel with dummy contents; returns the directory holding the file. */
    private fun put(dir: File, rel: String): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        f.writeText("x")
        return f.parentFile!!
    }

    @After
    fun tearDown() {
        roots.forEach { it.deleteRecursively() }
    }

    @Test
    fun exactLayout() {
        val r = root()
        val b = put(r, "nokia9210/qemu-args.txt")
        assertEquals(b, BundleFinder.find(listOf(r)))
    }

    @Test
    fun filesStraightInTheRoot() {
        val r = root()
        put(r, "qemu-args.txt")
        assertEquals(r, BundleFinder.find(listOf(r)))
    }

    @Test
    fun wrappedOnceAndTwice() {
        // one wrapping folder (an unzip that added its own), and the zip-in-zip extracted
        // into itself: both are the 2026-12-22 "No Nokia 9210 bundle" shapes
        val r = root()
        assertEquals(put(r, "nokia9210-bundle/qemu-args.txt"), BundleFinder.find(listOf(r)))
        val r2 = root()
        assertEquals(put(r2, "nokia9210-bundle/nokia9210/qemu-args.txt"), BundleFinder.find(listOf(r2)))
    }

    @Test
    fun deeplyNested() {
        val r = root()
        assertEquals(put(r, "a/b/c/d/qemu-args.txt"), BundleFinder.find(listOf(r)))
    }

    @Test
    fun exactBeatsWrappedWithinARoot() {
        val r = root()
        val exact = put(r, "nokia9210/qemu-args.txt")
        put(r, "aaa-wrap/qemu-args.txt")
        assertEquals(exact, BundleFinder.find(listOf(r)))
    }

    @Test
    fun firstRootWins() {
        val r1 = root()
        val wrapped = put(r1, "wrap/qemu-args.txt")
        val r2 = root()
        put(r2, "nokia9210/qemu-args.txt")
        assertEquals(wrapped, BundleFinder.find(listOf(r1, r2)))
    }

    @Test
    fun nothingFound() {
        val r = root()
        File(r, "nokia9210").mkdirs()
        assertNull(BundleFinder.find(listOf(r)))
        assertNull(BundleFinder.find(listOf(File(r, "does-not-exist"))))
    }
}

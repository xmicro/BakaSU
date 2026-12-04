package org.bakasu.bakasu.data.module.actions

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private fun zip(file: File, vararg files: Pair<String, ByteArray>) {
    ZipOutputStream(file.outputStream()).use { out ->
        files.forEach { (name, bytes) -> out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry() }
    }
}

fun main() {
    check(BuildOrder(101, 1, 20).newerThan(BuildOrder(100, 1, 10)))
    check(BuildOrder(100, 2, 20).newerThan(BuildOrder(100, 1, 10)))
    check(!BuildOrder(100, 2, 10).newerThan(BuildOrder(100, 1, 10)))
    check(!BuildOrder(99, 3, 20).newerThan(BuildOrder(100, 1, 10)))
    check(!BuildOrder(100, 1, 20).newerThan(BuildOrder(100, 1, 10)))
    check(glob("module-*-?.zip", "module-release-1.zip"))
    check(!glob("module-*.zip", "other.zip"))
    check(glob("a[1].zip", "a[1].zip"))
    val dir = Files.createTempDirectory("bakasu-actions-tests").toFile()
    try {
        val module = File(dir, "module.zip")
        val props = "id=example\nname=Example\nversion=1.5\nversionCode=150\n".toByteArray()
        zip(module, "module.prop" to props, "service.sh" to "#!/system/bin/sh\n".toByteArray())
        check(ActionsArchive.inspect(module) == ModuleProperties("example", "1.5", 150))
        ActionsArchive.verifyContents(module)
        check(ActionsArchive.select(module, dir, "example", "") == module)
        val outer = File(dir, "outer.zip")
        zip(outer, "dist/example-release.zip" to module.readBytes())
        val selected = ActionsArchive.select(outer, dir, "example", "*-release.zip")
        check(sha256(selected) == sha256(module))
        check(runCatching { ActionsArchive.select(outer, dir, "wrong", "") }.isFailure)
        zip(outer, "a.zip" to module.readBytes(), "b.zip" to module.readBytes())
        check(runCatching { ActionsArchive.select(outer, dir, "example", "") }.isFailure)
        check(sha256(ActionsArchive.select(outer, dir, "example", "b.zip")) == sha256(module))
        zip(outer, "../module.zip" to module.readBytes())
        check(runCatching { ActionsArchive.select(outer, dir, "example", "") }.isFailure)
        zip(outer, "module.prop" to "id=example\nversion=1.5\nversionCode=invalid\n".toByteArray())
        check(runCatching { ActionsArchive.inspect(outer) }.isFailure)
        zip(outer, "module.prop" to "id=example\nid=other\nversion=1.5\nversionCode=150\n".toByteArray())
        check(runCatching { ActionsArchive.inspect(outer) }.isFailure)
        println("PASS: build ordering, globs, direct/nested module selection, ambiguity, traversal, module metadata and CRC")
    } finally { dir.deleteRecursively() }
}

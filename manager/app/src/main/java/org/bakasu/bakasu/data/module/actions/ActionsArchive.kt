package org.bakasu.bakasu.data.module.actions

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

internal const val MAX_ARCHIVE = 256L * 1024 * 1024
internal const val MAX_EXPANDED = 1024L * 1024 * 1024

internal fun glob(pattern: String, value: String): Boolean = Regex(buildString {
    append('^')
    pattern.forEach { when (it) { '*' -> append(".*"); '?' -> append('.'); else -> append(Regex.escape(it.toString())) } }
    append('$')
}).matches(value)

internal data class BuildOrder(val run: Long, val attempt: Int, val artifact: Long) {
    fun newerThan(old: BuildOrder): Boolean = artifact != old.artifact &&
        (run > old.run || (run == old.run && attempt > old.attempt))
}

internal data class ModuleProperties(val id: String, val version: String, val code: Int)
internal fun sha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) { val n = input.read(buffer); if (n < 0) break; md.update(buffer, 0, n) }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

internal fun copyLimited(input: InputStream, output: OutputStream, max: Long): Long {
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return total
        total += n
        require(total <= max) { "Artifact exceeds size limit" }
        output.write(buffer, 0, n)
    }
}

internal object ActionsArchive {
    private fun validateNames(zip: ZipFile) {
        val seen = HashSet<String>()
        var size = 0L
        var count = 0
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val name = entry.name
            require(++count <= 20000 && name.length <= 4096 && name.isNotEmpty() &&
                !name.startsWith('/') && !name.contains('\\') && !name.contains(':') &&
                !name.contains('\u0000') && name.split('/').none { it == ".." || it == "." } &&
                seen.add(name)) { "Unsafe or duplicate ZIP entry" }
            require(entry.size in 0..MAX_EXPANDED && size <= MAX_EXPANDED - entry.size) { "ZIP expansion limit exceeded" }
            size += entry.size
        }
    }

    fun inspect(file: File): ModuleProperties? = ZipFile(file).use { zip ->
        validateNames(zip)
        val entry = zip.getEntry("module.prop") ?: return@use null
        require(!entry.isDirectory && entry.size in 1..65536)
        val raw = java.io.ByteArrayOutputStream()
        zip.getInputStream(entry).use { copyLimited(it, raw, 65536) }
        val values = mutableMapOf<String, String>()
        raw.toString("UTF-8").lineSequence().forEach { line ->
            val key = line.substringBefore('=', "").trim()
            if (key in setOf("id", "version", "versionCode")) {
                require(key !in values) { "Duplicate module property" }
                values[key] = line.substringAfter('=').trim()
            }
        }
        val id = values["id"] ?: error("Missing module ID")
        val version = values["version"] ?: error("Missing module version")
        val code = values["versionCode"]?.toIntOrNull() ?: error("Invalid module versionCode")
        require(id.matches(Regex("[a-zA-Z][a-zA-Z0-9._-]*")) && code >= 0)
        ModuleProperties(id, version, code)
    }

    fun verifyContents(file: File) = ZipFile(file).use { zip ->
        validateNames(zip)
        var total = 0L
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val crc = java.util.zip.CRC32()
            var count = 0L
            zip.getInputStream(entry).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    count += n; total += n
                    require(count <= entry.size && total <= MAX_EXPANDED) { "ZIP expansion limit exceeded" }
                    crc.update(buffer, 0, n)
                }
            }
            require(count == entry.size && crc.value == entry.crc) { "ZIP CRC mismatch" }
        }
    }

    // Never extract using an archive-supplied path. Only selected nested ZIPs are copied.
    fun select(outer: File, work: File, id: String, inner: String): File {
        val matches = mutableListOf<File>()
        var budget = MAX_ARCHIVE * 2
        var nested = 0
        fun visit(file: File, name: String, depth: Int) {
            val props = inspect(file)
            if (props != null) {
                if (props.id == id && (inner.isBlank() || glob(inner, name.substringAfterLast('/')))) matches += file
                return
            }
            if (depth >= 2) return
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".zip", true)) continue
                    require(++nested <= 32 && entry.size in 1..minOf(budget, MAX_ARCHIVE)) { "Too many or oversized nested ZIPs" }
                    val child = File.createTempFile("nested-", ".zip", work)
                    val written = zip.getInputStream(entry).use { input -> child.outputStream().use { copyLimited(input, it, minOf(budget, MAX_ARCHIVE)) } }
                    budget -= written
                    visit(child, entry.name, depth + 1)
                }
            }
        }
        visit(outer, "artifact.zip", 0)
        require(matches.size == 1) { if (matches.isEmpty()) "No module ZIP matching $id" else "Multiple module ZIPs match; specify inner ZIP pattern" }
        return matches.single()
    }
}

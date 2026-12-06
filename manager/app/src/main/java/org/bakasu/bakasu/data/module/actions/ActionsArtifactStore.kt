package org.bakasu.bakasu.data.module.actions

import android.app.Application
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.UUID
import java.util.zip.ZipException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.bakasu.bakasu.domain.model.ActionsArtifact
import org.bakasu.bakasu.domain.model.ActionsSource
import org.bakasu.bakasu.domain.model.InstalledModule
import org.json.JSONArray
import org.json.JSONObject

internal class ActionsArtifactStore(
    private val app: Application,
    private val api: GitHubActionsApi,
    private val source: (String) -> ActionsSource,
    private val saveBaseline: (String, String?) -> Unit,
) {
    private val work get() = File(app.filesDir, "actions-module-downloads")
    private val downloadGate = Mutex()
    private var cleanedTemporary = false

    private data class Download(val origin: String, val hash: String)
    private suspend fun download(session: GitHubActionsApi.Session, a: ActionsArtifact, destination: File): Download {
        val official = url(a.source.repo, "actions", "artifacts", a.id.toString(), "zip")
        val nightly = "https://nightly.link/${a.source.repo}/actions/artifacts/${a.id}.zip".toHttpUrl()
        var downloadedHash = ""
        suspend fun fetch(start: HttpUrl, auth: Boolean) {
            var u = start
            repeat(6) { step ->
                session.ensureCurrent()
                check(u.isHttps && u.username.isEmpty() && u.password.isEmpty()) { "Unsafe artifact redirect" }
                val target = u
                val next = session.downloadResponse(target, auth && step == 0) { response ->
                    if (response.code in setOf(301, 302, 303, 307, 308)) {
                        target.resolve(response.header("Location") ?: error("Missing redirect")) ?: error("Invalid redirect")
                    } else {
                        if (!response.isSuccessful) {
                            val operation = when (target.host) {
                                "api.github.com" -> "GitHub artifact download"
                                "nightly.link" -> "nightly.link artifact download"
                                else -> "Artifact download"
                            }
                            throw HttpError(response.code, operation)
                        }
                        val body = response.body ?: error("Empty artifact")
                        if (body.contentLength() > MAX_ARCHIVE) throw IllegalStateException("Artifact too large")
                        try {
                            val hash = java.security.MessageDigest.getInstance("SHA-256")
                            body.byteStream().use { input -> java.security.DigestOutputStream(destination.outputStream(), hash).use { copyLimited(input, it, MAX_ARCHIVE) } }
                            downloadedHash = hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                        } catch (e: IllegalArgumentException) {
                            throw IllegalStateException(e.message ?: "Artifact exceeds size limit", e)
                        }
                        null
                    }
                }
                if (next == null) return
                u = next
            }
            error("Too many redirects")
        }
        var usedNightly = false
        suspend fun downloadOnce(): String {
            usedNightly = false
            val fallback = a.publicRepo && a.source.fallback
            if (session.credential == null) {
                check(fallback) { "Artifact download requires GitHub authentication or enabled public nightly.link fallback" }
                usedNightly = true
                fetch(nightly, false)
                return "nightly.link"
            }
            try {
                fetch(official, true)
                return "GitHub"
            } catch (e: HttpError) {
                if (!fallback || e.code !in setOf(401, 403, 404, 429)) throw e
            } catch (e: RateLimited) {
                if (!fallback) throw e
            }
            destination.delete()
            usedNightly = true
            fetch(nightly, false)
            return "nightly.link"
        }
        fun unavailable(e: HttpError) = IllegalStateException("Selected artifact is missing or inaccessible; refresh or select another build", e)
        val origin = try {
            downloadOnce()
        } catch (e: HttpError) {
            if (e.code == 410) throw unavailable(e)
            if (e.code != 404) throw e
            // Revalidate the selected artifact once; never silently substitute a different artifact.
            val matches = try {
                ActionsUpdateFinder(session).artifactList(a.source, a.runId, a.attempt, force = true)
            } catch (missing: HttpError) {
                if (missing.code == 404 || missing.code == 410) throw unavailable(missing)
                throw missing
            }
                .filter { activeArtifact(it) && glob(a.source.artifact, it.getString("name")) }
            if (matches.size != 1 || matches.single().getLong("id") != a.id ||
                matches.single().getString("name") != a.name || digest(matches.single()) != a.digest
            ) {
                throw unavailable(e)
            }
            destination.delete()
            try {
                downloadOnce()
            } catch (again: HttpError) {
                if (again.code == 404 || again.code == 410) {
                    if (usedNightly && session.credential == null) {
                        val msg = "Anonymous download via nightly.link is unavailable for this repository; add a GitHub token in Settings to download directly"
                        throw IllegalStateException(msg, again)
                    }
                    if (usedNightly) {
                        val msg = "Artifact exists on GitHub, but neither the configured GitHub token nor nightly.link could download it; check token permissions in Settings"
                        throw IllegalStateException(msg, again)
                    }
                    throw unavailable(again)
                }
                throw again
            }
        }
        session.ensureCurrent()
        if (a.digest.isNotBlank() && (!a.digest.startsWith("sha256:") || !downloadedHash.equals(a.digest.substringAfter(':'), true))) {
            throw IllegalStateException("Artifact digest mismatch")
        }
        return Download(origin, downloadedHash)
    }

    private fun stem(id: String, a: ActionsArtifact) = "$id-${a.id}"
    private fun metadata(file: File) = File(work, file.nameWithoutExtension + ".json")
    private fun readMetadata(file: File): JSONObject? = runCatching { JSONObject(metadata(file).readText()) }.getOrNull()
    private fun cleanupTemporary() {
        if (!cleanedTemporary) {
            work.listFiles()?.filter { it.isDirectory && it.name.startsWith("tmp-") }?.forEach { it.deleteRecursively() }
            cleanedTemporary = true
        }
    }

    suspend fun prepare(module: InstalledModule, a: ActionsArtifact): ActionsUpdates.Prepared = downloadGate.withLock {
        val id = module.id
        require(id.matches(Regex("[a-zA-Z][a-zA-Z0-9._-]*")))
        check(source(id) == a.source && !module.remove && !module.update) { "Update source or module state changed; refresh" }
        val session = api.session()
        check(work.isDirectory || work.mkdirs()) { "Cannot create module download directory" }
        cleanupTemporary()
        // Expire ZIP/metadata pairs before reuse, not only after a cache miss.
        val cutoff = System.currentTimeMillis() - 2 * 86400_000L
        work.listFiles()?.filter { it.isFile && it.extension == "zip" && it.lastModified() < cutoff }
            ?.forEach { if (it.delete()) metadata(it).delete() }
        work.listFiles()?.filter {
            it.isFile && it.extension == "json" && it.lastModified() < cutoff &&
                !File(work, it.nameWithoutExtension + ".zip").exists()
        }?.forEach { it.delete() }
        // Immutable staging filenames bind an already-confirmed URI to its exact bytes.
        val prefix = stem(id, a) + "-"
        val cached = work.listFiles()?.firstNotNullOfOrNull { file ->
            if (!file.isFile || file.extension != "zip" || !file.name.startsWith(prefix)) return@firstNotNullOfOrNull null
            val saved = readMetadata(file) ?: return@firstNotNullOfOrNull null
            val origin = saved.optString("origin")
            if (origin !in setOf("GitHub", "nightly.link") || runCatching { ActionsArtifact.read(saved.getJSONObject("artifact")) }.getOrNull() != a) return@firstNotNullOfOrNull null
            if (session.credential != null && origin == "nightly.link" && a.digest.isBlank()) return@firstNotNullOfOrNull null
            if (saved.optString("hash") != sha256(file)) return@firstNotNullOfOrNull null
            val props = runCatching { ActionsArchive.inspect(file) }.getOrNull() ?: return@firstNotNullOfOrNull null
            if (props.id != id || props.code != saved.optInt("code", -1) || props.version != saved.optString("version")) return@firstNotNullOfOrNull null
            val now = System.currentTimeMillis()
            file.setLastModified(now)
            metadata(file).setLastModified(now)
            ActionsUpdates.Prepared(Uri.fromFile(file), props.version, props.code, origin)
        }
        if (cached != null) {
            session.ensureCurrent()
            check(source(id) == a.source) { "Update source changed; refresh" }
            return@withLock requireVersion(module, cached)
        }
        val temp = File(work, "tmp-${UUID.randomUUID()}").apply { check(mkdir()) { "Cannot create temporary download directory" } }
        try {
            val outer = File(temp, "outer.zip")
            Log.d("ActionsUpdate", "Downloading artifact ${a.id} for $id")
            val downloaded = download(session, a, outer)
            val origin = downloaded.origin
            Log.d("ActionsUpdate", "Verifying module ZIP for $id")
            val selected = try {
                ActionsArchive.selectVerified(outer, temp, id, a.source.inner)
            } catch (e: ZipException) {
                throw IllegalStateException("Invalid module ZIP: ${e.message}", e)
            } catch (e: IllegalArgumentException) {
                throw IllegalStateException("Artifact verification failed: ${e.message}", e)
            } catch (e: IllegalStateException) {
                throw IllegalStateException("Artifact verification failed: ${e.message}", e)
            } catch (e: java.io.EOFException) {
                throw IllegalStateException("Truncated module ZIP", e)
            }
            val props = selected.properties
            val prepared = requireVersion(module, ActionsUpdates.Prepared(Uri.fromFile(selected.file), props.version, props.code, origin))
            session.ensureCurrent()
            check(source(id) == a.source) { "Update source changed; refresh" }
            // Temp and final files share the same filesystem. Hash once, then rename atomically instead of copying.
            val hash = if (selected.file == outer) downloaded.hash else sha256(selected.file)
            val file = File(work, "$prefix$hash-${UUID.randomUUID()}.zip")
            val meta = JSONObject().put("id", id).put("hash", hash).put("code", props.code).put("version", props.version)
                .put("artifact", a.json()).put("origin", origin)
            val metaTemp = File(temp, "selected.json").apply { writeText(meta.toString()) }
            moveReplacing(selected.file, file)
            moveReplacing(metaTemp, metadata(file))
            Log.d("ActionsUpdate", "Prepared artifact ${a.id} for $id")
            prepared.copy(uri = Uri.fromFile(file))
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun requireVersion(module: InstalledModule, prepared: ActionsUpdates.Prepared): ActionsUpdates.Prepared {
        if (prepared.code < module.versionCode) {
            throw IllegalStateException("CI build has lower versionCode (${prepared.code} < ${module.versionCode}); not installed")
        }
        return prepared
    }

    private fun localFile(uri: Uri): File? = if (uri.scheme == "file") {
        uri.path?.let { File(it).canonicalFile }
            ?.takeIf { it.parentFile == work.canonicalFile && it.extension == "zip" }
    } else {
        null
    }

    private fun requiredMetadata(file: File): JSONObject = readMetadata(file)
        ?: error("Prepared CI update is missing or damaged; refresh and download it again")

    // Called immediately before flashing, including restored navigation state.
    fun verifyForFlash(uri: Uri, listModules: () -> String) {
        val file = localFile(uri) ?: return
        val meta = requiredMetadata(file)
        val a = ActionsArtifact.read(meta.getJSONObject("artifact"))
        val id = meta.getString("id")
        check(file.isFile && source(id) == a.source && sha256(file) == meta.getString("hash")) { "CI update changed or is missing; download it again" }
        val props = ActionsArchive.inspect(file) ?: error("Missing module.prop")
        check(props.id == id && props.code == meta.getInt("code") && props.version == meta.getString("version")) { "CI module metadata changed after confirmation" }
        val installed = objects(JSONArray(listModules())).singleOrNull { it.optString("id") == id } ?: error("Installed module no longer exists")
        val currentCode = installed.optString("versionCode").toIntOrNull() ?: error("Cannot determine installed module version")
        fun flag(name: String) = installed.optString(name).equals("true", true) || installed.optString(name) == "1"
        check(!flag("remove") && !flag("update") && props.code >= currentCode) { "Module changed or CI update would downgrade it; refresh" }
    }

    fun recordFlash(uri: Uri, moduleId: String?) {
        val file = localFile(uri)
        if (file == null) {
            if (moduleId != null) saveBaseline(moduleId, null)
            return
        }
        val meta = requiredMetadata(file)
        saveBaseline(meta.getString("id"), meta.toString())
    }
}

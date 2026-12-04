package org.bakasu.bakasu.data.module.actions

import android.app.Application
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.bakasu.bakasu.domain.model.InstalledModule
import org.bakasu.bakasu.domain.model.ModuleUpdateMetadata
import org.json.JSONArray
import org.json.JSONObject

val actionsEvents = listOf("push", "workflow_dispatch", "schedule", "release", "workflow_run", "repository_dispatch", "pull_request", "pull_request_target")
fun defaultActionsEvents(tag: Boolean) = if (tag) setOf("push", "workflow_dispatch", "release") else setOf("push", "workflow_dispatch", "schedule")

data class ActionsSource(
    val mode: String = "default", val repo: String = "", val workflow: String = "", val tag: Boolean = false,
    val ref: String = "main", val artifact: String = "", val inner: String = "",
    val events: Set<String> = defaultActionsEvents(false), val fallback: Boolean = true,
) {
    fun json() = JSONObject().put("mode", mode).put("repo", repo).put("workflow", workflow).put("tag", tag)
        .put("ref", ref).put("artifact", artifact).put("inner", inner).put("events", JSONArray(events.sorted())).put("fallback", fallback)
    fun sameStream(other: ActionsSource) = mode == other.mode && repo.equals(other.repo, true) && workflow == other.workflow && tag == other.tag && ref == other.ref && artifact == other.artifact && inner == other.inner
    fun validate() {
        require(mode in setOf("default", "actions", "disabled"))
        if (mode != "actions") return
        require(repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) && repo.split('/').none { it == "." || it == ".." }) { "Use owner/repository" }
        require(workflow.matches(Regex("[A-Za-z0-9_.-]+")) && workflow !in setOf(".", "..")) { "Enter workflow filename or ID" }
        require(ref.isNotBlank() && ref.length <= 256 && artifact.isNotBlank() && artifact.length <= 256 && inner.length <= 256) { "Reference and artifact pattern are required" }
        require(events.isNotEmpty() && events.all { it.matches(Regex("[a-z_]+")) }) { "Select at least one event" }
    }
    companion object {
        fun read(j: JSONObject) = ActionsSource(j.optString("mode", "default"), j.optString("repo"), j.optString("workflow"), j.optBoolean("tag"), j.optString("ref", "main"), j.optString("artifact"), j.optString("inner"),
            j.optJSONArray("events")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: defaultActionsEvents(j.optBoolean("tag")), j.optBoolean("fallback", true))
    }
}

data class ActionsArtifact(
    val source: ActionsSource, val workflowId: Long, val runId: Long, val run: Long, val attempt: Int,
    val id: Long, val name: String, val sha: String, val digest: String, val event: String, val publicRepo: Boolean,
) {
    internal val order get() = BuildOrder(run, attempt, id)
    fun json() = JSONObject().put("source", source.json()).put("workflowId", workflowId).put("runId", runId).put("run", run).put("attempt", attempt).put("id", id).put("name", name).put("sha", sha).put("digest", digest).put("event", event).put("public", publicRepo)
    companion object {
        fun read(j: JSONObject) = ActionsArtifact(ActionsSource.read(j.getJSONObject("source")), j.getLong("workflowId"), j.getLong("runId"), j.getLong("run"), j.getInt("attempt"), j.getLong("id"), j.getString("name"), j.getString("sha"), j.getString("digest"), j.getString("event"), j.getBoolean("public"))
    }
}

class ActionsUpdates(private val app: Application) {
    private val prefs = app.getSharedPreferences("actions_module_updates", 0)
    private val work = File(app.filesDir, "actions-module-downloads").apply { mkdirs() }
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val gate = Mutex()
    private data class Cached(val value: String, val etag: String?, val time: Long)
    private val cache = LinkedHashMap<String, Cached>(32, .75f, true)
    private var blockedUntil = 0L
    private class RateLimited: IllegalStateException("GitHub rate limited")
    private var backoff = 60_000L
    private val ttl = 15 * 60_000L
    private fun key() : SecretKey {
        val alias = "bakasu-actions-token-v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()); generateKey()
        }
    }
    fun hasToken() = prefs.contains("token")
    private fun token(): String? = prefs.getString("token", null)?.let { raw ->
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            String(doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        }
    }
    suspend fun setToken(value: String) = withContext(Dispatchers.IO) { gate.withLock {
        val edit = prefs.edit()
        if (value.isBlank()) edit.remove("token") else {
            val encrypted = Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, key()); iv + doFinal(value.trim().toByteArray(Charsets.UTF_8))
            }
            edit.putString("token", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
        check(edit.commit()); cache.clear(); blockedUntil = 0L; backoff = 60_000L
    } }
    fun source(id: String): ActionsSource = prefs.getString("source:$id", null)?.let { ActionsSource.read(JSONObject(it)) } ?: ActionsSource()
    fun saveSource(id: String, source: ActionsSource) {
        source.validate()
        val edit = prefs.edit().putString("source:$id", source.json().toString())
        if (!source.sameStream(this.source(id))) edit.remove("installed:$id")
        check(edit.commit())
    }
    suspend fun refreshCache() = gate.withLock { cache.replaceAll { _, old -> old.copy(time = 0L) } }
    private fun url(repo: String, vararg path: String) = "https://api.github.com/".toHttpUrl().newBuilder().addPathSegment("repos").apply { repo.split('/').forEach { addPathSegment(it) }; path.forEach { addPathSegment(it) } }.build()
    private fun request(u: okhttp3.HttpUrl, credential: String? = null): Request.Builder = Request.Builder().url(u).header("Accept", "application/vnd.github+json").header("User-Agent", "BakaSU-Actions").apply {
        if (u.host == "api.github.com") { header("X-GitHub-Api-Version", "2022-11-28"); credential?.let { header("Authorization", "Bearer $it") } }
    }
    private class HttpError(val code: Int): IllegalStateException("GitHub HTTP $code")
    private fun limits(response: okhttp3.Response) {
        if (response.code == 429 || (response.code == 403 && (response.header("Retry-After") != null || response.header("X-RateLimit-Remaining") == "0" || response.header("X-RateLimit-Remaining") != null))) {
            val now = System.currentTimeMillis()
            val retry = response.header("Retry-After")?.toLongOrNull()?.times(1000)
            val reset = if (response.header("X-RateLimit-Remaining") == "0") response.header("X-RateLimit-Reset")?.toLongOrNull()?.times(1000)?.minus(now) else null
            blockedUntil = now + maxOf(1000L, retry ?: reset ?: backoff)
            backoff = minOf(backoff * 2, 15 * 60_000L)
        } else if (response.isSuccessful || response.code == 304) backoff = 60_000L
    }
    private suspend fun json(u: okhttp3.HttpUrl): String = gate.withLock {
        val now = System.currentTimeMillis(); val k = u.toString(); val old = cache[k]
        if (old != null && now - old.time < ttl) return@withLock old.value
        check(now >= blockedUntil) { "GitHub rate limited; retry after ${Instant.ofEpochMilli(blockedUntil)}" }
        val req = request(u, token()).apply { old?.etag?.let { header("If-None-Match", it) } }.build()
        http.newCall(req).execute().use { r ->
            limits(r)
            val result = if (r.code == 304 && old != null) old.copy(time = now) else {
                if (!r.isSuccessful) throw HttpError(r.code)
                val bytes = java.io.ByteArrayOutputStream()
                r.body!!.byteStream().use { copyLimited(it, bytes, 8L * 1024 * 1024) }
                Cached(bytes.toString("UTF-8"), r.header("ETag"), now)
            }
            cache[k] = result; while (cache.size > 128) cache.remove(cache.keys.first()); result.value
        }
    }
    private fun objects(a: JSONArray): List<JSONObject> = (0 until a.length()).map { a.getJSONObject(it) }
    private suspend fun page(u: okhttp3.HttpUrl, n: Int, key: String? = null): List<JSONObject> {
        val raw = json(u.newBuilder().addQueryParameter("per_page", "50").addQueryParameter("page", n.toString()).build())
        return objects(if (key == null) JSONArray(raw) else JSONObject(raw).getJSONArray(key))
    }
    private suspend fun pages(u: okhttp3.HttpUrl, key: String? = null, max: Int = 5, strict: Boolean = false): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        for (n in 1..max) {
            val p = page(u, n, key); result += p; if (p.size < 50) return result
            if (strict && n == max) error("GitHub result limit reached; use a narrower source")
        }
        return result
    }
    data class Discovery(val workflows: List<String>, val refs: List<String>, val artifacts: List<String>)
    suspend fun discover(s: ActionsSource): Discovery = withContext(Dispatchers.IO) {
        require(s.repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Enter owner/repository first" }
        val workflows = pages(url(s.repo, "actions", "workflows"), "workflows", 2).map { it.optString("path").substringAfterLast('/') }
        val refs = pages(url(s.repo, if (s.tag) "tags" else "branches"), max = 2).map { it.optString("name") }
        val artifacts = if (s.workflow.isNotBlank()) {
            val runs = page(url(s.repo, "actions", "workflows", s.workflow, "runs").newBuilder().addQueryParameter("status", "success").build(), 1, "workflow_runs")
            val latest = runs.firstOrNull { it.optString("head_branch") == s.ref || (s.tag && glob(s.ref, it.optString("head_branch"))) }
            if (latest == null) emptyList() else pages(url(s.repo, "actions", "runs", latest.getLong("id").toString(), "artifacts"), "artifacts", 2).filterNot { it.optBoolean("expired") }.map { it.optString("name") }
        } else emptyList()
        Discovery(workflows, refs, artifacts)
    }
    private suspend fun eligible(s: ActionsSource, run: JSONObject, tags: Map<String, String>, ambiguousBranch: Boolean): Boolean {
        val event = run.optString("event")
        if (event !in s.events || run.optString("status") != "completed" || run.optString("conclusion") != "success") return false
        val sha = run.optString("head_sha"); val ref = run.optString("head_branch")
        if (!sha.matches(Regex("[0-9a-fA-F]{40}"))) return false
        if (event == "pull_request" || event == "pull_request_target") {
            if (s.tag) return false
            // Fail closed: run must be associated with a merged PR and the actual merge commit.
            val prs = run.optJSONArray("pull_requests") ?: return false
            return objects(prs).any { p ->
                val number = p.optLong("number"); if (number <= 0) false else {
                    val pr = JSONObject(json(url(s.repo, "pulls", number.toString())))
                    val base = pr.optJSONObject("base")
                    pr.optBoolean("merged") && base?.optString("ref") == s.ref && base?.optJSONObject("repo")?.optString("full_name").equals(s.repo, true) &&
                        pr.optString("merge_commit_sha").equals(sha, true) && runCatching { !Instant.parse(run.getString("created_at")).isBefore(Instant.parse(pr.getString("merged_at"))) }.getOrDefault(false)
                }
            }
        }
        if (!run.optJSONObject("head_repository")?.optString("full_name").equals(s.repo, true)) return false
        if (s.tag) {
            if (event in setOf("schedule", "repository_dispatch", "workflow_run") || !tags[ref].equals(sha, true)) return false
            // Run metadata does not expose a consistent ref type; ambiguous names fail closed.
            val hasBranch = try { json(url(s.repo, "branches", ref)); true } catch (e: HttpError) { if (e.code != 404) throw e; false }
            return !hasBranch
        }
        return !ambiguousBranch && event != "release" && ref == s.ref
    }
    private suspend fun newest(s: ActionsSource): ActionsArtifact? {
        s.validate()
        val repoInfo = JSONObject(json(url(s.repo)))
        val public = !repoInfo.getBoolean("private")
        val workflowId = JSONObject(json(url(s.repo, "actions", "workflows", s.workflow))).getLong("id")
        val tags = if (s.tag) pages(url(s.repo, "tags"), max = 10, strict = true).filter { glob(s.ref, it.getString("name")) }.associate { it.getString("name") to it.getJSONObject("commit").getString("sha") } else emptyMap()
        val ambiguous = if (s.tag) false else {
            json(url(s.repo, "branches", s.ref)) // confirm branch exists
            try { json(url(s.repo, "git", "ref", "tags", s.ref)); true } catch (e: HttpError) { if (e.code != 404) throw e; false }
        }
        require(!ambiguous) { "Branch and tag share this name; cannot safely distinguish runs" }
        val runsUrl = url(s.repo, "actions", "workflows", workflowId.toString(), "runs").newBuilder().addQueryParameter("status", "success").apply { if (!s.tag && s.events.none { it.startsWith("pull_request") }) addQueryParameter("branch", s.ref) }.build()
        // GitHub lists runs newest first. Sort each page by workflow run number, not completion time.
        for (n in 1..5) {
            val runs = page(runsUrl, n, "workflow_runs")
            for (run in runs.sortedByDescending { it.getLong("run_number") }) {
                if (!eligible(s, run, tags, ambiguous)) continue
                val runId = run.getLong("id")
                val matches = pages(url(s.repo, "actions", "runs", runId.toString(), "artifacts"), "artifacts", 5, strict = true).filter { !it.optBoolean("expired", true) && glob(s.artifact, it.getString("name")) }
                if (matches.isEmpty()) continue
                require(matches.size == 1) { "Multiple artifacts match; narrow the artifact pattern" }
                val a = matches.single()
                return ActionsArtifact(s, workflowId, runId, run.getLong("run_number"), run.optInt("run_attempt", 1), a.getLong("id"), a.getString("name"), run.getString("head_sha"), a.optString("digest").takeUnless { it == "null" }.orEmpty(), run.getString("event"), public)
            }
            if (runs.size < 50) return null
        }
        error("No matching artifact within the 250 most recent runs")
    }
    private fun installed(id: String): JSONObject? = prefs.getString("installed:$id", null)?.let { JSONObject(it) }
    suspend fun check(module: InstalledModule): ModuleUpdateMetadata? = withContext(Dispatchers.IO) {
        val s = source(module.id); if (s.mode != "actions" || module.update || module.remove) return@withContext null
        val a = newest(s) ?: return@withContext null
        val old = installed(module.id)?.takeIf { it.optInt("code", -1) == module.versionCode && it.optString("version") == module.version }
        val previous = old?.let { ActionsArtifact.read(it.getJSONObject("artifact")) }?.takeIf { it.source.sameStream(s) && it.workflowId == a.workflowId }
        val initial = previous == null
        if (!initial && !a.order.newerThan(previous!!.order)) return@withContext null
        val inspected = if (initial) prepared(module.id, a) else null
        if (inspected != null && inspected.second.code < module.versionCode) return@withContext null
        ModuleUpdateMetadata(zipUrl = url(s.repo, "actions", "artifacts", a.id.toString(), "zip").toString(), version = inspected?.second?.version ?: "CI-${a.run}.${a.attempt}", changelog = "", versionCode = inspected?.second?.code ?: module.versionCode, actionsArtifact = a)
    }
    private val downloadGate = Mutex()
    private suspend fun download(a: ActionsArtifact, destination: File) {
        val official = url(a.source.repo, "actions", "artifacts", a.id.toString(), "zip")
        val nightly = "https://nightly.link/${a.source.repo}/actions/artifacts/${a.id}.zip".toHttpUrl()
        val credential = token()
        suspend fun fetch(start: okhttp3.HttpUrl, auth: String?) {
            var u = start
            repeat(6) { step ->
                check(u.isHttps && u.username.isEmpty() && u.password.isEmpty()) { "Unsafe artifact redirect" }
                val req = request(u, if (step == 0 && u.host == "api.github.com") auth else null).build()
                val response = if (step == 0 && u.host == "api.github.com") gate.withLock {
                    if (System.currentTimeMillis() < blockedUntil) throw RateLimited()
                    http.newCall(req).execute().also { limits(it) }
                } else http.newCall(req).execute()
                response.use { r ->
                    if (r.code in setOf(301, 302, 303, 307, 308)) { u = u.resolve(r.header("Location") ?: error("Missing redirect")) ?: error("Invalid redirect") }
                    else {
                        if (!r.isSuccessful) throw HttpError(r.code)
                        val body = r.body ?: error("Empty artifact")
                        require(body.contentLength() <= MAX_ARCHIVE) { "Artifact too large" }
                        body.byteStream().use { input -> destination.outputStream().use { copyLimited(input, it, MAX_ARCHIVE) } }
                        return
                    }
                }
            }
            error("Too many redirects")
        }
        try { fetch(official, credential) } catch (e: HttpError) {
            if (!a.publicRepo || !a.source.fallback || e.code !in setOf(401, 403, 404, 429)) throw e
            destination.delete(); fetch(nightly, null)
        } catch (e: RateLimited) {
            if (!a.publicRepo || !a.source.fallback) throw e
            destination.delete(); fetch(nightly, null)
        }
        if (a.digest.isNotBlank()) {
            require(a.digest.startsWith("sha256:") && sha256(destination).equals(a.digest.substringAfter(':'), true)) { "Artifact digest mismatch" }
        }
    }
    private fun stem(id: String, a: ActionsArtifact) = "${id}-${a.id}"
    private suspend fun prepared(id: String, a: ActionsArtifact): Pair<File, ModuleProperties> = downloadGate.withLock {
        require(id.matches(Regex("[a-zA-Z][a-zA-Z0-9._-]*")))
        check(source(id) == a.source) { "Update source changed; refresh" }
        val file = File(work, stem(id, a) + ".zip")
        val meta = File(work, stem(id, a) + ".json")
        if (file.isFile && meta.isFile) {
            val saved = JSONObject(meta.readText())
            if (saved.optString("hash") == sha256(file) && ActionsArtifact.read(saved.getJSONObject("artifact")) == a) {
                val props = ActionsArchive.inspect(file) ?: error("Invalid cached module")
                check(props.id == id); return@withLock file to props
            }
        }
        // Bound old files; never delete a just-prepared install during a normal refresh.
        work.listFiles()?.filter { it.isFile && System.currentTimeMillis() - it.lastModified() > 7 * 86400_000L }?.forEach { it.delete() }
        val temp = File(work, "tmp-${java.util.UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val outer = File(temp, "outer.zip"); download(a, outer)
            val selected = ActionsArchive.select(outer, temp, id, a.source.inner)
            ActionsArchive.verifyContents(selected)
            val props = ActionsArchive.inspect(selected) ?: error("Missing module.prop")
            check(props.id == id)
            selected.copyTo(file, overwrite = true)
            meta.writeText(JSONObject().put("id", id).put("hash", sha256(file)).put("code", props.code).put("version", props.version).put("artifact", a.json()).toString())
            file to props
        } finally { temp.deleteRecursively() }
    }
    data class Prepared(val uri: Uri, val version: String, val code: Int)
    suspend fun prepare(module: InstalledModule, a: ActionsArtifact): Prepared = withContext(Dispatchers.IO) {
        val (file, props) = prepared(module.id, a)
        Prepared(Uri.fromFile(file), props.version, props.code)
    }
    private fun localFile(uri: Uri): File? = if (uri.scheme == "file") uri.path?.let { File(it).canonicalFile }?.takeIf { it.parentFile == work.canonicalFile && it.extension == "zip" } else null
    // Called immediately before flashing, including when navigation was restored.
    fun verifyForFlash(uri: Uri, listModules: () -> String) {
        val file = localFile(uri) ?: return
        val meta = JSONObject(File(work, file.nameWithoutExtension + ".json").readText())
        val a = ActionsArtifact.read(meta.getJSONObject("artifact")); val id = meta.getString("id")
        check(source(id) == a.source && sha256(file) == meta.getString("hash")) { "CI update changed after confirmation" }
        val props = ActionsArchive.inspect(file) ?: error("Missing module.prop")
        check(props.id == id) { "Module ID mismatch" }
        val installed = objects(JSONArray(listModules())).singleOrNull { it.optString("id") == id } ?: error("Installed module no longer exists")
        val currentCode = installed.optString("versionCode").toIntOrNull() ?: error("Cannot determine installed module version")
        fun flag(name: String) = installed.optString(name).equals("true", true) || installed.optString(name) == "1"
        check(!flag("remove") && !flag("update") && props.code >= currentCode) { "Module changed or CI update would downgrade it; refresh" }
    }
    fun recordFlash(uri: Uri, moduleId: String?) {
        val file = localFile(uri)
        if (file == null) { if (moduleId != null) prefs.edit().remove("installed:$moduleId").commit(); return }
        val meta = JSONObject(File(work, file.nameWithoutExtension + ".json").readText())
        val id = meta.getString("id")
        check(prefs.edit().putString("installed:$id", meta.toString()).commit())
        // Leave the cache available to any remaining flash UI consumers; aged files are cleaned on later downloads.
    }
    fun clearBaseline(id: String) { prefs.edit().remove("installed:$id").commit() }
}

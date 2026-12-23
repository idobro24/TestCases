package com.example.testcases.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Проект с общим доступом: что показать на экране. */
data class SharedProject(
    val projectId: Long,
    val createdAt: Long,
    /** Почты приглашённых (без самой владелицы). */
    val members: List<String>,
    /** Время последней удачной синхронизации; 0 — ещё не было. */
    val syncedAt: Long,
    val error: String?
)

/** Проект, который есть на сервере, но не связан с проектом на этом устройстве. */
data class ServerProject(val remoteId: String, val name: String)

data class CloudState(
    /** Почта, с которой вошли; null — не вошли. */
    val email: String? = null,
    val shared: List<SharedProject> = emptyList(),
    val extra: List<ServerProject> = emptyList(),
    val busy: Boolean = false,
    /** Ошибка последнего действия. */
    val error: String? = null
) {
    fun find(project: Project?): SharedProject? =
        shared.firstOrNull { project != null && it.projectId == project.id && it.createdAt == project.createdAt }
}

/**
 * Синхронизация проектов с сервером.
 *
 * Содержание кейсов всегда идёт с этого устройства на сервер. Статусы и баги идут в обе стороны:
 * для каждого кейса помним последнее общее значение и по нему видим, где его изменили.
 * Если изменили с двух сторон сразу, остаётся более поздняя правка.
 */
object CloudSync {
    private const val PERIOD = 20_000L
    private const val FULL_PERIOD = 60 * 60 * 1000L
    private const val CHUNK = 150
    private const val MAX_BUG = 5000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _state = MutableStateFlow(CloudState())
    val state: StateFlow<CloudState> = _state.asStateFlow()

    private data class Result(val status: String, val hasBug: Boolean, val bugText: String)
    private class Entry(val hash: String, val result: Result, val updateTime: String)
    private class Link(
        val remoteId: String,
        val projectId: Long,
        val createdAt: Long,
        var members: List<String>,
        var projectHash: String = "",
        var cursor: String = "",
        var syncedAt: Long = 0,
        var entries: Map<Long, Entry> = emptyMap()
    ) {
        // Только в памяти
        var fullAt = 0L
        var error: String? = null
    }

    private var loaded = false
    private var email: String? = null
    private var uid = ""
    private var refreshToken = ""
    private var tokens: CloudTokens? = null
    private var links = mutableListOf<Link>()
    private var loop: Job? = null

    // ------------------------------------------------------------------ запуск

    /** Приложение на экране: синхронизируем сразу и затем каждые 20 секунд. */
    fun start(context: Context) {
        val app = context.applicationContext
        loop?.cancel()
        loop = scope.launch {
            while (isActive) {
                mutex.withLock {
                    load(app)
                    syncAll(app)
                }
                delay(PERIOD)
            }
        }
    }

    /** Приложение свернули: отправляем последние изменения и останавливаемся. */
    fun stop(context: Context) {
        val app = context.applicationContext
        loop?.cancel()
        loop = null
        scope.launch {
            mutex.withLock {
                load(app)
                syncAll(app)
            }
        }
    }

    // ------------------------------------------------------------------ действия с экрана

    fun signIn(context: Context, mail: String, password: String) = act(context) { app ->
        val t = CloudApi.signIn(mail.trim(), password)
        if (!CloudApi.isEmailVerified(t.idToken)) {
            throw CloudException("Почта ещё не подтверждена. Откройте ссылку из письма и войдите снова.")
        }
        if (uid != t.uid) links.clear()
        tokens = t
        uid = t.uid
        refreshToken = t.refreshToken
        email = mail.trim().lowercase()
        save(app)
        publish()
        loadExtra(app)
        syncAll(app)
    }

    fun signOut(context: Context) = act(context) { app ->
        tokens = null
        refreshToken = ""
        email = null
        save(app)
        _state.update { it.copy(extra = emptyList()) }
    }

    /** Открывает доступ к проекту: загружает его на сервер и приглашает [members]. */
    fun share(context: Context, project: Project, members: List<String>) = act(context) { app ->
        if (find(project) == null) {
            val link = Link(UUID.randomUUID().toString(), project.id, project.createdAt, clean(members))
            links.add(link)
            save(app)
            syncLink(app, link)
            link.error?.let { throw CloudException(it) }
        }
    }

    fun setMembers(context: Context, project: Project, members: List<String>) = act(context) { app ->
        val link = find(project) ?: return@act
        val before = link.members
        link.members = clean(members)
        save(app)
        syncLink(app, link)
        link.error?.let {
            // Не показываем список, которого нет на сервере
            link.members = before
            save(app)
            throw CloudException(it)
        }
    }

    fun syncNow(context: Context) = act(context) { app ->
        links.forEach { it.fullAt = 0 }
        syncAll(app)
        links.firstNotNullOfOrNull { it.error }?.let { throw CloudException(it) }
    }

    /** Закрывает доступ и удаляет проект с сервера. На устройстве всё остаётся. */
    fun unshare(context: Context, project: Project) = act(context) { app ->
        val link = find(project) ?: return@act
        // Сначала забираем последние результаты заказчика
        syncLink(app, link)
        link.error?.let { throw CloudException(it) }
        deleteRemote(link.remoteId)
        links.remove(link)
        save(app)
    }

    fun refreshExtra(context: Context) = act(context) { app -> if (email != null) loadExtra(app) }

    fun deleteExtra(context: Context, project: ServerProject) = act(context) { app ->
        deleteRemote(project.remoteId)
        loadExtra(app)
    }

    fun clearError() = _state.update { it.copy(error = null) }

    private fun act(context: Context, block: suspend (Context) -> Unit) {
        val app = context.applicationContext
        scope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val error = mutex.withLock {
                load(app)
                val result = runCatching { block(app) }
                publish()
                result.exceptionOrNull()?.let { describe(it) }
            }
            _state.update { it.copy(busy = false, error = error) }
        }
    }

    private fun describe(e: Throwable): String =
        if (e is CloudException) e.message.orEmpty() else "Не получилось: ${e.javaClass.simpleName} ${e.message.orEmpty()}"

    private fun find(project: Project): Link? =
        links.firstOrNull { it.projectId == project.id && it.createdAt == project.createdAt }

    private fun clean(members: List<String>) =
        members.map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != email }.distinct()

    // ------------------------------------------------------------------ сервер

    private fun token(): String {
        tokens?.let { if (it.expiresAt > System.currentTimeMillis()) return it.idToken }
        if (refreshToken.isEmpty()) throw CloudException("Войдите, чтобы синхронизировать проект.")
        val t = CloudApi.refresh(refreshToken)
        tokens = t
        refreshToken = t.refreshToken
        return t.idToken
    }

    private suspend fun loadExtra(app: Context) {
        // Проекта на устройстве больше нет — связь не нужна, копию на сервере предложим удалить
        val projects = AppDatabase.get(app).projects().getAll().map { it.id to it.createdAt }.toSet()
        if (links.removeAll { (it.projectId to it.createdAt) !in projects }) save(app)
        val known = links.map { it.remoteId }.toSet()
        val list = CloudApi.ownProjects(token(), uid)
            .filter { it.first !in known }
            .map { ServerProject(it.first, it.second) }
        _state.update { it.copy(extra = list) }
    }

    private fun deleteRemote(remoteId: String) {
        val token = token()
        // Кейсы удаляем раньше проекта: правила доступа проверяют по нему владельца
        CloudApi.cases(token, remoteId, null)
            .map { CloudApi.delete(CloudApi.casePath(remoteId, it.id)) }
            .chunked(CHUNK)
            .forEach { CloudApi.commit(token, it) }
        CloudApi.commit(token, listOf(CloudApi.delete(CloudApi.projectPath(remoteId))))
    }

    private suspend fun syncAll(app: Context) {
        if (email == null) return
        links.toList().forEach { syncLink(app, it) }
        publish()
    }

    private suspend fun syncLink(app: Context, link: Link) {
        try {
            val full = link.fullAt == 0L || System.currentTimeMillis() - link.fullAt > FULL_PERIOD
            try {
                syncOnce(app, link, full)
            } catch (e: CloudException) {
                // Пока мы готовили запись, кейс изменили на сервере: перечитываем всё и повторяем
                if (e.code !in setOf("FAILED_PRECONDITION", "ALREADY_EXISTS", "NOT_FOUND", "ABORTED")) throw e
                syncOnce(app, link, true)
            }
            link.error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            link.error = describe(e)
        }
    }

    private suspend fun syncOnce(app: Context, link: Link, full: Boolean) {
        val db = AppDatabase.get(app)
        // Проект удалили или восстановили другую копию: чужие данные на сервер не отправляем
        val project = db.projects().getAll()
            .firstOrNull { it.id == link.projectId && it.createdAt == link.createdAt } ?: return
        val me = email ?: return
        val token = token()
        val sections = db.sections().getByProject(project.id)
        val tabs = db.blocks().getAll().associate { it.id to it.name }

        // 1. Проект: название, разделы и список приглашённых
        val projectFields = mapOf(
            "owner" to CloudApi.text(uid),
            "name" to CloudApi.text(project.name),
            "members" to CloudApi.list((link.members + me).distinct().map { CloudApi.text(it) }),
            "sections" to CloudApi.list(
                sections.mapIndexed { i, s ->
                    CloudApi.map(
                        mapOf(
                            "id" to CloudApi.text(s.id.toString()),
                            "name" to CloudApi.text(s.name),
                            "order" to CloudApi.number(i),
                            "tab" to CloudApi.text(s.blockId?.let { tabs[it] }.orEmpty())
                        )
                    )
                }
            )
        )
        val projectHash = hash(
            listOf(uid, project.name, (link.members + me).joinToString(",")) +
                sections.flatMap { listOf(it.id.toString(), it.name, it.blockId?.let { b -> tabs[b] }.orEmpty()) }
        )
        if (projectHash != link.projectHash) {
            CloudApi.commit(token, listOf(CloudApi.write(CloudApi.projectPath(link.remoteId), projectFields)))
            link.projectHash = projectHash
            save(app)
        }

        // 2. Что изменилось на сервере
        val remote = CloudApi.cases(token, link.remoteId, if (full) null else link.cursor.ifEmpty { null })
        val remoteById = remote.associateBy { it.id }
        val cursor = (remote.map { it.updatedAt } + link.cursor)
            .filter { it.isNotEmpty() }
            .maxByOrNull { Instant.parse(it) }
            .orEmpty()

        // 3. Сравниваем с кейсами на устройстве
        val cases = db.dao().getByProject(project.id)
        val entries = HashMap<Long, Entry>()
        val writes = mutableListOf<Pair<Long?, JSONObject>>()
        val toLocal = mutableListOf<Triple<TestCase, Result, Long>>()

        for (c in cases) {
            val key = c.id.toString()
            val path = CloudApi.casePath(link.remoteId, key)
            val local = resultOf(c)
            val localHash = hash(contentOf(c))
            val r = remoteById[key]
            val known = link.entries[c.id]

            if (r == null && (known == null || full)) {
                writes += c.id to CloudApi.write(
                    path, contentFields(c, localHash) + resultFields(local) + ("updatedBy" to CloudApi.text(me)), create = true
                )
                entries[c.id] = Entry(localHash, local, "")
                continue
            }

            val server = if (r != null) Result(r.status, r.hasBug, r.bugText) else known!!.result
            val merged = when {
                server == local -> local
                server == known?.result -> local
                local == known?.result -> server
                else -> if (millis(r?.updatedAt) > c.updatedAt) server else local
            }
            if (merged != local) toLocal += Triple(c, merged, millis(r?.updatedAt))

            val serverHash = r?.contentHash ?: known!!.hash
            val version = r?.updateTime ?: known!!.updateTime
            val changed = LinkedHashMap<String, JSONObject>()
            if (serverHash != localHash) changed += contentFields(c, localHash)
            if (merged != server) changed += resultFields(merged)
            if (changed.isNotEmpty()) {
                changed["updatedBy"] = CloudApi.text(me)
                writes += c.id to CloudApi.write(path, changed, expected = version)
            }
            entries[c.id] = Entry(localHash, merged, version)
        }

        // Удалённые на устройстве кейсы убираем и с сервера
        val alive = cases.map { it.id.toString() }.toSet()
        (link.entries.keys.map { it.toString() } + remoteById.keys).distinct().filter { it !in alive }.forEach {
            writes += null to CloudApi.delete(CloudApi.casePath(link.remoteId, it))
        }

        // 4. Отправляем
        writes.chunked(CHUNK).forEach { part ->
            val versions = CloudApi.commit(token, part.map { it.second })
            part.forEachIndexed { i, (id, _) ->
                val e = id?.let { entries[it] }
                if (id != null && e != null) entries[id] = Entry(e.hash, e.result, versions[i])
            }
        }

        // 5. Применяем результаты заказчика. Если кейс успели поменять здесь, не трогаем: разберёмся в следующий раз
        if (toLocal.isNotEmpty()) {
            db.withTransaction {
                toLocal.forEach { (snapshot, result, time) ->
                    val now = db.dao().getById(snapshot.id)
                    if (now != null && resultOf(now) == resultOf(snapshot)) {
                        db.dao().update(
                            now.copy(
                                status = Status.entries.firstOrNull { it.name == result.status } ?: now.status,
                                hasBug = result.hasBug,
                                bugDescription = if (result.hasBug) result.bugText else now.bugDescription,
                                updatedAt = time
                            )
                        )
                    }
                }
            }
        }

        link.entries = entries
        link.cursor = cursor
        link.syncedAt = System.currentTimeMillis()
        if (full) link.fullAt = link.syncedAt
        save(app)
    }

    // ------------------------------------------------------------------ данные кейса

    private fun millis(time: String?): Long =
        if (time.isNullOrEmpty()) 0L else runCatching { Instant.parse(time).toEpochMilli() }.getOrDefault(0L)

    private fun resultOf(c: TestCase) =
        Result(c.status.name, c.hasBug, if (c.hasBug) c.bugDescription.take(MAX_BUG) else "")

    private fun contentOf(c: TestCase) = listOf(
        c.title, c.description, c.preconditions, c.steps, c.expectedResult,
        c.priority.name, c.number.toString(), c.sectionId?.toString().orEmpty()
    )

    private fun contentFields(c: TestCase, hash: String) = mapOf(
        "title" to CloudApi.text(c.title),
        "desc" to CloudApi.text(c.description),
        "pre" to CloudApi.text(c.preconditions),
        "steps" to CloudApi.list(c.stepList.map { CloudApi.text(it) }),
        "exp" to CloudApi.text(c.expectedResult),
        "priority" to CloudApi.number(c.priority.ordinal),
        "number" to CloudApi.number(c.number),
        "sectionId" to (c.sectionId?.let { CloudApi.text(it.toString()) } ?: CloudApi.empty()),
        "h" to CloudApi.text(hash)
    )

    private fun resultFields(r: Result) = mapOf(
        "status" to CloudApi.text(r.status),
        "hasBug" to CloudApi.flag(r.hasBug),
        "bugText" to CloudApi.text(r.bugText)
    )

    private fun hash(parts: List<String>): String =
        MessageDigest.getInstance("SHA-256")
            .digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ хранение

    private fun publish() {
        _state.update { s ->
            s.copy(
                email = email,
                shared = links.map { SharedProject(it.projectId, it.createdAt, it.members, it.syncedAt, it.error) }
            )
        }
    }

    // Папка noBackup не попадает в облачную копию Android: вход остаётся только на этом устройстве
    private fun file(app: Context) = File(app.noBackupFilesDir, "cloud.json")

    private fun load(app: Context) {
        if (loaded) return
        loaded = true
        try {
            val f = file(app)
            if (f.exists()) {
                val o = JSONObject(f.readText())
                email = o.optString("email", "").ifEmpty { null }
                uid = o.optString("uid", "")
                refreshToken = o.optString("refresh", "")
                val arr = o.optJSONArray("links") ?: JSONArray()
                links = (0 until arr.length()).map { linkFrom(arr.getJSONObject(it)) }.toMutableList()
            }
        } catch (e: Exception) {
            email = null
            links = mutableListOf()
        }
        publish()
    }

    private fun save(app: Context) {
        val o = JSONObject().put("email", email.orEmpty()).put("uid", uid).put("refresh", refreshToken)
        o.put("links", JSONArray().also { a -> links.forEach { a.put(linkTo(it)) } })
        val target = file(app)
        val temp = File(target.path + ".tmp")
        temp.writeText(o.toString())
        if (!temp.renameTo(target)) {
            target.writeText(o.toString())
            temp.delete()
        }
    }

    private fun linkTo(l: Link) = JSONObject()
        .put("remoteId", l.remoteId).put("projectId", l.projectId).put("createdAt", l.createdAt)
        .put("members", JSONArray().also { a -> l.members.forEach { a.put(it) } })
        .put("projectHash", l.projectHash).put("cursor", l.cursor).put("syncedAt", l.syncedAt)
        .put(
            "entries",
            JSONObject().also { o ->
                l.entries.forEach { (id, e) ->
                    o.put(
                        id.toString(),
                        JSONArray().put(e.hash).put(e.result.status).put(e.result.hasBug).put(e.result.bugText).put(e.updateTime)
                    )
                }
            }
        )

    private fun linkFrom(o: JSONObject): Link {
        val members = o.getJSONArray("members")
        val saved = o.getJSONObject("entries")
        val entries = HashMap<Long, Entry>()
        saved.keys().forEach { key ->
            val a = saved.getJSONArray(key)
            entries[key.toLong()] =
                Entry(a.getString(0), Result(a.getString(1), a.getBoolean(2), a.getString(3)), a.getString(4))
        }
        return Link(
            o.getString("remoteId"), o.getLong("projectId"), o.getLong("createdAt"),
            (0 until members.length()).map { members.getString(it) },
            o.getString("projectHash"), o.getString("cursor"), o.getLong("syncedAt"), entries
        )
    }
}

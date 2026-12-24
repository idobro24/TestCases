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
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Проект, который есть и здесь, и на сервере: что показать на экране. */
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

/** Похожие проекты на этом устройстве, с которыми можно соединить проект с сервера: проект и число совпавших кейсов. */
data class JoinOffer(val server: ServerProject, val caseCount: Int, val matches: List<Pair<Project, Int>>)

data class CloudState(
    /** Почта, с которой вошли; null — не вошли. */
    val email: String? = null,
    val shared: List<SharedProject> = emptyList(),
    val extra: List<ServerProject> = emptyList(),
    val offer: JoinOffer? = null,
    val busy: Boolean = false,
    /** Ошибка последнего действия. */
    val error: String? = null
) {
    fun find(project: Project?): SharedProject? =
        shared.firstOrNull { project != null && it.projectId == project.id && it.createdAt == project.createdAt }
}

/**
 * Синхронизация проектов с сервером. Тот же протокол в веб-версии (docs/index.html): менять нужно в обоих местах.
 *
 * Всё идёт в обе стороны: разделы, вкладки, кейсы, статусы и баги. Для каждого кейса помним, каким он был
 * при прошлой сверке, и по этому видим, на какой стороне его изменили. Если изменили с двух сторон сразу,
 * остаётся более поздняя правка. Удалённый кейс на сервере остаётся с пометкой del, чтобы об удалении узнали
 * все устройства. Скриншоты не передаются.
 *
 * Номер на сервере — место кейса в порядке, а не то, что показано: у вставленного кейса он может быть дробным.
 * Поэтому после удаления не нужно переписывать все кейсы, а показанные номера везде одинаковые.
 */
object CloudSync {
    private const val PERIOD = 5_000L
    private const val OTHERS_PERIOD = 60_000L
    private const val FULL_PERIOD = 60 * 60 * 1000L
    private const val CHUNK = 150
    private const val SMALL_CHUNK = 10
    private const val MAX_BUG = 5000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _state = MutableStateFlow(CloudState())
    val state: StateFlow<CloudState> = _state.asStateFlow()

    private data class Result(val status: String, val hasBug: Boolean, val bugText: String) {
        val untouched get() = status == Status.NOT_RUN.name && !hasBug
    }

    /** Вкладка или раздел; [tab] — вкладка раздела. */
    private data class Item(val id: String, val name: String, val tab: String? = null)

    private data class Content(
        val title: String, val description: String, val preconditions: String, val steps: List<String>,
        val expected: String, val priority: Int, val section: String?
    )

    /** Кейс при прошлой сверке. [content] и [result] — отпечатки; null — ещё не сверяли. */
    private class Entry(
        var local: Long,
        var content: String? = null,
        var result: String? = null,
        var place: Double? = null,
        var version: String = "",
        var deleted: Boolean = false
    )

    private class Link(
        val remoteId: String,
        val projectId: Long,
        val createdAt: Long,
        var members: List<String>,
        /** Проект уже создан на сервере. */
        var sent: Boolean = true,
        /** Нужно заново найти пары между кейсами здесь и на сервере. */
        var rematch: Boolean = false,
        /** Связь из прошлой версии приложения: id на сервере совпадают с id здесь. */
        var old: Boolean = false
    ) {
        var name: String? = null
        var tabs: List<Item> = emptyList()
        var sections: List<Item> = emptyList()
        var tabIds: MutableMap<String, Long> = HashMap()
        var sectionIds: MutableMap<String, Long> = HashMap()
        var entries: MutableMap<String, Entry> = HashMap()
        var cursor = ""
        var syncedAt = 0L

        // Только в памяти
        var fullAt = 0L
        var error: String? = null
    }

    private class Place(val case: TestCase, val remoteId: String, var place: Double?, val fresh: Boolean = false)
    private class Write(val json: () -> JSONObject, val done: (String) -> Unit)

    private var loaded = false
    private var email: String? = null
    private var uid = ""
    private var refreshToken = ""
    private var tokens: CloudTokens? = null
    private var links = mutableListOf<Link>()
    private var loop: Job? = null
    private var othersAt = 0L

    /** Сколько записей отправляем одним пакетом. */
    private var chunk = CHUNK

    // ------------------------------------------------------------------ запуск

    /** Приложение на экране: сверяем сразу, затем текущий проект каждые 5 секунд, остальные — раз в минуту. */
    fun start(context: Context) {
        val app = context.applicationContext
        loop?.cancel()
        othersAt = 0
        loop = scope.launch {
            while (isActive) {
                mutex.withLock {
                    load(app)
                    val all = System.currentTimeMillis() - othersAt > OTHERS_PERIOD
                    if (all) othersAt = System.currentTimeMillis()
                    syncAll(app, all)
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
                syncAll(app, true)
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
        syncAll(app, true)
    }

    fun signOut(context: Context) = act(context) { app ->
        tokens = null
        refreshToken = ""
        email = null
        save(app)
        _state.update { it.copy(extra = emptyList()) }
    }

    /** Загружает проект на сервер: он станет одинаковым на всех устройствах владелицы и откроется для [members]. */
    fun share(context: Context, project: Project, members: List<String> = emptyList()) = act(context) { app ->
        if (find(project) == null) {
            val link = Link(UUID.randomUUID().toString(), project.id, project.createdAt, clean(members), sent = false)
            links.add(link)
            save(app)
            syncLink(app, link)
            link.error?.let {
                if (!link.sent) {
                    links.remove(link)
                    save(app)
                }
                throw CloudException(it)
            }
        }
    }

    fun setMembers(context: Context, project: Project, members: List<String>) = act(context) { app ->
        val link = find(project) ?: return@act
        val list = clean(members)
        val all = (list + email.orEmpty()).map { CloudApi.text(it) }
        CloudApi.commit(
            token(), listOf(CloudApi.write(CloudApi.projectPath(link.remoteId), mapOf("members" to CloudApi.list(all))))
        )
        link.members = list
        save(app)
    }

    fun syncNow(context: Context) = act(context) { app ->
        links.forEach { it.fullAt = 0 }
        syncAll(app, true)
        links.firstNotNullOfOrNull { it.error }?.let { throw CloudException(it) }
    }

    /** Закрывает доступ и удаляет проект с сервера. На устройствах всё остаётся. */
    fun unshare(context: Context, project: Project) = act(context) { app ->
        val link = find(project) ?: return@act
        // Сначала забираем последние изменения с других устройств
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

    /** Подключает проект с сервера. Если здесь есть похожий, сначала предлагает соединить их ([CloudState.offer]). */
    fun connect(context: Context, server: ServerProject, onOpen: (Long) -> Unit) = act(context) { app ->
        val db = AppDatabase.get(app)
        val pd = CloudApi.project(token(), uid, server.remoteId) ?: throw CloudException("Этого проекта на сервере уже нет.")
        val remote = CloudApi.cases(token(), server.remoteId, null).filter { !it.flag("del") }
        val matches = db.projects().getAll().filter { find(it) == null }.mapNotNull { p ->
            val cases = db.dao().getByProject(p.id)
            val n = match(cases, db.sections().getByProject(p.id), remote, pd).size
            if (n > 0 || (cases.isNotEmpty() && low(p.name) == low(server.name))) p to n else null
        }.sortedByDescending { it.second }.take(3)
        if (matches.isEmpty()) {
            join(app, server, null, onOpen)
        } else {
            _state.update { it.copy(offer = JoinOffer(server, remote.size, matches)) }
        }
    }

    /** Ответ на предложение: соединить с проектом [into] или скачать отдельным (null). */
    fun connectTo(context: Context, server: ServerProject, into: Project?, onOpen: (Long) -> Unit) = act(context) { app ->
        _state.update { it.copy(offer = null) }
        join(app, server, into, onOpen)
    }

    fun cancelOffer() = _state.update { it.copy(offer = null) }

    private suspend fun join(app: Context, server: ServerProject, into: Project?, onOpen: (Long) -> Unit) {
        val db = AppDatabase.get(app)
        var project = into
        if (project == null) {
            val draft = Project(name = server.name)
            val all = db.projects().getAll()
            project = draft.copy(id = db.projects().insert(draft))
            // Пустой первый проект больше не нужен
            val first = all.singleOrNull()
            if (first != null && find(first) == null && db.dao().getByProject(first.id).isEmpty() &&
                db.sections().getByProject(first.id).isEmpty() && db.blocks().getAll().isEmpty()
            ) {
                db.projects().delete(first)
            }
        }
        val link = Link(server.remoteId, project.id, project.createdAt, emptyList(), rematch = into != null)
        links.add(link)
        save(app)
        withContext(Dispatchers.Main) { onOpen(project.id) }
        syncLink(app, link)
        loadExtra(app)
        link.error?.let { throw CloudException(it) }
    }

    /**
     * Данные заменили содержимым копии: сверяем проекты заново.
     * Ничего не удаляется ни здесь, ни на сервере, а одинаковые кейсы находят свою пару.
     */
    suspend fun relink(context: Context) {
        val app = context.applicationContext
        mutex.withLock {
            load(app)
            val projects = AppDatabase.get(app).projects().getAll().map { it.id to it.createdAt }.toSet()
            links.removeAll { (it.projectId to it.createdAt) !in projects }
            links.forEach { it.rematch = true }
            save(app)
            publish()
        }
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

    private fun low(text: String?) = text.orEmpty().trim().lowercase()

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
        // Проекта на устройстве больше нет — связь не нужна, копию на сервере можно подключить или удалить
        val projects = AppDatabase.get(app).projects().getAll().map { it.id to it.createdAt }.toSet()
        if (links.removeAll { (it.projectId to it.createdAt) !in projects }) save(app)
        val known = links.map { it.remoteId }.toSet()
        val list = CloudApi.ownProjects(token(), uid)
            .filter { it.id !in known }
            .map { ServerProject(it.id, it.text("name")) }
        _state.update { it.copy(extra = list) }
    }

    private fun deleteRemote(remoteId: String) {
        val token = token()
        val path = CloudApi.projectPath(remoteId)
        // Сначала предупреждаем другие устройства: иначе они приняли бы это за удаление кейсов или вернули их обратно
        CloudApi.commit(token, listOf(CloudApi.write(path, mapOf("closing" to CloudApi.flag(true)))))
        // Кейсы удаляем раньше проекта: правила доступа проверяют по нему владельца
        CloudApi.cases(token, remoteId, null)
            .map { CloudApi.delete(CloudApi.casePath(remoteId, it.id)) }
            .chunked(SMALL_CHUNK)
            .forEach { CloudApi.commit(token, it) }
        CloudApi.commit(token, listOf(CloudApi.delete(path)))
    }

    private suspend fun syncAll(app: Context, all: Boolean) {
        if (email == null) return
        val current = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getLong("project", 1L)
        links.toList().filter { all || it.projectId == current }.forEach { syncLink(app, it) }
        publish()
    }

    private suspend fun syncLink(app: Context, link: Link) {
        try {
            if (link.rematch) rematch(app, link)
            val full = link.old || link.fullAt == 0L || System.currentTimeMillis() - link.fullAt > FULL_PERIOD
            try {
                syncOnce(app, link, full)
            } catch (e: CloudException) {
                // Пока мы готовили запись, на сервере что-то изменилось: перечитываем всё и повторяем
                if (e.code !in setOf("FAILED_PRECONDITION", "ALREADY_EXISTS", "NOT_FOUND", "ABORTED")) throw e
                link.sent = true
                syncOnce(app, link, true)
            }
            link.error = null
        } catch (e: CancellationException) {
            // Прервали на середине: в памяти могли остаться несохранённые связи
            loaded = false
            throw e
        } catch (e: Exception) {
            link.error = describe(e)
        }
    }

    // ------------------------------------------------------------------ поиск пар

    /** Находит одинаковые кейсы: по времени создания и названию, затем по разделу и названию, затем по названию. */
    private fun match(
        cases: List<TestCase>, sections: List<Section>, remote: List<RemoteDoc>, project: RemoteDoc
    ): List<Pair<TestCase, RemoteDoc>> {
        val here = sections.associate { it.id to it.name }
        val there = project.list("sections").filterIsInstance<Map<*, *>>().associate { it["id"] to it["name"] as? String }
        val keys = listOf<Pair<(TestCase) -> String, (RemoteDoc) -> String>>(
            Pair({ c -> "${c.createdAt}|${low(c.title)}" }, { r -> "${r.number("made")?.toLong()}|${low(r.text("title"))}" }),
            Pair(
                { c -> low(c.sectionId?.let { here[it] }) + "|" + low(c.title) },
                { r -> low(there[r.fields["sectionId"]]) + "|" + low(r.text("title")) }
            ),
            Pair({ c -> low(c.title) }, { r -> low(r.text("title")) })
        )
        val pairs = mutableListOf<Pair<TestCase, RemoteDoc>>()
        val usedHere = HashSet<Long>()
        val usedThere = HashSet<String>()
        for ((mine, theirs) in keys) {
            val free = cases.filter { it.id !in usedHere }.groupByTo(HashMap(), mine).mapValues { ArrayDeque(it.value) }
            for (r in remote) {
                if (r.flag("del") || r.id in usedThere) continue
                val c = free[theirs(r)]?.removeFirstOrNull() ?: continue
                usedHere += c.id
                usedThere += r.id
                pairs += c to r
            }
        }
        return pairs
    }

    private suspend fun rematch(app: Context, link: Link) {
        val db = AppDatabase.get(app)
        val pd = CloudApi.project(token(), uid, link.remoteId) ?: return
        val remote = CloudApi.cases(token(), link.remoteId, null)
        val sections = db.sections().getByProject(link.projectId)
        val blocks = db.blocks().getAll().filter { it.projectId == link.projectId }
        link.name = null
        link.tabs = emptyList()
        link.sections = emptyList()
        link.tabIds = HashMap()
        link.sectionIds = HashMap()
        link.entries = HashMap()
        link.cursor = ""
        link.fullAt = 0
        link.old = false
        val (tabs, remoteSections) = structureOf(pd)
        for (t in tabs) {
            blocks.firstOrNull { low(it.name) == low(t.name) && it.id !in link.tabIds.values }?.let { link.tabIds[t.id] = it.id }
        }
        val tabNames = tabs.associate { it.id to low(it.name) }
        val blockNames = blocks.associate { it.id to low(it.name) }
        for (strict in listOf(true, false)) for (s in remoteSections) {
            if (s.id in link.sectionIds) continue
            sections.firstOrNull {
                low(it.name) == low(s.name) && it.id !in link.sectionIds.values &&
                    (!strict || it.blockId?.let { b -> blockNames[b] }.orEmpty() == s.tab?.let { t -> tabNames[t] }.orEmpty())
            }?.let { link.sectionIds[s.id] = it.id }
        }
        for ((c, r) in match(db.dao().getByProject(link.projectId), sections, remote, pd)) {
            link.entries[r.id] = Entry(c.id, place = r.number("number") ?: 0.0, version = r.version)
        }
        link.rematch = false
        save(app)
    }

    // ------------------------------------------------------------------ сверка

    /** Вкладки и разделы проекта на сервере по порядку. Прошлая версия хранила у раздела только название вкладки. */
    private fun structureOf(d: RemoteDoc): Pair<List<Item>, List<Item>> {
        val raw = d.list("sections").filterIsInstance<Map<*, *>>().sortedBy { it["order"] as? Double ?: 0.0 }
        val isOld = (d.number("v") ?: 0.0) < 2
        val tabs = if (isOld) {
            raw.mapNotNull { (it["tab"] as? String)?.ifEmpty { null } }.distinct().map { Item("t-$it", it) }
        } else {
            d.list("tabs").filterIsInstance<Map<*, *>>().map { Item(it["id"] as String, it["name"] as? String ?: "") }
        }
        return tabs to raw.map {
            val tab = if (isOld) (it["tab"] as? String)?.ifEmpty { null }?.let { n -> "t-$n" } else it["tabId"] as? String
            Item(it["id"] as String, it["name"] as? String ?: "", tab)
        }
    }

    /** Слияние списков: [base] — было при прошлой сверке, [local] — здесь, [remote] — на сервере. */
    private fun merge(base: List<Item>, local: List<Item>, remote: List<Item>): List<Item> {
        val b = base.associateBy { it.id }
        val l = local.associateBy { it.id }
        val r = remote.associateBy { it.id }
        val moved = base.map { it.id }.filter { it in l } != local.map { it.id }.filter { it in b }
        val order = if (moved) local + remote else remote + local
        return order.map { it.id }.distinct()
            .filter { it !in b || (it in l && it in r) }
            .map { id ->
                val mine = l[id]
                val theirs = r[id]
                when {
                    theirs == null -> mine!!
                    mine == null -> theirs
                    id in b && mine != b[id] -> mine
                    else -> theirs
                }
            }
    }

    private fun newId() = UUID.randomUUID().toString()

    /**
     * Одна сверка. Сначала забираем чужие изменения, потом отправляем свои:
     * если отправка не прошла, она повторится в следующий раз.
     */
    private suspend fun syncOnce(app: Context, link: Link, full: Boolean) {
        val db = AppDatabase.get(app)
        val me = email ?: return
        val token = token()
        // Проект удалили или восстановили другую копию: чужие данные на сервер не отправляем
        suspend fun project() = db.projects().getAll().firstOrNull { it.id == link.projectId && it.createdAt == link.createdAt }
        if (project() == null) return

        var pd = if (link.sent) CloudApi.project(token, uid, link.remoteId) else null
        if (link.sent && (pd == null || pd.flag("closing"))) {
            // Доступ закрыли на другом устройстве: здесь всё остаётся
            links.remove(link)
            save(app)
            return
        }
        val remote = if (link.sent) CloudApi.cases(token, link.remoteId, if (full) null else link.cursor.ifEmpty { null }) else emptyList()
        // Кейсы читаем позже проекта, и в них может оказаться раздел, созданный в этот промежуток
        val knownSections = (pd?.let { structureOf(it).second }.orEmpty() + link.sections).map { it.id }.toSet()
        if (remote.any { !it.flag("del") && (it.fields["sectionId"] as? String).let { s -> s != null && s !in knownSections } }) {
            pd = CloudApi.project(token, uid, link.remoteId) ?: pd
        }

        val writes = mutableListOf<Write>()
        try {
            db.withTransaction {
                val p = project() ?: return@withTransaction
                apply(db, link, p, pd, remote, full, me, writes)
            }
        } catch (e: Exception) {
            // База откатилась, связи в памяти уже изменены: возвращаемся к сохранённым
            loaded = false
            load(app)
            throw e
        }
        if (pd != null) {
            link.members = pd.list("members").filterIsInstance<String>().filter { it != me }
        }
        link.cursor = (remote.map { it.text("updatedAt") } + link.cursor).filter { it.isNotEmpty() }
            .maxByOrNull { Instant.parse(it) }.orEmpty()
        if (writes.isNotEmpty() || remote.isNotEmpty()) save(app)

        // Новый проект отправляем отдельно: правила доступа к кейсам смотрят на уже сохранённый проект
        val first = if (link.sent) 0 else 1
        val parts = ArrayDeque((listOf(writes.take(first)) + writes.drop(first).chunked(chunk)).filter { it.isNotEmpty() })
        while (parts.isNotEmpty()) {
            val part = parts.removeFirst()
            val versions = try {
                CloudApi.commit(token, part.map { it.json() })
            } catch (e: CloudException) {
                // Правила разрешают не больше 20 обращений к проекту на пакет: делим на маленькие
                if (e.code != "PERMISSION_DENIED" || part.size <= SMALL_CHUNK) throw e
                chunk = SMALL_CHUNK
                val rest = part + parts.flatten()
                parts.clear()
                parts.addAll(rest.chunked(chunk))
                continue
            }
            part.forEachIndexed { i, w -> w.done(versions[i]) }
            save(app)
        }
        if (link.old) {
            link.old = false
            save(app)
        }
        link.syncedAt = System.currentTimeMillis()
        if (full) link.fullAt = link.syncedAt
    }

    private suspend fun apply(
        db: AppDatabase, link: Link, p: Project, pd: RemoteDoc?, remote: List<RemoteDoc>, full: Boolean, me: String,
        writes: MutableList<Write>
    ) {
        val dao = db.dao()
        val now = System.currentTimeMillis()
        val blocks = db.blocks().getAll().filter { it.projectId == p.id }
        val sections = db.sections().getByProject(p.id)
        val (remoteTabs, remoteSections) = pd?.let { structureOf(it) } ?: (emptyList<Item>() to emptyList())

        if (link.old && pd != null) {
            // Прошлая версия: id разделов на сервере такие же, как здесь; что было при прошлой сверке, то на сервере и лежит
            sections.forEach { link.sectionIds[it.id.toString()] = it.id }
            remoteTabs.forEach { t -> blocks.firstOrNull { it.name == t.name }?.let { link.tabIds[t.id] = it.id } }
            link.name = pd.text("name")
            link.tabs = remoteTabs
            link.sections = remoteSections
        }

        // 1. Название, вкладки и разделы
        link.tabIds.values.retainAll(blocks.map { it.id }.toSet())
        link.sectionIds.values.retainAll(sections.map { it.id }.toSet())
        val tabKey = link.tabIds.entries.associateTo(HashMap()) { it.value to it.key }
        val sectionKey = link.sectionIds.entries.associateTo(HashMap()) { it.value to it.key }
        val localTabs = blocks.map { b ->
            Item(tabKey.getOrPut(b.id) { newId().also { link.tabIds[it] = b.id } }, b.name)
        }
        val localSections = sections.map { s ->
            Item(
                sectionKey.getOrPut(s.id) { newId().also { link.sectionIds[it] = s.id } },
                s.name, s.blockId?.let { tabKey[it] }
            )
        }
        val tabs = if (pd == null) localTabs else merge(link.tabs, localTabs, remoteTabs)
        val tabSet = tabs.map { it.id }.toSet()
        val allSections = (if (pd == null) localSections else merge(link.sections, localSections, remoteSections))
            .map { if (it.tab in tabSet) it else it.copy(tab = null) }
        val sectionSet = allSections.map { it.id }.toSet()
        val name = if (pd == null || (link.name != null && p.name != link.name)) p.name else pd.text("name")

        if (name != p.name) db.projects().update(p.copy(name = name))
        if (tabs != localTabs) {
            val byId = blocks.associateBy { it.id }
            blocks.filter { tabKey[it.id] !in tabSet }.forEach { db.blocks().delete(it) }
            tabs.forEachIndexed { i, t ->
                val b = link.tabIds[t.id]?.let { byId[it] }
                if (b == null) {
                    link.tabIds[t.id] = db.blocks().insert(Block(projectId = p.id, name = t.name, sortOrder = i + 1))
                } else {
                    db.blocks().update(b.copy(name = t.name, sortOrder = i + 1))
                }
            }
        }
        // Содержание кейсов снимаем до удаления разделов
        val cases = dao.getByProject(p.id).associateByTo(LinkedHashMap()) { it.id }
        val before = cases.mapValues { (_, c) -> contentOf(c, c.sectionId?.let { sectionKey[it] }) }
        if (allSections != localSections) {
            val byId = sections.associateBy { it.id }
            sections.filter { sectionKey[it.id] !in sectionSet }.forEach { db.sections().delete(it) }
            allSections.forEachIndexed { i, t ->
                val s = link.sectionIds[t.id]?.let { byId[it] }
                val block = t.tab?.let { link.tabIds[it] }
                if (s == null) {
                    link.sectionIds[t.id] =
                        db.sections().insert(Section(name = t.name, sortOrder = i + 1, projectId = p.id, blockId = block))
                } else {
                    db.sections().update(s.copy(name = t.name, sortOrder = i + 1, blockId = block))
                }
            }
        }
        val aliveSections = db.sections().getByProject(p.id).map { it.id }.toSet()
        // Правки копим здесь и записываем в базу в конце
        val changed = HashMap<Long, TestCase>()
        fun current(c: TestCase) = changed[c.id] ?: c
        cases.values.forEach { c ->
            if (c.sectionId != null && c.sectionId !in aliveSections) changed[c.id] = c.copy(sectionId = null)
        }

        if (pd != null) {
            link.name = pd.text("name")
            link.tabs = remoteTabs
            link.sections = remoteSections
        }
        val sameStructure = pd != null && (pd.number("v") ?: 0.0) >= 2 && name == pd.text("name") &&
            tabs == remoteTabs && allSections == remoteSections
        if (!sameStructure) {
            val tabNames = tabs.associate { it.id to it.name }
            val fields = linkedMapOf(
                "name" to CloudApi.text(name),
                "v" to CloudApi.number(2),
                "tabs" to CloudApi.list(tabs.mapIndexed { i, t ->
                    CloudApi.map(mapOf("id" to CloudApi.text(t.id), "name" to CloudApi.text(t.name), "order" to CloudApi.number(i)))
                }),
                "sections" to CloudApi.list(allSections.mapIndexed { i, s ->
                    CloudApi.map(
                        mapOf(
                            "id" to CloudApi.text(s.id),
                            "name" to CloudApi.text(s.name),
                            "order" to CloudApi.number(i),
                            // Название вкладки читает страница заказчика
                            "tab" to CloudApi.text(s.tab?.let { tabNames[it] }.orEmpty()),
                            "tabId" to (s.tab?.let { CloudApi.text(it) } ?: CloudApi.empty())
                        )
                    )
                })
            )
            if (pd == null) {
                fields["owner"] = CloudApi.text(uid)
                fields["members"] = CloudApi.list((link.members + me).distinct().map { CloudApi.text(it) })
            }
            writes += Write({
                CloudApi.write(CloudApi.projectPath(link.remoteId), fields, expected = pd?.version, create = pd == null)
            }) {
                link.sent = true
                link.name = name
                link.tabs = tabs
                link.sections = allSections
            }
        }

        // 2. Новое и удалённое на сервере
        val remoteById = remote.associateBy { it.id }
        val paired = link.entries.entries.associateTo(HashMap()) { it.value.local to it.key }
        val places = mutableListOf<Place>()
        fun known(r: RemoteDoc) = contentOf(r).let { if (it.section in sectionSet) it else it.copy(section = null) }
        val adopted = HashSet<Long>()
        for (r in remote) {
            val e = link.entries[r.id]
            if (r.flag("del")) {
                if (e != null) {
                    val c = cases[e.local]
                    if (!e.deleted && c != null) {
                        dao.delete(c)
                        cases.remove(c.id)
                        changed.remove(c.id)
                    }
                    e.deleted = e.deleted || c != null
                    if (c == null) e.deleted = true
                    e.version = r.version
                }
                continue
            }
            if (e != null && (!e.deleted || e.local in cases)) continue
            val content = known(r)
            val result = resultOf(r)
            val place = r.number("number") ?: 0.0
            val made = r.number("made")?.toLong()
            // Прошлая сверка могла оборваться на полпути: тогда кейс уже лежит здесь, но без пары
            val c = cases.values.firstOrNull {
                it.id !in paired && it.id !in adopted && it.createdAt == made && it.title == content.title
            }
            if (c != null) {
                adopted += c.id
                places += Place(c, r.id, place)
                link.entries[r.id] = Entry(c.id, hash(content), hash(result), place, r.version)
            } else {
                val time = made ?: now
                val draft = with(result, with(content, TestCase(title = "", projectId = p.id, createdAt = time), link))
                    .copy(updatedAt = r.number("at")?.toLong() ?: now)
                val saved = draft.copy(id = dao.insert(draft))
                places += Place(saved, r.id, place, fresh = true)
                link.entries[r.id] = Entry(saved.id, hash(content), hash(result), place, r.version)
            }
        }

        // 3. Кейсы, которые есть здесь
        for (c in cases.values) {
            if (c.id in adopted) continue
            val id = paired[c.id] ?: newId().also { link.entries[it] = Entry(c.id) }
            val e = link.entries.getValue(id)
            val r = remoteById[id]
            val path = CloudApi.casePath(link.remoteId, id)
            val content = before.getValue(c.id).let { if (it.section in sectionSet) it else it.copy(section = null) }
            val result = resultOf(c)
            val localContent = hash(content)
            val localResult = hash(result)

            if (r?.flag("del") == true || e.deleted || (r == null && (full || e.version.isEmpty()))) {
                // На сервере кейса нет, или здесь вернули удалённый
                if (r == null && full) e.version = ""
                e.deleted = false
                val place = Place(c, id, e.place)
                places += place
                writes += Write({
                    val fields = contentFields(content) + resultFields(result) + mapOf(
                        "number" to CloudApi.number(place.place ?: 0.0),
                        "at" to CloudApi.number(c.updatedAt),
                        "made" to CloudApi.number(c.createdAt),
                        "del" to CloudApi.flag(false),
                        "updatedBy" to CloudApi.text(me)
                    )
                    CloudApi.write(path, fields, expected = e.version.ifEmpty { null }, create = e.version.isEmpty())
                }) { version ->
                    e.content = localContent
                    e.result = localResult
                    e.place = place.place
                    e.version = version
                }
                continue
            }

            places += Place(c, id, if (r != null) r.number("number") ?: 0.0 else e.place)
            if (r == null && e.content == localContent && e.result == localResult) continue

            val theirContent = r?.let { known(it) }
            val theirResult = r?.let { resultOf(it) }
            val serverContent = theirContent?.let { hash(it) } ?: e.content
            val serverResult = theirResult?.let { hash(it) } ?: e.result
            val editedAt = r?.number("at")?.toLong() ?: 0L
            // Заказчик время правки не пишет, его берём у сервера
            val resultAt = if (r != null && r.text("updatedBy") != me) millis(r.text("updatedAt")) else editedAt
            val fields = LinkedHashMap<String, JSONObject>()
            var sendContent = r != null && r.number("at") == null
            var sendResult = false
            var fresh = current(c)

            if (localContent != serverContent) {
                val take = when {
                    theirContent == null -> false
                    e.content == null -> editedAt > c.updatedAt
                    localContent == e.content -> true
                    serverContent == e.content -> false
                    else -> editedAt > c.updatedAt
                }
                if (take) {
                    fresh = with(theirContent!!, fresh, link).copy(updatedAt = maxOf(fresh.updatedAt, editedAt))
                    sendContent = false
                } else {
                    sendContent = true
                }
            }
            if (localResult != serverResult) {
                val take = when {
                    theirResult == null -> false
                    e.result == null -> result.untouched || (!theirResult.untouched && resultAt > c.updatedAt)
                    localResult == e.result -> true
                    serverResult == e.result -> false
                    else -> resultAt > c.updatedAt
                }
                if (take) {
                    fresh = with(theirResult!!, fresh).copy(updatedAt = maxOf(fresh.updatedAt, resultAt))
                } else {
                    sendResult = true
                }
            }
            if (fresh != current(c)) changed[c.id] = fresh
            if (r != null) {
                e.content = serverContent
                e.result = serverResult
                e.place = r.number("number") ?: 0.0
                e.version = r.version
            }
            if (sendContent) {
                fields += contentFields(content)
                fields["made"] = CloudApi.number(c.createdAt)
            }
            if (sendResult) fields += resultFields(result)
            if (fields.isNotEmpty()) {
                fields["at"] = CloudApi.number(fresh.updatedAt)
                fields["updatedBy"] = CloudApi.text(me)
                writes += Write({ CloudApi.write(path, fields, expected = e.version) }) { version ->
                    if (sendContent) e.content = localContent
                    if (sendResult) e.result = localResult
                    e.version = version
                }
            }
        }

        // 4. Удалённые здесь
        val alive = cases.keys + places.map { it.case.id }
        link.entries.entries.toList().forEach { (id, e) ->
            if (e.deleted || e.local in alive) return@forEach
            if (e.version.isEmpty()) {
                link.entries.remove(id)
            } else {
                writes += Write({
                    CloudApi.write(
                        CloudApi.casePath(link.remoteId, id),
                        mapOf("del" to CloudApi.flag(true), "at" to CloudApi.number(now), "updatedBy" to CloudApi.text(me)),
                        expected = e.version
                    )
                }) { version ->
                    e.deleted = true
                    e.version = version
                }
            }
        }

        // 5. Правки и номера подряд
        changed.values.forEach { dao.update(it) }
        arrange(places).forEachIndexed { i, x -> if (x.case.number != i + 1) dao.setNumber(x.case.id, i + 1) }
    }

    /** Порядок кейсов по серверу; новые здесь встают после своего соседа и получают место между ним и следующим. */
    private fun arrange(items: List<Place>): List<Place> {
        val list = items.filter { it.place != null }
            .sortedWith(compareBy({ it.place }, { it.case.createdAt }, { it.remoteId })).toMutableList()
        val order = compareBy<Place>({ it.case.number }, { it.case.id })
        val local = list.filterTo(mutableListOf()) { !it.fresh }
        for (n in items.filter { it.place == null }.sortedWith(order)) {
            val previous = local.filter { order.compare(it, n) < 0 }.maxWithOrNull(order)
            val last = local.none { order.compare(it, n) > 0 }
            val i = if (last) list.size else if (previous == null) 0 else list.indexOf(previous) + 1
            val a = list.getOrNull(i - 1)?.place
            val b = list.getOrNull(i)?.place
            n.place = when {
                a == null && b == null -> 1.0
                a == null -> b!! - 1
                b == null -> Math.floor(a) + 1
                else -> (a + b) / 2
            }
            list.add(i, n)
            local.add(n)
        }
        return list
    }

    // ------------------------------------------------------------------ данные кейса

    private fun millis(time: String?): Long =
        if (time.isNullOrEmpty()) 0L else runCatching { Instant.parse(time).toEpochMilli() }.getOrDefault(0L)

    private fun resultOf(c: TestCase) =
        Result(c.status.name, c.hasBug, if (c.hasBug) c.bugDescription.take(MAX_BUG) else "")

    private fun resultOf(r: RemoteDoc): Result {
        val status = r.text("status").takeIf { s -> Status.entries.any { it.name == s } } ?: Status.NOT_RUN.name
        return Result(status, r.flag("hasBug"), if (r.flag("hasBug")) r.text("bugText") else "")
    }

    private fun contentOf(c: TestCase, section: String?) = Content(
        c.title, c.description, c.preconditions, c.stepList.filter { it.isNotEmpty() }, c.expectedResult, c.priority.ordinal, section
    )

    private fun contentOf(r: RemoteDoc) = Content(
        r.text("title"), r.text("desc"), r.text("pre"),
        r.list("steps").filterIsInstance<String>().filter { it.isNotEmpty() },
        r.text("exp"),
        (r.number("priority")?.toInt() ?: 1).coerceIn(0, Priority.entries.size - 1),
        (r.fields["sectionId"] as? String)?.ifEmpty { null }
    )

    private fun with(o: Content, c: TestCase, link: Link) = c.copy(
        title = o.title,
        description = o.description,
        preconditions = o.preconditions,
        steps = o.steps.joinToString(TestCase.STEP_SEP),
        expectedResult = o.expected,
        priority = Priority.entries[o.priority],
        sectionId = o.section?.let { link.sectionIds[it] }
    )

    private fun with(o: Result, c: TestCase) = c.copy(
        status = Status.valueOf(o.status),
        hasBug = o.hasBug,
        bugDescription = if (o.hasBug) o.bugText else c.bugDescription
    )

    private fun contentFields(o: Content) = mapOf(
        "title" to CloudApi.text(o.title),
        "desc" to CloudApi.text(o.description),
        "pre" to CloudApi.text(o.preconditions),
        "steps" to CloudApi.list(o.steps.map { CloudApi.text(it) }),
        "exp" to CloudApi.text(o.expected),
        "priority" to CloudApi.number(o.priority),
        "sectionId" to (o.section?.let { CloudApi.text(it) } ?: CloudApi.empty())
    )

    private fun resultFields(r: Result) = mapOf(
        "status" to CloudApi.text(r.status),
        "hasBug" to CloudApi.flag(r.hasBug),
        "bugText" to CloudApi.text(r.bugText)
    )

    private fun hash(o: Content) = hash(
        listOf(o.title, o.description, o.preconditions, o.expected, o.priority.toString(), o.section.orEmpty()) + o.steps
    )

    private fun hash(o: Result) = hash(listOf(o.status, o.hasBug.toString(), o.bugText))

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
        .put("v", 2)
        .put("remoteId", l.remoteId).put("projectId", l.projectId).put("createdAt", l.createdAt)
        .put("members", JSONArray(l.members))
        .put("sent", l.sent).put("rematch", l.rematch).put("old", l.old)
        .put("name", l.name ?: JSONObject.NULL)
        .put("tabs", itemsTo(l.tabs)).put("sections", itemsTo(l.sections))
        .put("tabIds", idsTo(l.tabIds)).put("sectionIds", idsTo(l.sectionIds))
        .put("cursor", l.cursor).put("syncedAt", l.syncedAt)
        .put(
            "entries",
            JSONObject().also { o ->
                l.entries.forEach { (id, e) ->
                    o.put(
                        id,
                        JSONArray().put(e.local).put(e.content ?: JSONObject.NULL).put(e.result ?: JSONObject.NULL)
                            .put(e.place ?: JSONObject.NULL).put(e.version).put(e.deleted)
                    )
                }
            }
        )

    private fun itemsTo(items: List<Item>) = JSONArray().also { a ->
        items.forEach { a.put(JSONArray().put(it.id).put(it.name).put(it.tab ?: JSONObject.NULL)) }
    }

    private fun itemsFrom(a: JSONArray) = (0 until a.length()).map {
        val x = a.getJSONArray(it)
        Item(x.getString(0), x.getString(1), if (x.isNull(2)) null else x.getString(2))
    }

    private fun idsTo(ids: Map<String, Long>) = JSONObject().also { o -> ids.forEach { (k, v) -> o.put(k, v) } }

    private fun idsFrom(o: JSONObject): MutableMap<String, Long> {
        val out = HashMap<String, Long>()
        o.keys().forEach { out[it] = o.getLong(it) }
        return out
    }

    private fun linkFrom(o: JSONObject): Link {
        val members = o.getJSONArray("members")
        val isOld = o.optInt("v", 1) < 2
        val link = Link(
            o.getString("remoteId"), o.getLong("projectId"), o.getLong("createdAt"),
            (0 until members.length()).map { members.getString(it) },
            sent = o.optBoolean("sent", true), rematch = o.optBoolean("rematch", false), old = isOld || o.optBoolean("old", false)
        )
        val saved = o.getJSONObject("entries")
        if (isOld) {
            // Прошлая версия приложения: [отпечаток, статус, баг, описание, версия], id совпадает с id здесь
            saved.keys().forEach { key ->
                val a = saved.getJSONArray(key)
                val result = Result(a.getString(1), a.getBoolean(2), a.getString(3))
                link.entries[key] = Entry(key.toLong(), null, hash(result), null, a.getString(4))
            }
            return link
        }
        saved.keys().forEach { key ->
            val a = saved.getJSONArray(key)
            link.entries[key] = Entry(
                a.getLong(0), if (a.isNull(1)) null else a.getString(1), if (a.isNull(2)) null else a.getString(2),
                if (a.isNull(3)) null else a.getDouble(3), a.getString(4), a.getBoolean(5)
            )
        }
        link.name = if (o.isNull("name")) null else o.getString("name")
        link.tabs = itemsFrom(o.getJSONArray("tabs"))
        link.sections = itemsFrom(o.getJSONArray("sections"))
        link.tabIds = idsFrom(o.getJSONObject("tabIds"))
        link.sectionIds = idsFrom(o.getJSONObject("sectionIds"))
        link.cursor = o.getString("cursor")
        link.syncedAt = o.getLong("syncedAt")
        return link
    }
}

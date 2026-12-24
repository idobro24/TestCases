package com.example.testcases

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.testcases.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.URL

/** Прошлая версия приложения открыла проект заказчику, потом поставили новую. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpgradeTest {
    @Test fun upgrade() {
        val app: Context = ApplicationProvider.getApplicationContext()
        CloudApi.authUrl = "http://localhost:8300/v1"; CloudApi.tokenUrl = "http://localhost:8300/v1"; CloudApi.storeUrl = "http://localhost:8300/v1"
        URL("http://localhost:8300/reset").readText()
        val db = AppDatabase.get(app); val me = "i.dobro24@gmail.com"; val tok = "T:$me"
        val (tab, sec) = runBlocking {
            val b = db.blocks().insert(Block(name = "iOS")); val s = db.sections().insert(Section(name = "Вход", blockId = b))
            (1..4).forEach { db.dao().insert(TestCase(title = "К$it", steps = "а\u001Fб", sectionId = if (it < 3) s else null, number = it, createdAt = 5)) }
            b to s
        }
        val cases = runBlocking { db.dao().getByProject(1) }; val p = runBlocking { db.projects().getAll().single() }
        val t = CloudApi
        t.commit(tok, listOf(t.write(t.projectPath("old"), mapOf("owner" to t.text("u-$me"), "name" to t.text(p.name), "members" to t.list(listOf(t.text("client@mail.ru"), t.text(me))),
            "sections" to t.list(listOf(t.map(mapOf("id" to t.text("$sec"), "name" to t.text("Вход"), "order" to t.number(0), "tab" to t.text("iOS")))))), create = true)))
        val v = t.commit(tok, cases.map { c -> t.write(t.casePath("old", "${c.id}"), mapOf("title" to t.text(c.title), "desc" to t.text(""), "pre" to t.text(""), "steps" to t.list(c.stepList.map { t.text(it) }), "exp" to t.text(""),
            "priority" to t.number(1), "number" to t.number(c.number), "sectionId" to (c.sectionId?.let { t.text("$it") } ?: t.empty()), "h" to t.text("x"), "status" to t.text("NOT_RUN"), "hasBug" to t.flag(false), "bugText" to t.text(""), "updatedBy" to t.text(me)), create = true) })
        val entries = cases.mapIndexed { i, c -> "\"${c.id}\":[\"x\",\"NOT_RUN\",false,\"\",\"${v[i]}\"]" }.joinToString(",")
        File(app.noBackupFilesDir, "cloud.json").writeText("""{"email":"$me","uid":"u-$me","refresh":"R:$me","links":[{"remoteId":"old","projectId":1,"createdAt":${p.createdAt},"members":["client@mail.ru"],"projectHash":"z","cursor":"","syncedAt":1,"entries":{$entries}}]}""")
        // Пока новую версию ставили: заказчик поставил статус, а на планшете поправили текст и добавили кейс
        t.commit("T:client@mail.ru", listOf(t.write(t.casePath("old", "${cases[1].id}"), mapOf("status" to t.text("FAILED"), "hasBug" to t.flag(true), "bugText" to t.text("не то"), "updatedBy" to t.text("client@mail.ru")))))
        runBlocking { db.dao().update(cases[0].copy(title = "Поправлен", updatedAt = System.currentTimeMillis())); db.dao().insert(TestCase(title = "К5", number = 5)) }
        CloudSync.syncNow(app); Thread.sleep(400); while (CloudSync.state.value.busy) Thread.sleep(50)
        assertEquals(null, CloudSync.state.value.error)
        val l = runBlocking { db.dao().getByProject(1) }
        assertEquals(listOf("Поправлен", "К2", "К3", "К4", "К5"), l.map { it.title }); assertEquals(Status.FAILED, l[1].status); assertEquals("не то", l[1].bugDescription)
        val doc = t.project(tok, "u-$me", "old")!!; assertEquals(2.0, doc.number("v")); assertEquals(listOf("client@mail.ru", me), doc.list("members"))
        val remote = t.cases(tok, "old", null); assertEquals(5, remote.size); assertTrue(remote.all { it.number("at") != null && it.number("made") != null })
        assertEquals("Поправлен", remote.first { it.id == "${cases[0].id}" }.text("title")); assertEquals("FAILED", remote.first { it.id == "${cases[1].id}" }.text("status"))
        val before = t.cases(tok, "old", null).map { it.version }
        CloudSync.syncNow(app); Thread.sleep(400); while (CloudSync.state.value.busy) Thread.sleep(50)
        assertEquals(before, t.cases(tok, "old", null).map { it.version })
        // Айфон подключается к этому проекту
        val x = ProcessBuilder("python3", "../synctest/web.py", "connect").redirectErrorStream(true)
        File("/tmp/webdev").deleteRecursively()
        val out = x.start().inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(out, "Поправлен" in out && "не то" in out && "К5" in out && "[\"Вход\",\"iOS\"]" in out)
        println("OK upgrade")
    }
}

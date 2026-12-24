package com.example.testcases

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.testcases.data.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SyncTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val db get() = AppDatabase.get(app)

    private fun web(vararg args: String): String {
        val p = ProcessBuilder("python3", "../synctest/web.py", *args).redirectError(File("/tmp/web.err")).start()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        if (p.waitFor() != 0) throw AssertionError("web ${args[0]}: " + File("/tmp/web.err").readText().takeLast(3000))
        return JSONObject(out).toString()
    }

    private fun act(f: () -> Unit) = runBlocking {
        f()
        // Действие выполняется в фоне: ждём, пока закончится
        Thread.sleep(150)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        withTimeout(60_000) {
            while (CloudSync.state.value.busy) { Thread.sleep(30); org.robolectric.shadows.ShadowLooper.idleMainLooper() }
        }
        CloudSync.state.value.error?.let { throw AssertionError(it) }
    }

    private fun sync() = act { CloudSync.syncNow(app) }

    private var pid = 1L
    private fun local(): String = runBlocking {
        val p = db.projects().getAll().first { it.id == pid }
        val blocks = db.blocks().getAll().filter { it.projectId == pid }
        val secs = db.sections().getByProject(pid)
        JSONObject().put("name", p.name).put("tabs", JSONArray(blocks.map { it.name }))
            .put("secs", JSONArray(secs.map { s -> JSONArray(listOf(s.name, blocks.firstOrNull { it.id == s.blockId }?.name ?: "")) }))
            .put("cases", JSONArray(db.dao().getByProject(pid).map { c ->
                JSONArray(listOf(c.number, c.title, c.description, c.stepList.joinToString("~"), c.priority.ordinal, c.status.ordinal,
                    c.hasBug, if (c.hasBug) c.bugDescription else "", secs.firstOrNull { it.id == c.sectionId }?.name ?: ""))
            })).toString()
    }

    private fun same(what: String) {
        sync(); web("sync"); sync()
        assertEquals(what, web("sync"), local())
        println("OK $what: ${JSONObject(local()).getJSONArray("cases").length()} cases")
    }

    private val seed = """(()=>{const C=[];let id=10;for(let i=1;i<=6;i++)C.push({id:id++,title:'Кейс '+i,desc:'',pre:'',steps:['а','б'],exp:'ok',pr:i%4,st:i===2?1:i===3?2:0,sec:i<4?2:3,bug:i===3,bugText:i===3?'упало':'',shots:[],number:i,pid:1,at:5000,up:Date.now()});localStorage['tc.v2']=JSON.stringify({projects:[{id:1,name:'Проект',at:1000}],blocks:[{id:4,pid:1,name:'iOS',order:1,at:1}],secs:[{id:2,name:'Вход',order:1,pid:1,block:4,at:1},{id:3,name:'Оплата',order:2,pid:1,block:null,at:1}],cases:C,next:30,cur:1,tabs:{}})})()"""

    private fun start() {
        CloudApi.authUrl = "http://localhost:8300/v1"; CloudApi.tokenUrl = "http://localhost:8300/v1"; CloudApi.storeUrl = "http://localhost:8300/v1"
        URL("http://localhost:8300/reset").readText()
        File("/tmp/webdev").deleteRecursively()
    }

    @Test fun everything() {
        start()
        // 1. Кейсы заполнены на айфоне, на планшете пусто
        web("seed", seed); web("upload")
        act { CloudSync.signIn(app, "I.dobro24@gmail.com", "secret1") }
        val server = CloudSync.state.value.extra.single()
        act { CloudSync.connect(app, server) { pid = it } }
        assertEquals("скачалось", web("sync"), local())
        assertEquals(1, runBlocking { db.projects().getAll().size })
        println("OK download")
        same("покой")
        val writes = { JSONObject(URL("http://localhost:8300/").readText()).getJSONObject("log").getInt("writes") }
        val w = writes(); sync(); web("sync"); sync(); assertEquals("в покое не пишет", w, writes())

        // 2. Правки с обеих сторон
        web("run", "change(()=>{const c=cases()[0];c.st=1;c.up=Date.now();D.cases.push({id:D.next++,title:'С айфона',desc:'о',pre:'',steps:['1','2'],exp:'',pr:3,st:2,sec:secs()[1].id,bug:true,bugText:'не так',shots:[],number:maxNum(project().id)+1,pid:project().id,at:Date.now(),up:Date.now()})})")
        runBlocking {
            val c = db.dao().getByProject(pid)[0]
            db.dao().update(c.copy(title = "С планшета", updatedAt = System.currentTimeMillis()))
            db.dao().insert(TestCase(title = "Новый планшет", projectId = pid, number = db.dao().maxNumber(pid) + 1))
        }
        same("правки с двух сторон")
        runBlocking {
            val l = db.dao().getByProject(pid)
            assertEquals("С планшета", l[0].title); assertEquals(Status.PASSED, l[0].status)
            assertEquals(8, l.size); assertTrue(l.any { it.title == "С айфона" && it.status == Status.FAILED && it.bugDescription == "не так" })
        }

        // 3. Удаление и возврат
        web("run", "removeCases([cases()[3].id],'x')"); same("удалили на айфоне")
        val gone = runBlocking {
            val c = db.dao().getByProject(pid)[1]; db.dao().delete(c)
            db.dao().getByProject(pid).forEachIndexed { i, x -> db.dao().setNumber(x.id, i + 1) }; c
        }
        same("удалили на планшете")
        runBlocking { db.dao().shiftFrom(pid, gone.number); db.dao().insert(gone) }
        same("вернули на планшете")
        assertEquals(gone.title, runBlocking { db.dao().getByProject(pid)[1].title })

        // 4. Разделы и вкладки
        web("run", "change(()=>{secs()[0].name='Вход 2';D.blocks.push({id:D.next,name:'Android',order:9,pid:project().id,at:1});secs()[1].block=D.next++})")
        runBlocking {
            val s = db.sections().insert(Section(name = "Профиль", sortOrder = 0, projectId = pid))
            db.dao().setSection(listOf(db.dao().getByProject(pid)[2].id), s, System.currentTimeMillis())
        }
        same("разделы с двух сторон")
        runBlocking { val s = db.sections().getByProject(pid).first { it.name == "Вход 2" }; db.dao().detachFromSection(s.id); db.sections().delete(s) }
        same("раздел удалили на планшете")
        web("run", "(()=>{const id=secs().find(s=>s.name==='Оплата').id;change(()=>{D.cases=D.cases.filter(c=>c.sec!==id);D.secs=D.secs.filter(s=>s.id!==id);renumber(project().id)})})()")
        same("раздел с кейсами удалили на айфоне")
        web("run", "change(()=>{project().name='Имя';const pid=project().id;let n=maxNum(pid);for(let i=0;i<320;i++)D.cases.push({id:D.next++,title:'Много '+i,desc:'',pre:'',steps:['ш'],exp:'',pr:1,st:0,sec:null,bug:false,bugText:'',shots:[],number:++n,pid,at:7,up:7})})")
        same("много кейсов и новое имя")

        // 5. Восстановление копии ничего не теряет
        runBlocking {
            val all = db.dao().getByProject(pid)
            db.dao().deleteAll()
            db.dao().insertAll(all.take(5).mapIndexed { i, c -> c.copy(id = 900000L + 7 - i) })
            CloudSync.relink(app)
        }
        val n = JSONObject(web("sync")).getJSONArray("cases").length()
        same("копия"); assertEquals(n, runBlocking { db.dao().getByProject(pid).size })

        // 6. Приложение открыто: изменения приходят сами
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putLong("project", pid).commit()
        CloudSync.start(app); Thread.sleep(3000)
        web("run", "change(()=>{const c=cases()[1];c.st=3;c.up=Date.now()})")
        val t = System.currentTimeMillis()
        while (runBlocking { db.dao().getByProject(pid)[1].status } != Status.BLOCKED && System.currentTimeMillis() - t < 15000) Thread.sleep(200)
        println("OK live in ${System.currentTimeMillis() - t} ms")
        assertEquals(Status.BLOCKED, runBlocking { db.dao().getByProject(pid)[1].status })
        CloudSync.stop(app); Thread.sleep(2500)

        // 7. Закрыли доступ: у обоих всё осталось
        val before = local()
        act { CloudSync.unshare(app, runBlocking { db.projects().getAll().first { it.id == pid } }) }
        assertEquals(before, web("sync")); assertEquals(before, local())
        assertEquals("{}", JSONObject(URL("http://localhost:8300/").readText()).getJSONObject("db").toString())
        println("OK closed")

        // 8. Одинаковые копии на обоих: соединяем без двойников, поздние правки живы
        act { CloudSync.share(app, runBlocking { db.projects().getAll().first { it.id == pid } }) }
        web("run", "change(()=>{const c=cases()[0];c.st=2;c.up=Date.now()+1000;D.cases.push({id:D.next++,title:'Только айфон',desc:'',pre:'',steps:[],exp:'',pr:1,st:1,sec:null,bug:false,bugText:'',shots:[],number:maxNum(project().id)+1,pid:project().id,at:Date.now(),up:Date.now()})});Y.refresh='';saveY()")
        web("connect"); same("соединили копии")
        assertEquals(JSONObject(before).getJSONArray("cases").length() + 1, runBlocking { db.dao().getByProject(pid).size })
        assertEquals(Status.FAILED, runBlocking { db.dao().getByProject(pid)[0].status })

        // 9. Связь, которую оставила прошлая версия приложения
        act { CloudSync.unshare(app, runBlocking { db.projects().getAll().first { it.id == pid } }) }
        println("OK all")
    }
}

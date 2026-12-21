package com.lesovod.mobile.data.local

import com.lesovod.mobile.data.network.MobileOperation
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QueueSafetyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val item = PendingAction("old",PendingActionType.REPORT,1,"{}","test.jpg")
    private val raw = Json.encodeToString(listOf(item))
    private fun store() = PendingActionStore(tmp.root,{raw})

    @Test fun upgradeAndRetry() {
        assertFalse(raw.contains("owner"))
        assertEquals(item,store().list().single())
        val uploaded = item.copy(payload = """{"photoPath":"uploaded"}""")
        store().update(uploaded)
        store().failed(item.id,"offline")
        assertEquals(uploaded.copy(attempts=1,lastError="offline"),store().list().single())
        store().remove(item.id)
        assertTrue(store().list().isEmpty())
    }

    @Test fun interruptedFirstCommit() {
        val draft = item.copy(id="new", owner="app:1", primary="A", source1="uri1", source2="uri2", photoLocalPath=null)
        val q = PendingActionStore(tmp.root,{raw}) { from,to ->
            if (to.name=="current") throw IOException("stop")
            Files.move(from.toPath(),to.toPath())
        }
        assertThrows(QueueBlocked::class.java) { q.add(draft) }
        assertEquals(listOf(item,draft),store().list())
        assertFalse(item.matches("app:1","A"))
        assertFalse(draft.matches("app:2","A"))
        assertFalse(draft.matches("app:1","B"))
        assertTrue(draft.matches("app:1","A"))
        val half = draft.copy(source1=null,photoLocalPath="one")
        store().update(half)
        assertTrue(store().list().last().unfinished)
        val done = half.copy(source2=null,photoLocalPath2="two")
        store().update(done)
        assertEquals(listOf(item,done),store().list())
        assertFalse(done.unfinished)
    }

    @Test fun truncatedLegacy() {
        val broken = raw.dropLast(1)
        val q = PendingActionStore(tmp.root,{broken})
        assertThrows(QueueBlocked::class.java) { q.add(item.copy(id="new")) }
        assertThrows(QueueBlocked::class.java) { q.remove(item.id) }
        assertFalse(File(tmp.root,"current").exists())
    }

    @Test fun corruption() {
        store().add(item.copy(id="new"))
        store().failed(item.id,"offline")
        val f = File(tmp.root,"current")
        f.writeText(f.readText().replace("offline","changed"))
        val before = f.readBytes()
        assertThrows(QueueBlocked::class.java) { store().add(item.copy(id="three")) }
        assertArrayEquals(before,f.readBytes())
        assertTrue(File(tmp.root,"previous").isFile)
    }

    @Test fun storageFailure() {
        store().add(item.copy(id="new"))
        val q = PendingActionStore(tmp.root,{raw}) { from,to ->
            if (to.name=="current") throw IOException("full")
            Files.move(from.toPath(),to.toPath())
        }
        assertThrows(QueueBlocked::class.java) { q.remove(item.id) }
        assertEquals(2,store().list().size)
    }

    @Test fun simultaneous() {
        val pool = Executors.newFixedThreadPool(3)
        try {
            (1..8).map { n -> pool.submit { store().add(item.copy(id="n$n")) } }.forEach { it.get() }
            assertEquals(9,store().list().size)
        } finally { pool.shutdown() }
    }

    @Test fun negativeReplyKeepsTask() {
        val q = store()
        val task = item.copy(id="task", type=PendingActionType.TASK_COMPLETE)
        q.add(task)
        val result = runCatching { com.lesovod.mobile.data.repository.confirmedCompletion(false) }
        result.onSuccess { q.remove(task.id) }
        assertTrue(result.isFailure)
        assertEquals(task,q.list().last())
        assertTrue(com.lesovod.mobile.data.repository.confirmedCompletion(true))
    }

    @Test fun headers() = runBlocking<Unit> {
        val factory = MobileOperation.factory(OkHttpClient())
        fun request(endpoint:String) = factory.newCall(Request.Builder()
            .url("http://127.0.0.1/api/bot/$endpoint").post("{}".toRequestBody()).build())
            .request().header("Idempotency-Key")
        assertNull(request("reports"))
        withContext(MobileOperation.context(item.id)) {
            val key=request("reports")
            assertEquals(key,withContext(Dispatchers.IO) { request("reports") })
            assertNotEquals(key,request("photo"))
            assertNotEquals(request("photo"),withContext(MobileOperation.secondPhoto()) { request("photo") })
            assertNotEquals(key,withContext(MobileOperation.context("other")) { request("reports") })
        }
    }

    @Test fun isolation() = runBlocking<Unit> {
        assertFalse(MobileOperation.belongs(null, "app:1"))
        assertFalse(MobileOperation.belongs("app:1", null))
        assertFalse(MobileOperation.belongs("app:1", "app:2"))
        assertTrue(MobileOperation.belongs("app:1", "app:1"))
        withContext(MobileOperation.context("report") + MobileOperation.bind("app:1","test1")) {
            val factory = MobileOperation.factory(OkHttpClient())
            val request = Request.Builder().url("http://127.0.0.1/api/bot/reports")
                .header("Authorization","Bearer test2").post("{}".toRequestBody()).build()
            assertThrows(IOException::class.java) { factory.newCall(request) }
        }
    }

    @Test fun fallback() {
        val config = com.lesovod.mobile.data.network.ServerConfig
        val loop = java.net.InetAddress.getByName("127.0.0.1")
        java.net.ServerSocket(0,1,loop).use { server ->
            server.soTimeout = 5000
            val offline = java.net.ServerSocket(0,1,loop).use { it.localPort }
            val reserve = "http://127.0.0.1:${server.localPort}/"
            assertNull(config.save("http://127.0.0.1:$offline/", reserve))
            val task = java.util.concurrent.FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val lines = socket.getInputStream().bufferedReader()
                    val path = lines.readLine()
                    while (!lines.readLine().isNullOrEmpty()) Unit
                    Thread.sleep(300)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                    path
                }
            }
            Thread(task).start()
            val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .addInterceptor(config.rewriteInterceptor).build()
            val req = Request.Builder().url(config.PLACEHOLDER+"api/health").build()
            client.newCall(req).execute().use { assertEquals("OK",it.body?.string()) }
            assertEquals("GET /api/health HTTP/1.1",task.get())
            assertEquals(reserve,config.baseUrl())
        }
    }
}

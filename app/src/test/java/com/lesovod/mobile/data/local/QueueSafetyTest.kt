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
}

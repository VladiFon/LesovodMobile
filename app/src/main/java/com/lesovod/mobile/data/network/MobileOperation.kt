package com.lesovod.mobile.data.network

import java.util.UUID
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.lesovod.mobile.data.local.QueueBlocked
import okhttp3.Call

/** Retrofit создаёт Call в корутине вызывающего кода, до передачи в поток OkHttp. */
object MobileOperation {
    private val current = ThreadLocal<String?>()
    private val slot = ThreadLocal<Int?>()
    fun id() = current.get() ?: UUID.randomUUID().toString()
    fun context(id: String) = current.asContextElement(id)
    fun secondPhoto() = slot.asContextElement(2)
    fun key(id: String, slot: Int) = UUID.nameUUIDFromBytes("lesovod:$id:$slot".toByteArray()).toString()
    fun factory(client: Call.Factory) = Call.Factory { request ->
        val id = current.get()
        if (id == null || request.method !in setOf("POST","PATCH")) client.newCall(request)
        else {
            val part = if (request.url.encodedPath.endsWith("/bot/photo")) slot.get() ?: 1 else 0
            client.newCall(request.newBuilder().header("Idempotency-Key",key(id,part)).build())
        }
    }
}

fun CoroutineScope.launchMobile(id: String = UUID.randomUUID().toString(), block: suspend CoroutineScope.() -> Unit) =
    launch(MobileOperation.context(id) + CoroutineExceptionHandler { _, e ->
        if (e !is QueueBlocked) throw e
        com.lesovod.mobile.data.repository.OfflineQueueManager.blocked.value = true
    }, block = block)

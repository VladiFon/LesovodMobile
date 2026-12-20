package com.lesovod.mobile.data.network

import java.util.UUID
import kotlinx.coroutines.asContextElement
import okhttp3.Call

/** Retrofit создаёт Call в корутине вызывающего кода, до передачи в поток OkHttp. */
object MobileOperation {
    private val endpoint = ThreadLocal<String?>()
    fun server(url: String) = endpoint.asContextElement(url)
    fun origin() = endpoint.get()
    private val account = ThreadLocal<Pair<String?, String?>?>()
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun reserve(id: String) = active.add(id)
    fun release(id: String) = active.remove(id)
    fun busy(id: String) = id in active
    fun belongs(owner: String?, user: String?) = !owner.isNullOrBlank() && owner == user
    fun boundOwner() = account.get()?.first
    fun bind(owner: String?, token: String?) = account.asContextElement(owner to token)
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
            account.get()?.let { (_, token) ->
                if (token.isNullOrBlank() || request.header("Authorization") != "Bearer $token")
                    throw java.io.IOException("Сотрудник сменился")
            }
            val part = if (request.url.encodedPath.endsWith("/bot/photo")) slot.get() ?: 1 else 0
            client.newCall(request.newBuilder().tag(Origin::class.java, origin()?.let { Origin(it) }).header("Idempotency-Key",key(id,part)).build())
        }
    }
}

data class Origin(val primary: String)

package com.lesovod.mobile.data.network

import java.util.UUID
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import com.lesovod.mobile.data.local.QueueBlocked

fun CoroutineScope.launchMobile(id: String = UUID.randomUUID().toString(), block: suspend CoroutineScope.() -> Unit) =
    launch(MobileOperation.context(id) + CoroutineExceptionHandler { _, e ->
        if (e !is QueueBlocked) throw e
        com.lesovod.mobile.data.repository.OfflineQueueManager.blocked.value = true
    }, block = block)

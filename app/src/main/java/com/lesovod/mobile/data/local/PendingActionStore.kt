package com.lesovod.mobile.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class QueueBlocked(cause: Throwable? = null) : IllegalStateException(
    "Очередь не сохранена или повреждена. Не очищайте данные. Обратитесь к специалисту.", cause
)

/** Одна очередь на процесс. Старая запись сохраняется без изменений для диагностики. */
class PendingActionStore internal constructor(
    private val dir: File,
    private val legacy: () -> String?,
    private val replace: (File, File) -> Unit = { a,b ->
        Files.move(a.toPath(), b.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "queue-v1"), {
        context.applicationContext.getSharedPreferences("pending_actions", Context.MODE_PRIVATE)
            .getString("actions", null)
    })

    private val current = File(dir,"current")
    private val backup = File(dir,"previous")
    private val json = Json { ignoreUnknownKeys = true }

    private fun checksum(raw: String) = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun decode(raw: String): List<PendingAction> {
        val items = json.decodeFromString<List<PendingAction>>(raw)
        require(items.all { it.id.isNotBlank() && it.payload.isNotBlank() })
        require(items.map { it.id }.distinct().size == items.size)
        return items
    }

    // Только добавление. После сбоя до замены current повторяем уже проверенную запись.
    private val staged = File(dir, "adding")
    private fun read(): List<PendingAction> {
        if (staged.exists()) {
            val text = staged.readText()
            val raw = text.substringAfter('\n')
            require(text.substringBefore('\n') == checksum(raw))
            decode(raw)
            replace(staged, current)
        }
        if (!current.exists()) {
            // Не подменяем утраченное текущее состояние старой очередью.
            if (backup.exists() || File(dir,"initialized").exists()) throw QueueBlocked()
            return legacy()?.let(::decode) ?: emptyList()
        }
        val text = current.readText()
        val raw = text.substringAfter('\n')
        require(text.substringBefore('\n') == checksum(raw))
        return decode(raw)
    }

    private fun atomic(target: File, value: String) {
        val temp = File.createTempFile("new-", ".tmp", dir)
        try {
            temp.outputStream().use { it.write(value.toByteArray()); it.fd.sync() }
            check(temp.readText() == value)
            replace(temp,target)
        } finally {
            temp.delete()
        }
    }

    private fun <T> locked(block: () -> T): T = synchronized(lock) {
        try { block() } catch (e: Exception) { throw QueueBlocked(e) }
    }

    fun list(): List<PendingAction> = locked { read() }

    private fun change(adding: Boolean = false, edit: (List<PendingAction>) -> List<PendingAction>) = locked {
        val items = edit(read())
        val raw = json.encodeToString(items)
        check(decode(raw) == items)
        check(dir.isDirectory || dir.mkdirs())
        if (current.exists()) atomic(backup,current.readText())
        atomic(if (adding) staged else current,checksum(raw) + "\n" + raw)
        check(read() == items)
        val mark = File(dir,"initialized")
        if (!mark.exists()) atomic(mark,"1")
    }

    fun add(action: PendingAction) = change(true) { it + action }
    fun update(action: PendingAction) = change { items ->
        require(items.any { it.id == action.id })
        items.map { if (it.id == action.id) action else it }
    }
    fun failed(id: String, message: String) = change { items ->
        items.map { if (it.id == id) it.copy(attempts=it.attempts+1,lastError=message) else it }
    }
    fun remove(id: String) = change { items -> items.filterNot { it.id == id } }

    private companion object { val lock = Any() }
}

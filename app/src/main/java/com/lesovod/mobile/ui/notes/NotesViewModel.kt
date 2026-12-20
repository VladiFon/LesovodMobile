package com.lesovod.mobile.ui.notes

import com.lesovod.mobile.data.network.launchMobile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lesovod.mobile.data.local.NoteReminderEntry
import com.lesovod.mobile.data.local.NoteReminderStore
import com.lesovod.mobile.data.network.ConnectivityException
import com.lesovod.mobile.data.network.NetworkModule
import com.lesovod.mobile.data.network.dto.NoteDto
import com.lesovod.mobile.data.network.dto.RecipientDto
import com.lesovod.mobile.data.network.dto.SentNoteDto
import com.lesovod.mobile.data.notifications.NoteReminderScheduler
import com.lesovod.mobile.data.repository.BotRepository
import com.lesovod.mobile.data.repository.OfflineQueueManager
import com.lesovod.mobile.data.session.SessionManager
import com.lesovod.mobile.data.session.canViewNotesInbox
import java.util.Calendar
import com.lesovod.mobile.data.local.PendingActionType
import com.lesovod.mobile.data.local.PendingNotePayload
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class NotesUiState(
    val noteText: String = "",
    val recipients: List<RecipientDto> = emptyList(),
    val selectedRecipient: RecipientDto? = null,
    val isLoadingRecipients: Boolean = false,
    val recipientsError: String? = null,
    val isSending: Boolean = false,
    val sendError: String? = null,
    val sent: Boolean = false,
    val canViewInbox: Boolean = false,
    val inbox: List<NoteDto> = emptyList(),
    val isLoadingInbox: Boolean = false,
    val inboxError: String? = null,
    val reminderNoteId: Int? = null,
    val sentNotes: List<SentNoteDto> = emptyList(),
    val isLoadingSent: Boolean = false,
    val sentError: String? = null,
    val reminders: List<NoteReminderEntry> = emptyList(),
    val queuedOffline: Boolean = false,
)

/** Заметка из офлайн-очереди — показывается в «Мои заметки» со статусом «⏳ ждёт связи». */
data class PendingNoteView(val id: String, val text: String, val createdAt: String)

class NotesViewModel(application: Application) : AndroidViewModel(application) {
    private val sessionManager = SessionManager.getInstance(application)
    private val repository = BotRepository(NetworkModule.api, sessionManager)
    private val reminderStore = NoteReminderStore(application)
    private val queueManager = OfflineQueueManager.getInstance(application)

    private val _uiState = MutableStateFlow(NotesUiState())
    val uiState = _uiState.asStateFlow()

    private val queueJson = Json { ignoreUnknownKeys = true }

    /** Отдельно от uiState: экран сбрасывает форму после отправки, а очередь при этом не меняется. */
    val pendingNotes: StateFlow<List<PendingNoteView>> = queueManager.pending
        .map { list ->
            list.filter { it.type == PendingActionType.NOTE }.mapNotNull { action ->
                runCatching { queueJson.decodeFromString<PendingNotePayload>(action.payload) }.getOrNull()?.let {
                    PendingNoteView(
                        id = action.id,
                        text = it.text,
                        createdAt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale("ru")).format(Date(action.createdAt)),
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        val canViewInbox = sessionManager.session.value?.role?.canViewNotesInbox == true
        _uiState.value = _uiState.value.copy(canViewInbox = canViewInbox, reminders = reminderStore.list())
        loadRecipients()
        loadSentNotes()
        if (canViewInbox) loadInbox()
        // заметка ушла из очереди — она уже в «Моих заметках» на сервере
        viewModelScope.launch {
            queueManager.completed.collect { if (it.type == PendingActionType.NOTE) loadSentNotes() }
        }
    }

    fun loadSentNotes() {
        _uiState.value = _uiState.value.copy(isLoadingSent = true, sentError = null)
        viewModelScope.launch {
            val result = repository.listMyNotes()
            _uiState.value = result.fold(
                onSuccess = { _uiState.value.copy(isLoadingSent = false, sentNotes = it) },
                onFailure = { _uiState.value.copy(isLoadingSent = false, sentError = it.message ?: "Не удалось загрузить отправленные заметки") },
            )
        }
    }

    fun onNoteTextChange(value: String) {
        _uiState.value = _uiState.value.copy(noteText = value, sendError = null)
    }

    fun selectRecipient(recipient: RecipientDto?) {
        _uiState.value = _uiState.value.copy(selectedRecipient = recipient)
    }

    fun loadRecipients() {
        _uiState.value = _uiState.value.copy(isLoadingRecipients = true, recipientsError = null)
        viewModelScope.launch {
            val result = repository.listRecipients()
            _uiState.value = result.fold(
                onSuccess = { _uiState.value.copy(isLoadingRecipients = false, recipients = it, recipientsError = null) },
                onFailure = {
                    _uiState.value.copy(
                        isLoadingRecipients = false,
                        recipientsError = it.message ?: "Не удалось загрузить список получателей",
                    )
                },
            )
        }
    }

    fun sendNote() {
        val state = _uiState.value
        if (state.noteText.isBlank()) {
            _uiState.value = state.copy(sendError = "Напишите текст заметки")
            return
        }

        _uiState.value = state.copy(isSending = true, sendError = null)
        viewModelScope.launchMobile() launch@ {
            queueManager.enqueueNote(state.noteText.trim(), state.selectedRecipient?.id)
            val result = queueManager.confirm(repository.submitNote(state.noteText.trim(), state.selectedRecipient?.id))
            val error = result.exceptionOrNull()
            if (error is ConnectivityException) {
                _uiState.value = NotesUiState(
                    canViewInbox = state.canViewInbox,
                    recipients = state.recipients,
                    reminders = state.reminders,
                    sentNotes = state.sentNotes,
                    queuedOffline = true,
                )
                return@launch
            }
            _uiState.value = result.fold(
                onSuccess = {
                    NotesUiState(
                        canViewInbox = state.canViewInbox,
                        recipients = state.recipients,
                        reminders = state.reminders,
                        sent = true,
                    )
                },
                onFailure = { _uiState.value.copy(isSending = false, sendError = it.message ?: "Не удалось отправить") },
            )
            if (result.isSuccess) {
                loadSentNotes()
                if (state.canViewInbox) loadInbox()
            }
        }
    }

    fun resetSent() {
        _uiState.value = _uiState.value.copy(sent = false, queuedOffline = false)
    }

    fun loadInbox() {
        _uiState.value = _uiState.value.copy(isLoadingInbox = true, inboxError = null)
        viewModelScope.launch {
            val result = repository.listNotes()
            _uiState.value = result.fold(
                onSuccess = { _uiState.value.copy(isLoadingInbox = false, inbox = it) },
                onFailure = { _uiState.value.copy(isLoadingInbox = false, inboxError = it.message) },
            )
        }
    }

    fun openReminderPicker(noteId: Int) {
        _uiState.value = _uiState.value.copy(reminderNoteId = noteId)
    }

    fun dismissReminderPicker() {
        _uiState.value = _uiState.value.copy(reminderNoteId = null)
    }

    fun scheduleReminderInMinutes(noteId: Int, text: String, minutes: Int) {
        scheduleAt(noteId, text, System.currentTimeMillis() + minutes * 60_000L)
    }

    fun scheduleReminderTomorrowMorning(noteId: Int, text: String) {
        val calendar = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 8)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        scheduleAt(noteId, text, calendar.timeInMillis)
    }

    fun scheduleReminderAtTime(noteId: Int, text: String, hour: Int, minute: Int) {
        val calendar = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (calendar.timeInMillis <= System.currentTimeMillis()) {
            calendar.add(Calendar.DAY_OF_YEAR, 1)
        }
        scheduleAt(noteId, text, calendar.timeInMillis)
    }

    private fun scheduleAt(noteId: Int, text: String, triggerAtMillis: Long) {
        NoteReminderScheduler.schedule(getApplication(), noteId, text, triggerAtMillis)
        _uiState.value = _uiState.value.copy(reminderNoteId = null, reminders = reminderStore.list())
    }

    fun cancelReminder(noteId: Int) {
        NoteReminderScheduler.cancel(getApplication(), noteId)
        _uiState.value = _uiState.value.copy(reminders = reminderStore.list())
    }
}

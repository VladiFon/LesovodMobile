package com.lesovod.mobile.ui.bot

import com.lesovod.mobile.data.network.launchMobile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lesovod.mobile.data.local.CompletedWorkStore
import com.lesovod.mobile.data.local.FieldDataCache
import com.lesovod.mobile.data.local.PendingActionType
import com.lesovod.mobile.data.local.PendingTaskCompletePayload
import com.lesovod.mobile.data.network.ConnectivityException
import com.lesovod.mobile.data.network.NetworkModule
import com.lesovod.mobile.data.network.dto.WorkPlanItemDto
import com.lesovod.mobile.data.repository.BotRepository
import com.lesovod.mobile.data.repository.OfflineQueueManager
import com.lesovod.mobile.data.session.SessionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

data class TasksUiState(
    val items: List<WorkPlanItemDto> = emptyList(),
    val isLoading: Boolean = false,
    val completingId: Int? = null,
    val queuedIds: Set<Int> = emptySet(),
    val error: String? = null,
    /** Задачи из сохранённых на устройстве — «Данные на ДД.ММ чч:мм (нет связи)». */
    val offlineStamp: String? = null,
)

class TasksViewModel(application: Application) : AndroidViewModel(application) {
    private val sessionManager = SessionManager.getInstance(application)
    private val repository = BotRepository(NetworkModule.api, sessionManager)
    private val completedStore = CompletedWorkStore(application)
    private val cache = FieldDataCache(application)
    private val queueManager = OfflineQueueManager.getInstance(application)
    private val json = Json { ignoreUnknownKeys = true }

    val session = sessionManager.session

    private val _uiState = MutableStateFlow(TasksUiState())
    val uiState = _uiState.asStateFlow()

    init {
        loadTasks()
        viewModelScope.launch {
            queueManager.pending.collect { pending ->
                val queuedIds = pending.filter { it.type == PendingActionType.TASK_COMPLETE }
                    .mapNotNull { runCatching { json.decodeFromString<PendingTaskCompletePayload>(it.payload).id }.getOrNull() }
                    .toSet()
                val justSent = _uiState.value.queuedIds - queuedIds
                _uiState.value = _uiState.value.copy(
                    queuedIds = queuedIds,
                    items = _uiState.value.items.filterNot { it.id in justSent },
                )
            }
        }
    }

    fun loadTasks() {
        _uiState.value = _uiState.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            val result = repository.listWorkPlan()
            _uiState.value = result.fold(
                onSuccess = {
                    cache.saveWorkPlan(it)
                    _uiState.value.copy(isLoading = false, items = it, offlineStamp = null)
                },
                onFailure = { err ->
                    // без связи — задачи, сохранённые в прошлый раз (или «Подготовиться к выезду»)
                    val cached = cache.loadWorkPlan()
                    if (err is ConnectivityException && cached != null) {
                        _uiState.value.copy(isLoading = false, items = cached.data, offlineStamp = "${cached.stamp} (нет связи)")
                    } else {
                        _uiState.value.copy(isLoading = false, error = err.message)
                    }
                },
            )
        }
    }

    fun completeTask(id: Int) {
        _uiState.value = _uiState.value.copy(completingId = id, error = null)
        viewModelScope.launchMobile() launch@ {
            val item = _uiState.value.items.firstOrNull { it.id == id }
            queueManager.enqueueTaskComplete(id, item?.lesnichestvo, item?.kvartal, item?.vydel)
            val result = queueManager.confirm(repository.completeWorkPlanItem(id))
            val error = result.exceptionOrNull()
            if (error is ConnectivityException) {
                _uiState.value = _uiState.value.copy(completingId = null)
                return@launch
            }
            result.onFailure {
                _uiState.value = _uiState.value.copy(
                    completingId = null,
                    error = it.message ?: "Не удалось отметить задачу выполненной",
                )
            }
            if (result.isSuccess) {
                // делянка на карте перекрасится в цвет "выполнено"
                _uiState.value.items.firstOrNull { it.id == id }?.let { item ->
                    val kv = item.kvartal
                    val vd = item.vydel
                    if (!kv.isNullOrBlank() && !vd.isNullOrBlank()) completedStore.add(item.lesnichestvo, kv, vd)
                }
                _uiState.value = _uiState.value.copy(
                    completingId = null,
                    items = _uiState.value.items.filterNot { it.id == id },
                )
            }
        }
    }
}

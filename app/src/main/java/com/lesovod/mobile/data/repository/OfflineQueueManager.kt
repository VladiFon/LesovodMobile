package com.lesovod.mobile.data.repository

import android.content.Context
import com.lesovod.mobile.data.network.ServerConfig
import android.net.Uri
import com.lesovod.mobile.data.local.CompletedWorkStore
import com.lesovod.mobile.data.local.PendingAction
import com.lesovod.mobile.data.local.PendingActionStore
import com.lesovod.mobile.data.local.PendingActionType
import com.lesovod.mobile.data.local.PendingAttendancePayload
import com.lesovod.mobile.data.local.PendingBreakdownPayload
import com.lesovod.mobile.data.local.PendingGeoNotePayload
import com.lesovod.mobile.data.local.PendingKartaProbaPayload
import com.lesovod.mobile.data.local.PendingNotePayload
import com.lesovod.mobile.data.local.PendingLesokulturyPayload
import com.lesovod.mobile.data.local.PendingProbaPayload
import com.lesovod.mobile.data.local.ProbaHistoryStore
import com.lesovod.mobile.data.local.PendingReportPayload
import com.lesovod.mobile.data.local.PendingTaskCompletePayload
import com.lesovod.mobile.data.local.PendingTrelevkaPayload
import com.lesovod.mobile.data.local.PendingSmenaPayload
import com.lesovod.mobile.data.network.dto.SmenaRequest
import com.lesovod.mobile.data.network.ConnectivityException
import com.lesovod.mobile.data.network.ConnectivityObserver
import com.lesovod.mobile.data.network.NetworkModule
import com.lesovod.mobile.data.network.dto.AttendanceStatus
import com.lesovod.mobile.data.network.dto.KartaProbaCreateRequest
import com.lesovod.mobile.data.network.dto.ProbaFormRequest
import com.lesovod.mobile.data.network.dto.ProbaRowRequest
import com.lesovod.mobile.data.network.dto.ProbaSaveRequest
import com.lesovod.mobile.data.session.SessionManager
import java.io.File
import com.lesovod.mobile.data.network.MobileOperation
import com.lesovod.mobile.data.local.QueueBlocked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Офлайн-очередь для действий бота (отчёт, поломка, отметка времени, задачи, трелёвка, проба,
 * заметка, метка на карте): пока нет сети, действие сохраняется на устройстве и отправляется автоматически, как
 * только связь появится. Экраны узнают о постановке в очередь и об успешной отправке через
 * [pending] и [completed].
 */
class OfflineQueueManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val store = PendingActionStore(appContext)
    private val repository = BotRepository(NetworkModule.api, SessionManager.getInstance(appContext))
    private val completedStore = CompletedWorkStore(appContext)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectivityObserver = ConnectivityObserver(appContext) { retryNow() }

    private val sessions = SessionManager.getInstance(appContext)
    private val _unassigned = MutableStateFlow(false)
    val unassigned = _unassigned.asStateFlow()

    private fun visible(): List<PendingAction> {
        val employee = owner()
        val rows = store.list()
        _unassigned.value = rows.any { it.owner.isNullOrBlank() || it.primary.isNullOrBlank() }
        return rows.filter { it.matches(employee, ServerConfig.osnovnoy) }
    }
    private val _pending = MutableStateFlow(try { visible() } catch (e: QueueBlocked) {
        blocked.value = true
        emptyList()
    })
    private fun owner() = SessionManager.getInstance(appContext).session.value?.appIdentity
    /** Все действия, ожидающие отправки (любого типа), самое старое — первым. */
    val pending: StateFlow<List<PendingAction>> = _pending.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    /** true, пока идёт попытка отправить очередь — драйвит [SkyState.Syncing] в SkyStatusPill. */
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _completed = MutableSharedFlow<PendingAction>(extraBufferCapacity = 8)
    /** Эмитит действие сразу после того, как оно успешно ушло на сервер из очереди. */
    val completed: SharedFlow<PendingAction> = _completed.asSharedFlow()

    init {
        connectivityObserver.start()
        scope.launch {
            sessions.session.collect {
                try {
                    _pending.value = visible()
                    flush()
                } catch (_: QueueBlocked) { blocked.value = true }
            }
        }
    }

    suspend fun deliver() {
        flush()
    }

    private fun acknowledge(action: PendingAction) {
        store.remove(action.id)
        val dir = File(appContext.filesDir, "pending_photos")
        listOfNotNull(action.photoLocalPath, action.photoLocalPath2).forEach { path ->
            runCatching { File(path).takeIf { it.canonicalFile.parentFile == dir.canonicalFile }?.delete() }
        }
        _pending.value = visible()
    }

    suspend fun uploadSaved(second: Boolean = false): Result<String> {
        val row = store.list().singleOrNull { it.id == MobileOperation.id() } ?: throw QueueBlocked()
        val path = if (second) row.photoLocalPath2 else row.photoLocalPath
        return repository.uploadPhotoFile(File(path ?: throw QueueBlocked()))
    }

    fun <T> confirm(result: Result<T>): Result<T> {
        if (result.isSuccess) {
            val action = store.list().singleOrNull { it.id == MobileOperation.id() } ?: throw QueueBlocked()
            acknowledge(action)
        }
        return result
    }

    /** Пробует отправить очередь сейчас (например, по нажатию «Отправить сейчас»). */
    fun retryNow() {
        scope.launch { try { flush() } catch (e: QueueBlocked) { blocked.value = true } }
    }

    suspend fun enqueueReport(
        tipRaboty: String,
        kvartal: String?,
        vydels: List<String>?,
        opisanie: String?,
        photoUri: Uri?,
        uploadedPhotoPath: String?,
        lat: Double? = null,
        lon: Double? = null,
        delyankaId: Int? = null,
        lesokulturyUchastokId: Int? = null,
    ) {
        val id = MobileOperation.id()
        val payload = PendingReportPayload(
            tipRaboty, kvartal, vydels, opisanie, uploadedPhotoPath, lat, lon, delyankaId, lesokulturyUchastokId,
        )
        prepare(id, PendingActionType.REPORT, json.encodeToString(payload), photoUri)
    }

    suspend fun enqueueBreakdown(detailText: String, photoUri: Uri?, uploadedPhotoPath: String?) {
        val id = MobileOperation.id()
        val payload = PendingBreakdownPayload(detailText, uploadedPhotoPath)
        prepare(id, PendingActionType.BREAKDOWN, json.encodeToString(payload), photoUri)
    }

    fun enqueueAttendance(status: AttendanceStatus, lat: Double?, lon: Double?) {
        val payload = PendingAttendancePayload(status.wireValue, lat, lon)
        enqueue(MobileOperation.id(), PendingActionType.ATTENDANCE, json.encodeToString(payload), null)
    }

    fun enqueueTaskComplete(id: Int, lesnichestvo: String?, kvartal: String?, vydel: String?) {
        val payload = PendingTaskCompletePayload(id, lesnichestvo, kvartal, vydel)
        enqueue(MobileOperation.id(), PendingActionType.TASK_COMPLETE, json.encodeToString(payload), null)
    }

    fun enqueueTrelevka(otkuda: String, kuda: String, obyom: Double, delyankaItemId: Int?) {
        val payload = PendingTrelevkaPayload(otkuda, kuda, obyom, delyankaItemId)
        enqueue(MobileOperation.id(), PendingActionType.TRELEVKA, json.encodeToString(payload), null)
    }

    fun enqueueSmena(request: SmenaRequest, opisanie: String) {
        val payload = PendingSmenaPayload(request, opisanie)
        enqueue(request.clientId ?: MobileOperation.id(), PendingActionType.SMENA, json.encodeToString(payload), null)
    }

    fun enqueueLesokultury(payload: PendingLesokulturyPayload) {
        enqueue(MobileOperation.id(), PendingActionType.LESOKULTURY, json.encodeToString(payload), null)
    }

    /**
     * Метка на карте без сети. Фото копируется в личную папку приложения (pending_photos), чтобы
     * не потерять доступ к нему, когда галерея/камера отзовут разрешение на исходный Uri.
     */
    suspend fun enqueueGeoNote(
        lat: Double,
        lon: Double,
        noteText: String?,
        kategoriya: String?,
        photoUri: Uri?,
        uploadedPhotoPath: String?,
    ) {
        val id = MobileOperation.id()
        val payload = PendingGeoNotePayload(lat, lon, noteText, kategoriya, uploadedPhotoPath)
        prepare(id, PendingActionType.GEO_NOTE, json.encodeToString(payload), photoUri)
    }

    /** Проба на карте без сети — уйдёт на сервер сама; фото ориентира копируется к себе, как у меток. */
    suspend fun enqueueKartaProba(request: KartaProbaCreateRequest, photoUri: Uri?) {
        val id = MobileOperation.id()
        prepare(id, PendingActionType.KARTA_PROBA, json.encodeToString(PendingKartaProbaPayload(request)), photoUri)
    }

    fun enqueueNote(text: String, recipientId: Int?) {
        val payload = PendingNotePayload(text, recipientId)
        enqueue(MobileOperation.id(), PendingActionType.NOTE, json.encodeToString(payload), null)
    }

    /**
     * [fotoStolbDelyankiUri]/[fotoStolbProbyUri] — фото, ещё не загруженные на сервер (копируются
     * на устройство и грузятся при отправке из очереди); если фото уже успело загрузиться до того,
     * как отвалилась связь, его путь передаётся через uploaded* вместо Uri, а сам Uri — null.
     */
    suspend fun enqueueProba(
        kvartal: String,
        vydel: String,
        ploshadVydela: Double?,
        dataZamera: String,
        rows: List<ProbaRowRequest>,
        kolPloshadok: Int,
        ploshadPloshadki: Double,
        lesokulturyUchastokIds: List<Int>,
        fotoStolbDelyankiUri: Uri?,
        fotoStolbProbyUri: Uri?,
        uploadedFotoStolbDelyanki: String? = null,
        uploadedFotoStolbProby: String? = null,
    ) {
        val id = MobileOperation.id()
        val payload = PendingProbaPayload(
            kvartal = kvartal,
            vydel = vydel,
            ploshadVydela = ploshadVydela,
            dataZamera = dataZamera,
            rows = rows,
            kolPloshadok = kolPloshadok,
            ploshadPloshadki = ploshadPloshadki,
            lesokulturyUchastokIds = lesokulturyUchastokIds,
            fotoStolbDelyankiPath = uploadedFotoStolbDelyanki,
            fotoStolbProbyPath = uploadedFotoStolbProby,
        )
        prepare(id, PendingActionType.PROBA, json.encodeToString(payload), fotoStolbDelyankiUri, fotoStolbProbyUri)
    }

    private fun enqueue(id: String, type: PendingActionType, payload: String, first: Uri?, second: Uri? = null): PendingAction {
        val action = PendingAction(
            id = id, type = type, payload = payload, createdAt = System.currentTimeMillis(),
            primary = MobileOperation.origin()?.takeIf { it.isNotBlank() } ?: throw QueueBlocked(),
            owner = MobileOperation.boundOwner()?.takeIf { it.isNotBlank() } ?: throw QueueBlocked(),
            source1 = first?.toString(), source2 = second?.toString(),
        )
        store.add(action)
        if (!action.unfinished) scheduled()
        return action
    }

    private suspend fun prepare(id: String, type: PendingActionType, payload: String, first: Uri?, second: Uri? = null) {
        val draft = enqueue(id, type, payload, first, second)
        if (draft.unfinished) {
            finishPhotos(draft)
            scheduled()
        }
    }

    private suspend fun finishPhotos(draft: PendingAction): PendingAction {
        var row = draft
        draft.source1?.let {
            row = row.copy(photoLocalPath = copyUriToLocalFile(Uri.parse(it)), source1 = null)
            store.update(row)
        }
        draft.source2?.let {
            row = row.copy(photoLocalPath2 = copyUriToLocalFile(Uri.parse(it)), source2 = null)
            store.update(row)
        }
        return row
    }

    private fun scheduled() {
        _pending.value = visible()
        QueueDeliveryWorker.schedule(appContext)
    }

    private suspend fun copyUriToLocalFile(uri: Uri): String = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(appContext.filesDir, "pending_photos").apply { mkdirs() }
            val suffix = when (appContext.contentResolver.getType(uri)) {
                "image/png" -> ".png"
                "image/webp" -> ".webp"
                "image/heic" -> ".heic"
                else -> ".jpg"
            }
            val file = File.createTempFile("img-", suffix, dir)
            val input = appContext.contentResolver.openInputStream(uri) ?: throw QueueBlocked()
            input.use { stream -> file.outputStream().use { check(stream.copyTo(it) > 0); it.fd.sync() } }
            file.absolutePath
        }.getOrElse { throw QueueBlocked(it) }
    }

    private suspend fun flush() {
        mutex.withLock {
            val queue = visible().sortedBy { it.createdAt }
            if (queue.isEmpty()) return@withLock
            _isSyncing.value = true
            try {
                for (action in queue) {
                    val user = sessions.session.value ?: break
                    if (!MobileOperation.belongs(action.owner, user.appIdentity) || MobileOperation.busy(action.id)) continue
                    val primary = action.primary ?: continue
                    if (primary != ServerConfig.osnovnoy) continue
                    if (store.list().none { it.id == action.id }) continue
                    val ready = try {
                        if (action.unfinished) finishPhotos(action) else action
                    } catch (_: QueueBlocked) {
                        store.failed(action.id, "Черновик сохранён. Не удалось прочитать фото. Не очищайте данные.")
                        _pending.value = visible()
                        continue
                    }
                    if (sessions.session.value != user || primary != ServerConfig.osnovnoy) continue
                    val outcome = withContext(MobileOperation.context(action.id) + MobileOperation.server(primary) + MobileOperation.bind(user.appIdentity, user.token)) { process(ready) }
                    when (outcome) {
                        FlushOutcome.Sent -> {
                            acknowledge(ready)
                            if (action.owner == owner()) _completed.emit(ready)
                        }
                        FlushOutcome.StillOffline -> {
                            return@withLock
                        }
                        is FlushOutcome.Failed -> {
                            store.failed(action.id, outcome.message)
                            _pending.value = visible()
                        }
                    }
                }
            } finally {
                _isSyncing.value = false
            }
        }
    }

    private suspend fun process(action: PendingAction): FlushOutcome = when (action.type) {
        PendingActionType.REPORT -> processReport(action)
        PendingActionType.BREAKDOWN -> processBreakdown(action)
        PendingActionType.ATTENDANCE -> processAttendance(action)
        PendingActionType.TASK_COMPLETE -> processTaskComplete(action)
        PendingActionType.TRELEVKA -> processTrelevka(action)
        PendingActionType.PROBA -> processProba(action)
        PendingActionType.NOTE -> processNote(action)
        PendingActionType.LESOKULTURY -> processLesokultury(action)
        PendingActionType.GEO_NOTE -> processGeoNote(action)
        PendingActionType.KARTA_PROBA -> processKartaProba(action)
        PendingActionType.SMENA -> processSmena(action)
    }

    private suspend fun processSmena(action: PendingAction): FlushOutcome {
        val payload = decode<PendingSmenaPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        return repository.submitSmena(payload.request).fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processKartaProba(action: PendingAction): FlushOutcome {
        val payload = decode<PendingKartaProbaPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        var request = payload.request
        if (request.photoPath == null && action.photoLocalPath != null) {
            when (val photoOutcome = uploadLocalPhoto(action.photoLocalPath)) {
                is PhotoOutcome.Uploaded -> {
                    request = request.copy(photoPath = photoOutcome.path)
                    store.update(action.copy(payload = json.encodeToString(PendingKartaProbaPayload(request))))
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(photoOutcome.message)
            }
        }
        return repository.createKartaProba(request).fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processGeoNote(action: PendingAction): FlushOutcome {
        val payload = decode<PendingGeoNotePayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        var photoPath = payload.photoPath
        if (photoPath == null && action.photoLocalPath != null) {
            when (val photoOutcome = uploadLocalPhoto(action.photoLocalPath)) {
                is PhotoOutcome.Uploaded -> {
                    photoPath = photoOutcome.path
                    store.update(action.copy(payload = json.encodeToString(payload.copy(photoPath = photoPath))))
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(photoOutcome.message)
            }
        }
        val result = repository.submitGeoNote(payload.lat, payload.lon, payload.noteText, photoPath, payload.kategoriya)
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processReport(action: PendingAction): FlushOutcome {
        val payload = decode<PendingReportPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        var photoPath = payload.photoPath
        if (photoPath == null && action.photoLocalPath != null) {
            when (val photoOutcome = uploadLocalPhoto(action.photoLocalPath)) {
                is PhotoOutcome.Uploaded -> {
                    photoPath = photoOutcome.path
                    store.update(action.copy(payload = json.encodeToString(payload.copy(photoPath = photoPath))))
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(photoOutcome.message)
            }
        }
        val result = repository.submitReport(
            payload.tipRaboty, payload.kvartal, payload.vydels, payload.opisanie, photoPath, payload.lat, payload.lon,
            payload.delyankaId, payload.lesokulturyUchastokId,
        )
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processBreakdown(action: PendingAction): FlushOutcome {
        val payload = decode<PendingBreakdownPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        var photoPath = payload.photoPath
        if (photoPath == null && action.photoLocalPath != null) {
            when (val photoOutcome = uploadLocalPhoto(action.photoLocalPath)) {
                is PhotoOutcome.Uploaded -> {
                    photoPath = photoOutcome.path
                    store.update(action.copy(payload = json.encodeToString(payload.copy(photoPath = photoPath))))
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(photoOutcome.message)
            }
        }
        val result = repository.submitBreakdown(payload.detailText, photoPath)
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processAttendance(action: PendingAction): FlushOutcome {
        val payload = decode<PendingAttendancePayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        val status = AttendanceStatus.fromWireValue(payload.statusWire)
            ?: return FlushOutcome.Failed("Неизвестный статус отметки")
        val result = repository.submitAttendance(status, payload.lat, payload.lon)
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processTaskComplete(action: PendingAction): FlushOutcome {
        val payload = decode<PendingTaskCompletePayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        val result = repository.completeWorkPlanItem(payload.id)
        return result.fold(
            onSuccess = {
                if (!payload.kvartal.isNullOrBlank() && !payload.vydel.isNullOrBlank()) {
                    completedStore.add(payload.lesnichestvo, payload.kvartal, payload.vydel)
                }
                FlushOutcome.Sent
            },
            onFailure = { toOutcome(it) },
        )
    }

    private suspend fun processTrelevka(action: PendingAction): FlushOutcome {
        val payload = decode<PendingTrelevkaPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        val result = repository.submitTrelevka(payload.otkuda, payload.kuda, payload.obyom, payload.delyankaItemId)
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processLesokultury(action: PendingAction): FlushOutcome {
        val payload = decode<PendingLesokulturyPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        val result = when {
            payload.inventarizatsiya != null -> repository.submitInventarizatsiya(payload.uchastokId, payload.inventarizatsiya)
            payload.perevod != null -> repository.submitPerevod(payload.uchastokId, payload.perevod)
            payload.polya != null -> repository.updateUchastokPolya(payload.uchastokId, payload.polya)
            else -> return FlushOutcome.Failed("Повреждённые данные действия")
        }
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processNote(action: PendingAction): FlushOutcome {
        val payload = decode<PendingNotePayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        val result = repository.submitNote(payload.text, payload.recipientId)
        return result.fold(onSuccess = { FlushOutcome.Sent }, onFailure = { toOutcome(it) })
    }

    private suspend fun processProba(action: PendingAction): FlushOutcome {
        var payload = decode<PendingProbaPayload>(action.payload)
            ?: return FlushOutcome.Failed("Повреждённые данные действия")
        var currentAction = action

        if (payload.fotoStolbDelyankiPath == null && currentAction.photoLocalPath != null) {
            when (val outcome = uploadLocalPhoto(currentAction.photoLocalPath!!)) {
                is PhotoOutcome.Uploaded -> {
                    payload = payload.copy(fotoStolbDelyankiPath = outcome.path)
                    currentAction = currentAction.copy(payload = json.encodeToString(payload))
                    store.update(currentAction)
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(outcome.message)
            }
        }
        if (payload.fotoStolbProbyPath == null && currentAction.photoLocalPath2 != null) {
            when (val outcome = withContext(MobileOperation.secondPhoto()) { uploadLocalPhoto(currentAction.photoLocalPath2!!) }) {
                is PhotoOutcome.Uploaded -> {
                    payload = payload.copy(fotoStolbProbyPath = outcome.path)
                    currentAction = currentAction.copy(payload = json.encodeToString(payload))
                    store.update(currentAction)
                }
                PhotoOutcome.StillOffline -> return FlushOutcome.StillOffline
                is PhotoOutcome.Failed -> return FlushOutcome.Failed(outcome.message)
            }
        }

        val fotoStolbDelyanki = payload.fotoStolbDelyankiPath
        val fotoStolbProby = payload.fotoStolbProbyPath
        if (fotoStolbDelyanki == null || fotoStolbProby == null) {
            return FlushOutcome.Failed("Не удалось приложить обязательные фото")
        }

        val result = repository.submitProba(
            ProbaSaveRequest(
                kvartal = payload.kvartal,
                vydel = payload.vydel,
                ploshadVydela = payload.ploshadVydela,
                dataZamera = payload.dataZamera,
                rows = payload.rows,
                form = ProbaFormRequest(payload.kolPloshadok, payload.ploshadPloshadki, payload.ploshadVydela),
                lesokulturyUchastokIds = payload.lesokulturyUchastokIds,
                fotoStolbDelyanki = fotoStolbDelyanki,
                fotoStolbProby = fotoStolbProby,
            ),
        )
        return result.fold(
            onSuccess = {
                // Расчёт пробы, отправленной из очереди, тоже попадает в «Мои пробы».
                ProbaHistoryStore(appContext).add(it)
                FlushOutcome.Sent
            },
            onFailure = { toOutcome(it) },
        )
    }

    private suspend fun uploadLocalPhoto(path: String): PhotoOutcome {
        val result = repository.uploadPhotoFile(File(path))
        return result.fold(
            onSuccess = { PhotoOutcome.Uploaded(it) },
            onFailure = { err ->
                if (err is ConnectivityException) PhotoOutcome.StillOffline
                else PhotoOutcome.Failed(err.message ?: "Не удалось загрузить фото")
            },
        )
    }

    private fun toOutcome(err: Throwable): FlushOutcome =
        if (err is ConnectivityException) FlushOutcome.StillOffline
        else FlushOutcome.Failed(err.message ?: "Не удалось отправить")

    private inline fun <reified T> decode(raw: String): T? = runCatching { json.decodeFromString<T>(raw) }.getOrNull()

    private sealed class FlushOutcome {
        data object Sent : FlushOutcome()
        data object StillOffline : FlushOutcome()
        data class Failed(val message: String) : FlushOutcome()
    }

    private sealed class PhotoOutcome {
        data class Uploaded(val path: String) : PhotoOutcome()
        data object StillOffline : PhotoOutcome()
        data class Failed(val message: String) : PhotoOutcome()
    }

    companion object {
        val blocked = MutableStateFlow(false)
        @Volatile
        private var instance: OfflineQueueManager? = null

        fun getInstance(context: Context): OfflineQueueManager =
            instance ?: synchronized(this) {
                instance ?: OfflineQueueManager(context).also { instance = it }
            }
    }
}

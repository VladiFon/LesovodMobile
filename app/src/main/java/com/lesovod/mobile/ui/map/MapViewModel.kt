package com.lesovod.mobile.ui.map

import com.lesovod.mobile.data.network.launchMobile

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lesovod.mobile.data.local.CompletedWorkStore
import com.lesovod.mobile.data.notifications.IncomingMarks
import com.lesovod.mobile.data.local.PendingActionType
import com.lesovod.mobile.data.local.PendingGeoNotePayload
import com.lesovod.mobile.data.local.PendingKartaProbaPayload
import com.lesovod.mobile.data.network.dto.KartaProbaCreateRequest
import com.lesovod.mobile.data.network.ConnectivityException
import com.lesovod.mobile.data.repository.OfflineQueueManager
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import com.lesovod.mobile.data.network.NetworkModule
import com.lesovod.mobile.data.network.dto.CoworkerDto
import com.lesovod.mobile.data.network.dto.DelyankaMapRefDto
import com.lesovod.mobile.data.network.dto.LesokulturyKartochkaDto
import com.lesovod.mobile.data.network.dto.LesokulturyMapDto
import com.lesovod.mobile.data.network.dto.toKartochka
import com.lesovod.mobile.data.repository.BotRepository
import com.lesovod.mobile.data.repository.CellTier
import com.lesovod.mobile.data.repository.DownloadState
import com.lesovod.mobile.data.repository.MapDataHub
import com.lesovod.mobile.data.session.SessionManager
import com.lesovod.mobile.data.location.CurrentPlace
import com.lesovod.mobile.data.location.Place
import com.lesovod.mobile.data.network.dto.SkladDto
import com.lesovod.mobile.data.network.dto.TrackCreateRequest
import com.lesovod.mobile.data.network.dto.VydelHistoryDto
import com.lesovod.mobile.data.network.dto.WorkPlanItemDto
import com.lesovod.mobile.data.repository.MapRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.floor

/** Что показывать на карте — простые галочки. */
data class MapLayers(
    val kvartaly: Boolean = true,
    val vydela: Boolean = true,
    val lesoseki: Boolean = true,
    val satellite: Boolean = true,
    val lesokultury: Boolean = true,
    val geoNotes: Boolean = true,
    val sklady: Boolean = true,
    val tasks: Boolean = true,
    /** Пробные площади лесных культур — тонкий пунктир, видны всем. */
    val proby: Boolean = true,
    /** Своя подложка из файла .mbtiles (например, ортофото, выгруженное из QGIS) — работает без интернета. */
    val offlineBase: Boolean = true,
    /** Лесные дороги (рисуют мастера, по ним строится маршрут). */
    val dorogi: Boolean = true,
)

/** Где была карта — чтобы при возврате на вкладку не прыгать заново на всё лесничество. */
data class MapCamera(val latitude: Double, val longitude: Double, val zoom: Double)

/** Незаконченная метка: долгое нажатие на карту уже задало точку, дальше — текст/фото и отправка. */
data class GeoNoteDraft(
    val lat: Double,
    val lon: Double,
    val text: String = "",
    val photoUri: Uri? = null,
    val category: GeoNoteCategory = GeoNoteCategory.ZAMETKA,
    val isSubmitting: Boolean = false,
    val error: String? = null,
)

/** Окно «Отправить метку коллеге». */
data class GeoNoteShareState(
    val note: GeoNoteMarker,
    val coworkers: List<CoworkerDto> = emptyList(),
    val loading: Boolean = true,
    val selected: Set<Int> = emptySet(),
    val komment: String = "",
    val sending: Boolean = false,
    val error: String? = null,
)

data class MapUiState(
    /** Можно ли скрывать лесосеки с карт (мастер, помощник, лесничий, контора; сервер vse83+). */
    val mozhnoSkryvat: Boolean = false,
    val skryvaem: Boolean = false,
    val layers: MapLayers = MapLayers(),
    val selection: MapSelection? = null,
    /** Ключи "квартал|выдел" делянок, где работа отмечена выполненной. */
    val completed: Set<String> = emptySet(),
    val lesnichestva: Map<String, Int> = emptyMap(),
    val selectedLesnichestvo: String? = null,
    val isLoadingLayers: Boolean = false,
    val kvartaly: List<MapShape> = emptyList(),
    val vydela: List<MapShape> = emptyList(),
    val lesoseki: List<MapShape> = emptyList(),
    /** Растёт, когда карте нужно заново вписаться в кварталы (первая загрузка / смена лесничества). */
    val fitToken: Int = 0,
    val usedFallbackRectangles: Boolean = false,
    val download: DownloadState = DownloadState(),
    val error: String? = null,
    /** Карточка (таксация / квартал) открыта — второй тап по уже выбранному объекту. */
    val cardOpen: Boolean = false,
    val selectedKvartalLabel: String? = null,
    /** Таксация выдела — только для выдела, на котором делянки нет. */
    val selectedCard: VydelCard? = null,
    /** Данные самой делянки (лесосеки из МДО). */
    val selectedDelyanka: DelyankaCard? = null,
    /** Карточка участка лесных культур (тап по культурам на карте). */
    val selectedLesokultury: LesokulturyKartochkaDto? = null,
    /** Пояснение вместо карточки (например, контур делянки есть, а данных по ней нет). */
    val cardNotice: String? = null,
    val isLoadingCard: Boolean = false,
    val cardError: String? = null,
    /** Метки рабочих на карте (текст/фото). */
    val geoNotes: List<GeoNoteMarker> = emptyList(),
    /** Форма новой метки — открыта после долгого нажатия на карту. */
    val noteDraft: GeoNoteDraft? = null,
    /** Метка, по которой тапнули — маленькая карточка с текстом. */
    val selectedGeoNote: GeoNoteMarker? = null,
    val geoNotesError: String? = null,
    /** Открыто окно «Отправить метку коллеге». */
    val share: GeoNoteShareState? = null,
    /** Метки, поставленные без сети и ждущие отправки, — рисуются на карте вместе с отправленными. */
    val pendingGeoNotes: List<GeoNoteMarker> = emptyList(),

    // --- раскраска ---
    val colorMode: ColorMode = ColorMode.WORKS,
    val workColors: Map<String, Int> = emptyMap(),
    /** Цвета делянок для текущего режима раскраски (статус / вид рубки / вид пользования). */
    val delyankaStatusColors: Map<String, Int> = emptyMap(),
    /** Делянки с сервера — из них цвета пересчитываются при смене режима без запроса. */
    val delyankaRefs: List<DelyankaMapRefDto> = emptyList(),
    /** Легенда по делянкам для режимов «вид рубки» / «вид пользования»: только то, что есть на карте. */
    val delyankaLegend: List<Pair<Int, String>> = emptyList(),
    /** "кв|выд" -> цвет вида культур (выделы без своего контура). */
    val lesokulturyKeys: Map<String, Int> = emptyMap(),
    /** Виды культур, что есть на карте, — для легенды. */
    val lesokulturyLegend: List<Pair<Int, String>> = emptyList(),
    /** Собственные контуры участков лесных культур (если загружены на сайте). */
    val lesokulturyKontury: List<MapShape> = emptyList(),
    /** Все участки культур лесничества — по ним тап по выделу с культурами находит участок. */
    val lesokulturyList: List<LesokulturyMapDto> = emptyList(),

    // --- мои задачи и склады ---
    val tasks: List<WorkPlanItemDto> = emptyList(),
    val tasksOpen: Boolean = false,
    val sklady: List<SkladDto> = emptyList(),
    val selectedSklad: SkladDto? = null,

    // --- где я, "веди до делянки" ---
    val myLocation: LatLon? = null,
    val myAccuracy: Float? = null,
    val here: Place? = null,
    val navTarget: NavTarget? = null,

    // --- поиск ---
    val search: SearchState = SearchState(),
    /** Растёт, когда карте нужно перелететь в точку (поиск, задача, "где я"). */
    val focus: MapFocus? = null,

    // --- инструменты ---
    val tool: MapTool = MapTool.NONE,
    val rulerPoints: List<LatLon> = emptyList(),
    val walk: WalkState = WalkState(),

    // --- история выдела в карточке ---
    val history: VydelHistoryDto? = null,
    val historyLoading: Boolean = false,

    /** Своя офлайн-подложка (.mbtiles). */
    val offlineBasePath: String? = null,
    val offlineBaseName: String? = null,

    // --- пробные площади (тех. приёмка, инвентаризация 1-го и 3-го года — на одной пробе) ---
    val proby: List<ProbaShape> = emptyList(),
    /** Поставлены без сети — ждут отправки, рисуются серым. */
    val pendingProby: List<ProbaShape> = emptyList(),
    val selectedProba: ProbaShape? = null,
    val probaDraft: ProbaDraft? = null,
    val probyError: String? = null,

    /** Короткое сообщение внизу ("Метка удалена", "Контур сохранён: 2,35 га"). */
    val message: String? = null,

    /** Открыт список «Что рядом» (редизайн 12.11.2026). */
    val nearbyOpen: Boolean = false,

    /** Сторож границы: какой контур стережём (работает, пока открыта карта). */
    val guard: GuardState? = null,
    /** Полноэкранный азимут к цели «Вести сюда». */
    val azimuth: AzimuthState? = null,
    /** Экран тревоги SOS. */
    val sos: SosState? = null,

    // --- лесные дороги и маршрут по ним (этап 5) ---
    val roads: List<Road> = emptyList(),
    /** Можно ли этому человеку рисовать дороги (мастер, помощник, лесничий). */
    val mozhnoRisovat: Boolean = false,
    val selectedRoad: Road? = null,
    val roadDraft: RoadDraft? = null,
    val routeVehicle: Vehicle = Vehicle.UAZ,
    val route: RoadRoute? = null,
    val routeLoading: Boolean = false,
    /** «Поехали»: крупные подсказки поворотов, экран не гаснет. */
    val driving: Boolean = false,
    val routeSending: Boolean = false,
    /** След смены (только по кнопке). */
    val trail: TrailState = TrailState(),
)

class GuardState(val shape: MapShape, val title: String)

/** Новая дорога, которую рисует мастер: точки тапом, «моя точка» или запись проездом. */
data class RoadDraft(
    val points: List<LatLon> = emptyList(),
    val recording: Boolean = false,
    val detailsOpen: Boolean = false,
    val name: String = "",
    val tip: RoadTip = RoadTip.GRUNTOVKA,
    val proezd: Set<Vehicle> = defaultProezd(RoadTip.GRUNTOVKA),
    val comment: String = "",
    val saving: Boolean = false,
    val error: String? = null,
) {
    val lengthM: Double get() = pathLengthMeters(points)
}

fun defaultProezd(tip: RoadTip): Set<Vehicle> =
    if (tip == RoadTip.VOLOK) setOf(Vehicle.TRAKTOR) else setOf(Vehicle.UAZ, Vehicle.LESOVOZ, Vehicle.TRAKTOR)

data class AzimuthState(val start: LatLon?, val target: LatLon, val label: String)

enum class SosPhase { HOLD, SENDING, SENT, FAILED }

data class SosState(
    val phase: SosPhase = SosPhase.HOLD,
    val sentTo: List<String> = emptyList(),
    val error: String? = null,
)

/** Что лежит рядом со мной: делянки, метки, пробы, культуры — для списка «Что рядом». */
enum class NearbyKind { DELYANKA, METKA, PROBA, KULTURY }

class NearbyItem(
    val kind: NearbyKind,
    val title: String,
    val subtitle: String?,
    val point: LatLon,
    /** Метров до ближайшей точки границы (0 — я внутри). */
    val distance: Double,
    /** Куда идти, градусы от севера. */
    val bearing: Double,
    val inside: Boolean,
    /** Цвет значка (для меток — цвет типа). */
    val color: Int?,
    internal val shape: MapShape? = null,
    internal val note: GeoNoteMarker? = null,
    internal val proba: ProbaShape? = null,
)

/** Куда ведём: выбранный выдел/делянка/метка. */
data class NavTarget(val point: LatLon, val label: String)

data class MapFocus(val point: LatLon, val zoom: Double, val token: Int)

enum class MapTool { NONE, RULER, WALK, PROBA, ROAD }

data class WalkState(
    val recording: Boolean = false,
    val points: List<LatLon> = emptyList(),
    val saving: Boolean = false,
    val showSaveDialog: Boolean = false,
    val error: String? = null,
) {
    val perimeterMeters: Double get() = pathLengthMeters(points, closed = true)
    val areaSquareMeters: Double get() = polygonAreaSquareMeters(points)
}

data class SearchItem(
    val kind: String,
    val title: String,
    val subtitle: String?,
    val kvartal: String?,
    val vydel: String?,
)

data class SearchState(
    val open: Boolean = false,
    val query: String = "",
    val loading: Boolean = false,
    val results: List<SearchItem> = emptyList(),
    val error: String? = null,
)

/** Выделы показываем только с масштаба, где их можно разглядеть: на общем плане хватает кварталов. */
private const val MIN_VYDELA_ZOOM = 13.5
private const val FINE_TIER_ZOOM = 14.5
private const val MAX_CELLS_PER_VIEW = 16
private const val MAX_CELLS_IN_MEMORY = 40
private const val PARALLEL_CELL_LOADS = 2
private const val OFFLINE_MESSAGE = "Нет связи с сервером — часть выделов недоступна"
private const val WALK_MIN_STEP_M = 3.0
private const val WALK_MAX_ACCURACY_M = 30f
private const val PLACE_MIN_MOVE_M = 15.0
private const val SEARCH_DEBOUNCE_MS = 350L
private const val GEO_NOTE_QUEUED_MESSAGE = "Нет сети — метка сохранена на устройстве и отправится сама"
private const val ROAD_REC_STEP_M = 15.0
private const val ROUTE_RECALC_M = 40.0
private const val PROBA_QUEUED_MESSAGE = "Нет сети — проба сохранена на телефоне и уйдёт на сервер сама"

class MapViewModel(application: Application) : AndroidViewModel(application) {
    private val hub = MapDataHub.getInstance(application)
    private val repository = hub.repository
    private val completedStore = CompletedWorkStore(application)
    private val botRepository = BotRepository(NetworkModule.api, SessionManager.getInstance(application))
    private val queueManager = OfflineQueueManager.getInstance(application)
    private val queueJson = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(MapUiState())
    val uiState = _uiState.asStateFlow()

    /** Читается один раз при создании карты, поэтому не часть state. */
    var camera: MapCamera? = null
        private set

    private var viewportJob: Job? = null
    private var lastViewport: Pair<DoubleArray, Double>? = null
    private var visibleCellKeys: List<String> = emptyList()
    private var pendingFit = false
    private var realLesoseki: List<MapShape> = emptyList()
    private var appliedDefault: String? = null

    /** Разобранные ячейки в памяти — при возврате в уже виденное место ничего не читается с диска. */
    private val cells = object : LinkedHashMap<String, List<MapShape>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MapShape>>?) = size > MAX_CELLS_IN_MEMORY
    }
    private val inFlight = HashMap<String, Deferred<Unit>>()
    private val cellLoads = Semaphore(PARALLEL_CELL_LOADS)

    private var searchJob: Job? = null
    private val probaGps = GpsAverager()
    private var focusCounter = 0
    private var lastPlaceAt: LatLon? = null
    private val roadGraphs = HashMap<Vehicle, RoadGraph>()
    private var routeJob: Job? = null
    private var lastDriveFocus: LatLon? = null

    init {
        viewModelScope.launch { hub.download.collect { _uiState.value = _uiState.value.copy(download = it) } }
        _uiState.value = _uiState.value.copy(
            offlineBasePath = hub.prefs.offlineBasePath?.takeIf { java.io.File(it).exists() },
            offlineBaseName = hub.prefs.offlineBasePath?.let { java.io.File(it).name },
        )
        loadLesnichestva()
        loadGeoNotes()
        // Метки из офлайн-очереди — сразу на карте; как только очередь их отправит, перечитываем свои метки.
        viewModelScope.launch {
            queueManager.pending.collect { pending ->
                val markers = pending.filter { it.type == PendingActionType.GEO_NOTE }.mapNotNull { action ->
                    runCatching { queueJson.decodeFromString<PendingGeoNotePayload>(action.payload) }.getOrNull()?.let {
                        GeoNoteMarker(
                            lat = it.lat,
                            lon = it.lon,
                            noteText = it.noteText,
                            kategoriya = it.kategoriya,
                            createdAt = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale("ru"))
                                .format(java.util.Date(action.createdAt)),
                            pending = true,
                        )
                    }
                }
                _uiState.value = _uiState.value.copy(pendingGeoNotes = markers)
            }
        }
        viewModelScope.launch {
            queueManager.completed.collect {
                if (it.type == PendingActionType.GEO_NOTE) loadGeoNotes(force = true)
                if (it.type == PendingActionType.KARTA_PROBA) currentNum()?.let { num -> loadProby(num, force = true) }
            }
        }
        // пробы, поставленные без сети, — сразу на карте (серым), пока очередь их не отправит
        viewModelScope.launch {
            queueManager.pending.collect { pending ->
                val shapes = pending.filter { it.type == PendingActionType.KARTA_PROBA }.mapNotNull { action ->
                    runCatching { queueJson.decodeFromString<PendingKartaProbaPayload>(action.payload) }.getOrNull()?.let {
                        pendingProbaShape(it.request)
                    }
                }
                _uiState.value = _uiState.value.copy(pendingProby = shapes)
            }
        }
        // приняли метку коллеги на экране уведомлений — перечитываем, не дожидаясь кэша
        viewModelScope.launch {
            var seen = IncomingMarks.version.value
            IncomingMarks.version.collect { v ->
                if (v != seen) {
                    seen = v
                    loadGeoNotes(force = true)
                }
            }
        }
        loadTasks()
        loadSklady()
        loadRoads()
        TrailStore.init(application)
        viewModelScope.launch { TrailStore.state.collect { _uiState.value = _uiState.value.copy(trail = it) } }
    }

    /** force — сразу после создания своей метки: кэш на 5 минут её бы ещё не знал. */
    fun loadGeoNotes(force: Boolean = false) {
        // метку коллеги приняли, пока карты не было, — кэш её ещё не знает
        val stale = IncomingMarks.version.value != IncomingMarks.mapSeenVersion
        IncomingMarks.mapSeenVersion = IncomingMarks.version.value
        viewModelScope.launch {
            repository.getGeoNotes(force || stale).fold(
                onSuccess = { _uiState.value = _uiState.value.copy(geoNotes = it, geoNotesError = null) },
                onFailure = { _uiState.value = _uiState.value.copy(geoNotesError = "Метки не загрузились: ${it.message}") },
            )
        }
    }

    private fun loadTasks() {
        viewModelScope.launch {
            botRepository.listWorkPlan().onSuccess { list ->
                _uiState.value = _uiState.value.copy(tasks = list)
            }
        }
    }

    private fun loadSklady() {
        viewModelScope.launch {
            repository.getSklady().onSuccess { _uiState.value = _uiState.value.copy(sklady = it) }
        }
    }

    /** Цвета по видам работ, статусы делянок и лесные культуры выбранного лесничества — лёгкие запросы. */
    private fun loadColors(num: Int, force: Boolean = false) {
        loadMozhnoSkryvat()
        viewModelScope.launch {
            repository.getWorkColors(num, force).onSuccess { _uiState.value = _uiState.value.copy(workColors = it) }
        }
        viewModelScope.launch {
            repository.getDelyankiForMap(force).onSuccess { refs ->
                _uiState.value = withDelyankaColors(_uiState.value.copy(delyankaRefs = refs))
            }
        }
        loadProby(num, force)
        viewModelScope.launch {
            repository.getLesokultury(num, force).onSuccess { list ->
                // выдел подсвечиваем целиком, только если у участка нет своего контура
                val kontury = list.mapNotNull { lk ->
                    val rings = lk.geometry?.let { g -> runCatching { g.toOuterRings() }.getOrNull() }.orEmpty()
                    if (rings.isEmpty()) null
                    else buildShape(ShapeKind.LESOKULTURY, lk.kvartal, lk.vydel, lkColor(lk), rings.map { ring ->
                        DoubleArray(ring.size * 2).also { arr -> ring.forEachIndexed { i, p -> arr[2 * i] = p.latitude; arr[2 * i + 1] = p.longitude } }
                    }, refId = lk.id)
                }
                _uiState.value = _uiState.value.copy(
                    // на выделе есть нарисованный контур культур — старый участок «во весь выдел»
                    // (из книги, без контура) выдел больше не обводит: одно место — один контур
                    lesokulturyKeys = kontury.map { MapRepository.vydelKey(it.kvartal, it.vydel.orEmpty()) }.toSet().let { sKonturom ->
                        list.filter { !it.hasKontur }.associate { MapRepository.vydelKey(it.kvartal, it.vydel) to lkColor(it) }
                            .filterKeys { it !in sKonturom }
                    },
                    lesokulturyKontury = kontury,
                    lesokulturyList = list,
                    lesokulturyLegend = list.map { lkColor(it) to (it.vidKultur ?: "Лесные культуры") }.distinct(),
                )
            }
        }
    }

    private var mozhnoSkryvatZagruzheno = false

    private fun loadMozhnoSkryvat() {
        if (mozhnoSkryvatZagruzheno) return
        mozhnoSkryvatZagruzheno = true
        viewModelScope.launch {
            botRepository.mozhnoSkryvatSKart().onSuccess { _uiState.value = _uiState.value.copy(mozhnoSkryvat = it) }
                .onFailure { mozhnoSkryvatZagruzheno = false }
        }
    }

    /**
     * «Скрыть с карт» из карточки: лесосека (делянка, лесосека ГИСлесхоза, участок культур)
     * пропадает и здесь, и в QGIS. Вернуть — на сайте: Настройки → «Карты: что не показывать».
     */
    fun hideSelected() {
        val sel = _uiState.value.selection ?: return
        val pometka = sel.pometka ?: return
        val num = currentNum() ?: return
        _uiState.value = _uiState.value.copy(skryvaem = true)
        viewModelScope.launch {
            botRepository.skrytSKart(pometka).fold(
                onSuccess = {
                    repository.getLesoseki(num, force = true).onSuccess { realLesoseki = it }
                    _uiState.value = _uiState.value.copy(
                        skryvaem = false, selection = null, cardOpen = false,
                        message = "Скрыто с карт (и в QGIS). Вернуть — на сайте: Настройки → «Карты: что не показывать»",
                    )
                    publishVydela()
                    loadColors(num, force = true)
                },
                onFailure = {
                    _uiState.value = _uiState.value.copy(skryvaem = false, message = "Не удалось скрыть: ${it.message}")
                },
            )
        }
    }

    /** Кнопка "Обновить" в слоях: цвета, метки, задачи — без перекачивания геометрии. */
    fun refreshOverlays() {
        val num = currentNum() ?: return
        loadColors(num, force = true)
        loadGeoNotes(force = true)
        loadTasks()
        loadRoads(force = true)
        // границы лесосек тоже: их меняют в QGIS («Опубликовать в Лесовод») и прячут «Скрыть с карт»;
        // раньше висели до 3 часов из кэша
        viewModelScope.launch {
            repository.getLesoseki(num, force = true).onSuccess {
                realLesoseki = it
                publishVydela()
            }
        }
        _uiState.value = _uiState.value.copy(message = "Лесосеки, цвета, метки, пробы, дороги и задачи обновлены")
    }

    fun setColorMode(mode: ColorMode) {
        _uiState.value = withDelyankaColors(_uiState.value.copy(colorMode = mode))
    }

    private fun lkColor(lk: LesokulturyMapDto): Int = parseColorOrNull(lk.vidKulturColor) ?: LESOKULTURY_COLOR

    /** Цвета делянок "кв|выд" -> цвет для режима раскраски и легенда к ним. */
    private fun withDelyankaColors(state: MapUiState): MapUiState {
        val colors = HashMap<String, Int>()
        val legend = LinkedHashMap<Int, String>()
        // на одном выделе может быть несколько делянок (архивная и новая) — берём последнюю
        // скрытые с карт (вручную, закрытые, по виду рубки — сервер vse83+) не красим
        state.delyankaRefs.filter { !it.skryta && lesnichestvoMatches(it.lesnichestvo, state.selectedLesnichestvo) }
            .sortedBy { it.delyankaId }
            .forEach { ref ->
                val kv = ref.kvartal?.trim().orEmpty()
                val vd = ref.vydel?.trim().orEmpty()
                if (kv.isEmpty() || vd.isEmpty()) return@forEach
                val (color, label) = when (state.colorMode) {
                    ColorMode.VID_RUBKI -> (parseColorOrNull(ref.vidRubkiColor) ?: NEIZVESTNO_COLOR) to
                        (ref.vidRubkiKod?.takeIf { it.isNotBlank() }?.let { "$it — ${ref.vidRubki}" } ?: "Вид рубки не указан")
                    ColorMode.GRUPPA -> (parseColorOrNull(ref.gruppaColor) ?: NEIZVESTNO_COLOR) to
                        (ref.gruppaLabel ?: "Вид пользования не указан")
                    else -> DelyankaStatus.fromCode(ref.statusRabot).color to ""
                }
                colors[MapRepository.vydelKey(kv, vd)] = color
                if (label.isNotEmpty()) legend[color] = label
            }
        return state.copy(delyankaStatusColors = colors, delyankaLegend = legend.map { it.key to it.value })
    }

    private fun currentNum(): Int? = _uiState.value.selectedLesnichestvo?.let { _uiState.value.lesnichestva[it] }

    fun dismissMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }

    /** Долгое нажатие на карту — открываем форму новой метки в этой точке. */
    fun startNoteDraft(lat: Double, lon: Double) {
        _uiState.value = _uiState.value.copy(noteDraft = GeoNoteDraft(lat = lat, lon = lon), selectedGeoNote = null)
    }

    fun updateNoteDraftText(text: String) {
        val draft = _uiState.value.noteDraft ?: return
        _uiState.value = _uiState.value.copy(noteDraft = draft.copy(text = text, error = null))
    }

    fun updateNoteDraftCategory(category: GeoNoteCategory) {
        val draft = _uiState.value.noteDraft ?: return
        _uiState.value = _uiState.value.copy(noteDraft = draft.copy(category = category, error = null))
    }

    // ------------------------------------------------- отправка меток коллегам ---

    fun openShare(note: GeoNoteMarker) {
        _uiState.value = _uiState.value.copy(share = GeoNoteShareState(note))
        viewModelScope.launch {
            botRepository.listCoworkers().fold(
                onSuccess = { list -> updateShare { it.copy(coworkers = list, loading = false) } },
                onFailure = { err ->
                    val text = if (err.message?.contains("404") == true || err.message?.contains("Not Found") == true)
                        "Сервер ещё не обновлён — отправка меток появится после обновления" else err.message
                    updateShare { it.copy(loading = false, error = text ?: "Не удалось загрузить сотрудников") }
                },
            )
        }
    }

    private fun updateShare(change: (GeoNoteShareState) -> GeoNoteShareState) {
        val share = _uiState.value.share ?: return
        _uiState.value = _uiState.value.copy(share = change(share))
    }

    fun toggleShareRecipient(id: Int) = updateShare {
        it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id, error = null)
    }

    fun updateShareKomment(text: String) = updateShare { it.copy(komment = text.take(300)) }

    fun closeShare() {
        _uiState.value = _uiState.value.copy(share = null)
    }

    fun sendShare() {
        val share = _uiState.value.share ?: return
        if (share.selected.isEmpty() || share.sending) return
        updateShare { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            botRepository.shareGeoNote(share.note.id, share.selected.toList(), share.komment).fold(
                onSuccess = { result ->
                    val novye = result.otpravleno.filterNot { it.uzhePrinyata }.map { it.fio }
                    val uzhe = result.otpravleno.filter { it.uzhePrinyata }.map { it.fio }
                    val text = buildList {
                        if (novye.isNotEmpty()) add("Метка отправлена: ${novye.joinToString(", ")}")
                        if (uzhe.isNotEmpty()) add("уже есть у: ${uzhe.joinToString(", ")}")
                    }.joinToString("; ")
                    _uiState.value = _uiState.value.copy(share = null, message = text.ifEmpty { "Метка отправлена" })
                },
                onFailure = { err -> updateShare { it.copy(sending = false, error = err.message ?: "Не удалось отправить") } },
            )
        }
    }

    fun deleteGeoNote(note: GeoNoteMarker) {
        // метка коллеги: не удаляем у автора, а убираем со своей карты
        val shareId = note.shareId
        if (shareId != null) {
            viewModelScope.launch {
                botRepository.answerGeoNoteShare(shareId, accept = false).fold(
                    onSuccess = {
                        _uiState.value = _uiState.value.copy(
                            selectedGeoNote = null,
                            geoNotes = _uiState.value.geoNotes.filterNot { it.id == note.id },
                            message = "Метка убрана с вашей карты",
                        )
                        loadGeoNotes(force = true)
                    },
                    onFailure = { _uiState.value = _uiState.value.copy(message = it.message ?: "Не удалось убрать метку") },
                )
            }
            return
        }
        viewModelScope.launch {
            botRepository.deleteGeoNote(note.id).fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(
                        selectedGeoNote = null,
                        geoNotes = _uiState.value.geoNotes.filterNot { it.id == note.id },
                        message = "Метка удалена",
                    )
                    loadGeoNotes(force = true)
                },
                onFailure = { _uiState.value = _uiState.value.copy(message = it.message ?: "Не удалось удалить метку") },
            )
        }
    }

    fun updateNoteDraftPhoto(uri: Uri?) {
        val draft = _uiState.value.noteDraft ?: return
        _uiState.value = _uiState.value.copy(noteDraft = draft.copy(photoUri = uri))
    }

    fun dismissNoteDraft() {
        _uiState.value = _uiState.value.copy(noteDraft = null)
    }

    fun submitNoteDraft() {
        val draft = _uiState.value.noteDraft ?: return
        if (draft.text.isBlank() && draft.photoUri == null && draft.category == GeoNoteCategory.ZAMETKA) {
            _uiState.value = _uiState.value.copy(noteDraft = draft.copy(error = "Добавьте текст, фото или выберите тип метки"))
            return
        }
        _uiState.value = _uiState.value.copy(noteDraft = draft.copy(isSubmitting = true, error = null))
        viewModelScope.launchMobile() launch@ {
            val noteText = draft.text.trim().takeIf { it.isNotBlank() }
            var photoPath: String? = null
            if (draft.photoUri != null) {
                val uploadResult = botRepository.uploadPhoto(getApplication<Application>(), draft.photoUri)
                if (uploadResult.exceptionOrNull() is ConnectivityException) {
                    queueManager.enqueueGeoNote(draft.lat, draft.lon, noteText, draft.category.code, draft.photoUri, null)
                    _uiState.value = _uiState.value.copy(noteDraft = null, message = GEO_NOTE_QUEUED_MESSAGE)
                    return@launch
                }
                uploadResult.onFailure { err ->
                    _uiState.value.noteDraft?.let {
                        _uiState.value = _uiState.value.copy(
                            noteDraft = it.copy(isSubmitting = false, error = err.message ?: "Не удалось загрузить фото"),
                        )
                    }
                    return@launch
                }
                photoPath = uploadResult.getOrNull()
            }
            val result = botRepository.submitGeoNote(draft.lat, draft.lon, noteText, photoPath, draft.category.code)
            if (result.exceptionOrNull() is ConnectivityException) {
                queueManager.enqueueGeoNote(draft.lat, draft.lon, noteText, draft.category.code, null, photoPath)
                _uiState.value = _uiState.value.copy(noteDraft = null, message = GEO_NOTE_QUEUED_MESSAGE)
                return@launch
            }
            result.fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(noteDraft = null, message = "Метка сохранена")
                    loadGeoNotes(force = true)
                },
                onFailure = { err ->
                    _uiState.value.noteDraft?.let {
                        _uiState.value = _uiState.value.copy(
                            noteDraft = it.copy(isSubmitting = false, error = err.message ?: "Не удалось сохранить метку"),
                        )
                    }
                },
            )
        }
    }

    fun onGeoNoteTap(note: GeoNoteMarker) {
        _uiState.value = _uiState.value.copy(selectedGeoNote = note, noteDraft = null)
    }

    fun dismissGeoNotePopup() {
        _uiState.value = _uiState.value.copy(selectedGeoNote = null)
    }

    fun loadLesnichestva() {
        viewModelScope.launch {
            val result = repository.listLesnichestva(onStale = { map -> viewModelScope.launch { onLesnichestva(map) } })
            result.fold(
                onSuccess = { onLesnichestva(it) },
                onFailure = { _uiState.value = _uiState.value.copy(error = it.message) },
            )
        }
    }

    private fun onLesnichestva(map: Map<String, Int>) {
        val firstTime = _uiState.value.selectedLesnichestvo == null
        if (!firstTime && _uiState.value.lesnichestva == map) return

        // лесничество по умолчанию задаётся в профиле; нет такого — берём первое из списка
        val default = hub.prefs.defaultLesnichestvo?.takeIf { it in map }
        val preselected = _uiState.value.selectedLesnichestvo ?: default ?: map.keys.firstOrNull()
        appliedDefault = hub.prefs.defaultLesnichestvo
        _uiState.value = _uiState.value.copy(lesnichestva = map, selectedLesnichestvo = preselected, error = null)
        refreshCompleted()
        if (firstTime) preselected?.let { loadLayers(it) }
    }

    private fun onLayersRequested(name: String) {
        _uiState.value.lesnichestva[name]?.let { loadColors(it) }
    }

    /** Зовём при возврате на экран: если в профиле сменили лесничество по умолчанию — переключаемся на него. */
    fun applyDefaultIfChanged() {
        val default = hub.prefs.defaultLesnichestvo
        if (default == appliedDefault) return
        appliedDefault = default
        if (default != null && default in _uiState.value.lesnichestva) selectLesnichestvo(default)
    }

    fun selectLesnichestvo(name: String) {
        if (name == _uiState.value.selectedLesnichestvo) return
        camera = null
        _uiState.value = _uiState.value.copy(selectedLesnichestvo = name, vydela = emptyList(), selection = null, cardOpen = false)
        refreshCompleted()
        loadLayers(name)
    }

    /** "Скачать карту": лесничество целиком сохраняется на устройство (и заодно обновляется). */
    fun downloadCurrent() {
        val name = _uiState.value.selectedLesnichestvo ?: return
        val num = _uiState.value.lesnichestva[name] ?: return
        hub.downloadLesnichestvo(name, num)
    }

    /**
     * Кварталы и лесосеки — небольшие слои, читаются с диска целиком. Выделы весят до ~56 МБ на
     * лесничество, поэтому их тянем только кусками под видимую область (см. [onViewportChanged]).
     */
    private fun loadLayers(name: String) {
        val num = _uiState.value.lesnichestva[name] ?: return
        onLayersRequested(name)
        pendingFit = true
        _uiState.value = _uiState.value.copy(isLoadingLayers = true, error = null)
        viewModelScope.launch {
            val kvartalyJob = async {
                repository.getKvartaly(num, onStale = { stale -> viewModelScope.launch { deliverKvartaly(stale) } })
            }
            val lesosekiJob = async { repository.getLesoseki(num) }
            val kvartalyResult = kvartalyJob.await()
            realLesoseki = lesosekiJob.await().getOrDefault(emptyList())

            kvartalyResult.getOrNull()?.let { deliverKvartaly(it) }
            _uiState.value = _uiState.value.copy(isLoadingLayers = false, error = kvartalyResult.exceptionOrNull()?.message)
            publishVydela()
            lastViewport?.let { (box, zoom) -> loadViewport(box, zoom) }
        }
    }

    private fun deliverKvartaly(shapes: List<MapShape>) {
        val fit = pendingFit && shapes.isNotEmpty()
        if (fit) pendingFit = false
        _uiState.value = _uiState.value.copy(
            kvartaly = shapes,
            fitToken = _uiState.value.fitToken + if (fit) 1 else 0,
        )
    }

    /** Зовёт ForestMapView, когда пользователь подвинул/масштабировал карту (с задержкой на себе). */
    fun onViewportChanged(bbox: String, zoom: Double, latitude: Double, longitude: Double) {
        camera = MapCamera(latitude, longitude, zoom)
        val parts = bbox.split(',').mapNotNull { it.toDoubleOrNull() }
        if (parts.size != 4) return
        val box = parts.toDoubleArray() // west, south, east, north
        lastViewport = box to zoom
        loadViewport(box, zoom)
    }

    private fun loadViewport(box: DoubleArray, zoom: Double) {
        val name = _uiState.value.selectedLesnichestvo ?: return
        val num = _uiState.value.lesnichestva[name] ?: return

        viewportJob?.cancel()
        val tier = if (zoom < FINE_TIER_ZOOM) CellTier.COARSE else CellTier.FINE
        val ixRange = floor(box[0] / tier.degrees).toInt()..floor(box[2] / tier.degrees).toInt()
        val iyRange = floor(box[1] / tier.degrees).toInt()..floor(box[3] / tier.degrees).toInt()

        if (zoom < MIN_VYDELA_ZOOM || (ixRange.last - ixRange.first + 1) * (iyRange.last - iyRange.first + 1) > MAX_CELLS_PER_VIEW) {
            visibleCellKeys = emptyList()
            publishVydela()
            return
        }

        val wanted = buildList {
            for (ix in ixRange) for (iy in iyRange) add(Triple(ix, iy, repository.cellKey(num, tier, ix, iy)))
        }
        visibleCellKeys = wanted.map { it.third }
        publishVydela()

        viewportJob = viewModelScope.launch {
            wanted.filter { (_, _, key) -> synchronized(cells) { key !in cells } }
                .map { (ix, iy, key) -> loadCell(num, tier, ix, iy, key) }
                .forEach { it.await() }
        }
    }

    /** Одна ячейка = один запрос; если она уже качается, второй раз не запрашиваем (и сдвиг карты её не отменяет). */
    private fun loadCell(num: Int, tier: CellTier, ix: Int, iy: Int, key: String): Deferred<Unit> =
        inFlight.getOrPut(key) {
            viewModelScope.async {
                cellLoads.withPermit {
                    val result = repository.getVydelaCell(num, tier, ix, iy, onStale = { stale ->
                        viewModelScope.launch { putCell(key, stale) }
                    })
                    result.fold(
                        onSuccess = {
                            putCell(key, it)
                            if (_uiState.value.error == OFFLINE_MESSAGE) _uiState.value = _uiState.value.copy(error = null)
                        },
                        onFailure = { if (_uiState.value.error == null) _uiState.value = _uiState.value.copy(error = OFFLINE_MESSAGE) },
                    )
                }
            }.also { deferred -> deferred.invokeOnCompletion { inFlight.remove(key) } }
        }

    private fun putCell(key: String, shapes: List<MapShape>) {
        synchronized(cells) { cells[key] = shapes }
        publishVydela()
    }

    /** Склеиваем ячейки, видимые сейчас; выдел на границе двух ячеек приходит дважды — оставляем один. */
    private fun publishVydela() {
        val seen = HashSet<String>()
        val merged = ArrayList<MapShape>()
        synchronized(cells) {
            for (key in visibleCellKeys) cells[key]?.forEach { if (seen.add(it.key)) merged.add(it) }
        }
        val useFallback = realLesoseki.isEmpty()
        _uiState.value = _uiState.value.copy(
            vydela = merged,
            lesoseki = if (useFallback) fallbackLesosekiFrom(merged) else realLesoseki,
            usedFallbackRectangles = useFallback,
        )
    }

    /**
     * Первый тап по выделу/делянке — только выделяем (заливка на карте: человек видит, на каком он
     * участке). Второй тап по тому же — открываем таксацию. Тап по другому — выделение переезжает.
     */
    fun onShapeTap(shape: MapShape) {
        val tapped = if (shape.kind == ShapeKind.LESOKULTURY) {
            // свой контур несёт id участка; культуры во весь выдел — ищем участок по кв./выд.
            val id = shape.refId ?: _uiState.value.lesokulturyList
                .filter { !it.hasKontur && it.kvartal == shape.kvartal && it.vydel == shape.vydel }
                .maxByOrNull { it.godSozdaniya.orEmpty() }?.id
            MapSelection(shape.kvartal, shape.vydel, shape.kind, refId = id, ownKontur = shape.refId != null,
                pometka = id?.let { "lk:$it" })
        } else {
            // делянка Лесовода на этом кв./выд. (не скрытая) — для «Скрыть с карт» и пометки л/к
            val ref = shape.vydel?.let { vd ->
                findDelyanka(_uiState.value.delyankaRefs.filter { !it.skryta }, shape.kvartal, vd, _uiState.value.selectedLesnichestvo)
            }
            val pometka = when (shape.kind) {
                ShapeKind.LESOSEKA -> shape.pometka ?: ref?.let { "delyanka:${it.delyankaId}" }
                ShapeKind.VYDEL -> ref?.let { "delyanka:${it.delyankaId}" }
                else -> null
            }
            val lk = shape.kind != ShapeKind.KVARTAL && (shape.lk || ref?.lesokultury == true)
            MapSelection(shape.kvartal, shape.vydel, shape.kind, pometka = pometka, lk = lk,
                lkInfo = ref?.lkInfo?.takeIf { lk && it.isNotBlank() })
        }
        if (_uiState.value.selection == tapped) {
            openSelected()
        } else {
            _uiState.value = _uiState.value.copy(
                selection = tapped,
                cardOpen = false,
                isLoadingCard = false,
                selectedCard = null, selectedDelyanka = null, selectedLesokultury = null, cardNotice = null,
                cardError = null,
                selectedKvartalLabel = null,
            )
        }
    }

    /**
     * Открыть карточку выбранного объекта (второй тап или нажатие на подсказку). Если на этом
     * кв./выд. заведена делянка — показываем данные самой делянки (GET /api/delyanki/{id}), а не
     * общую таксацию выдела: они из документа МДО и могут отличаться. Таксация выдела — только
     * когда делянки на нём нет.
     */
    fun openSelected() {
        val selection = _uiState.value.selection ?: return
        if (_uiState.value.cardOpen) return
        val vydel = selection.vydel
        if (vydel != null) loadHistory(selection.kvartal, vydel)
        if (vydel == null) {
            _uiState.value = _uiState.value.copy(cardOpen = true, selectedKvartalLabel = "Квартал ${selection.kvartal}")
            return
        }
        if (selection.kind == ShapeKind.LESOKULTURY) {
            openLesokultury(selection)
            return
        }
        _uiState.value = _uiState.value.copy(
            cardOpen = true,
            isLoadingCard = true,
            cardError = null,
            selectedCard = null,
            selectedDelyanka = null,
            cardNotice = null,
        )
        viewModelScope.launch {
            val lesnichestvo = _uiState.value.selectedLesnichestvo
            val refs = repository.getDelyankiForMap()
            val ref = refs.getOrNull()?.let { findDelyanka(it, selection.kvartal, vydel, lesnichestvo) }

            val next: MapUiState = when {
                refs.isFailure -> _uiState.value.copy(isLoadingCard = false, cardError = refs.exceptionOrNull()?.message)
                ref != null -> repository.getDelyanka(ref.delyankaId).fold(
                    onSuccess = { json ->
                        val card = json.toDelyankaCard(ref.delyankaId, selection.kvartal, vydel)
                        if (card != null) _uiState.value.copy(isLoadingCard = false, selectedDelyanka = card)
                        else _uiState.value.copy(isLoadingCard = false, cardNotice = "В делянке «${ref.nazvanie.orEmpty()}» нет данных по этому выделу")
                    },
                    onFailure = { _uiState.value.copy(isLoadingCard = false, cardError = it.message) },
                )
                selection.kind == ShapeKind.LESOSEKA ->
                    _uiState.value.copy(isLoadingCard = false, cardNotice = "Этот контур пришёл из ГИСлесхоза или загруженного файла, делянки в Лесоводе на нём нет. " +
                        "Удалили в QGIS? Нажмите там «Опубликовать в Лесовод», потом здесь «Слои» → «Обновить». " +
                        "Старый файл, загруженный руками, удаляется на сайте: Настройки → «Карты: что не показывать».")
                else -> repository.getVydelCard(selection.kvartal, vydel, lesnichestvo).fold(
                    onSuccess = { _uiState.value.copy(isLoadingCard = false, selectedCard = it.toVydelCard()) },
                    onFailure = { _uiState.value.copy(isLoadingCard = false, cardError = it.message) },
                )
            }
            if (_uiState.value.selection != selection) return@launch // пока грузили, выбрали другое
            _uiState.value = next
        }
    }

    /** Карточка участка культур: подробная с сервера, без связи / со старым сервером — то, что есть в слое. */
    private fun openLesokultury(selection: MapSelection) {
        val id = selection.refId
        val fromLayer = _uiState.value.lesokulturyList.firstOrNull { it.id == id }?.toKartochka()
        _uiState.value = _uiState.value.copy(
            cardOpen = true, isLoadingCard = true, cardError = null,
            selectedCard = null, selectedDelyanka = null, selectedLesokultury = null, cardNotice = null,
        )
        if (id == null) {
            _uiState.value = _uiState.value.copy(isLoadingCard = false, cardNotice = "Участок лесных культур не найден — обновите слои")
            return
        }
        viewModelScope.launch {
            val card = repository.getLesokulturyKartochka(id).getOrNull() ?: fromLayer
            if (_uiState.value.selection != selection) return@launch
            _uiState.value = if (card != null) _uiState.value.copy(isLoadingCard = false, selectedLesokultury = card)
            else _uiState.value.copy(isLoadingCard = false, cardError = "Не удалось загрузить участок лесных культур")
        }
    }

    /** Из карточки культур: «Таксация выдела» / «Делянка на выделе» — тот же кв./выд. другим объектом. */
    fun showSelectedAs(kind: ShapeKind) {
        val sel = _uiState.value.selection ?: return
        _uiState.value = _uiState.value.copy(selection = MapSelection(sel.kvartal, sel.vydel, kind), cardOpen = false)
        openSelected()
    }

    /** Есть ли на выбранном кв./выд. заведённая делянка — для кнопки в карточке культур. */
    fun selectedHasDelyanka(): Boolean {
        val sel = _uiState.value.selection ?: return false
        val vydel = sel.vydel ?: return false
        return findDelyanka(_uiState.value.delyankaRefs, sel.kvartal, vydel, _uiState.value.selectedLesnichestvo) != null
    }

    /** Делянка на этом кв./выд.; если их несколько (архивная и новая) — берём последнюю заведённую. */
    private fun findDelyanka(refs: List<DelyankaMapRefDto>, kvartal: String, vydel: String, lesnichestvo: String?): DelyankaMapRefDto? =
        refs.filter {
            it.kvartal?.trim() == kvartal.trim() && it.vydel?.trim() == vydel.trim() && lesnichestvoMatches(it.lesnichestvo, lesnichestvo)
        }.maxByOrNull { it.delyankaId }

    private fun lesnichestvoMatches(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return true
        return a.contains(b, ignoreCase = true) || b.contains(a, ignoreCase = true)
    }

    private fun loadHistory(kvartal: String, vydel: String) {
        _uiState.value = _uiState.value.copy(history = null, historyLoading = true)
        viewModelScope.launch {
            val result = repository.getVydelHistory(currentNum(), kvartal, vydel)
            val sel = _uiState.value.selection
            if (sel == null || sel.kvartal != kvartal || sel.vydel != vydel) return@launch
            _uiState.value = _uiState.value.copy(history = result.getOrNull(), historyLoading = false)
        }
    }

    /** Зовём при возврате на экран: отметки о выполнении могли появиться на вкладке задач. */
    fun refreshCompleted() {
        _uiState.value = _uiState.value.copy(completed = completedStore.keysFor(_uiState.value.selectedLesnichestvo))
    }

    fun setLayers(layers: MapLayers) {
        _uiState.value = _uiState.value.copy(layers = layers)
    }

    /** Закрыть карточку, но оставить участок выделенным. */
    fun closeCard() {
        _uiState.value = _uiState.value.copy(cardOpen = false, isLoadingCard = false, selectedCard = null, selectedDelyanka = null, selectedLesokultury = null, cardNotice = null, cardError = null, selectedKvartalLabel = null)
    }

    /** Снять выделение совсем. */
    fun clearSelection() {
        _uiState.value = _uiState.value.copy(
            selection = null,
            selectedRoad = null,
            cardOpen = false,
            isLoadingCard = false,
            selectedCard = null, selectedDelyanka = null, selectedLesokultury = null, cardNotice = null,
            cardError = null,
            selectedKvartalLabel = null,
        )
    }

    // ------------------------------------------------------------------ где я ---

    /** ForestMapView присылает каждую новую GPS-точку (пока открыта карта). */
    fun onLocationFix(lat: Double, lon: Double, accuracy: Float?) {
        val here = LatLon(lat, lon)
        var state = _uiState.value.copy(myLocation = here, myAccuracy = accuracy)

        // обмер обходом: точка в трек, если GPS точный и человек сдвинулся
        val walk = state.walk
        if (walk.recording && (accuracy == null || accuracy <= WALK_MAX_ACCURACY_M)) {
            val last = walk.points.lastOrNull()
            if (last == null || distanceMeters(last, here) >= WALK_MIN_STEP_M) {
                state = state.copy(walk = walk.copy(points = walk.points + here))
            }
        }
        // проба: центр — среднее GPS-точек, пока человек стоит на месте
        val draft = state.probaDraft
        if (draft != null && draft.averaging && draft.forma != ProbaForma.KONTUR && probaGps.add(lat, lon, accuracy)) {
            val center = probaGps.center
            state = state.copy(
                probaDraft = draft.copy(
                    center = center,
                    fixes = probaGps.count,
                    accuracy = probaGps.accuracy,
                    averaging = !probaGps.full,
                    uchastokId = if (draft.uchastokAuto && center != null) autoUchastok(center) else draft.uchastokId,
                ),
            )
        }
        // новая дорога «записью проездом»: точка каждые 15 м
        val road = state.roadDraft
        if (road != null && road.recording && (accuracy == null || accuracy <= WALK_MAX_ACCURACY_M)) {
            val last = road.points.lastOrNull()
            if (last == null || distanceMeters(last, here) >= ROAD_REC_STEP_M) {
                state = state.copy(roadDraft = road.copy(points = road.points + here))
            }
        }
        _uiState.value = state

        TrailStore.onFix(here, accuracy)
        // «Поехали»: карта едет за мной (не на каждую точку, а раз в 30 м — чтобы не дёргалась)
        if (state.driving) {
            val lf = lastDriveFocus
            if (lf == null || distanceMeters(lf, here) >= 30.0) {
                lastDriveFocus = here
                setFocus(here, 16.5)
            }
        }
        // ушли с маршрута — перестраиваем
        if (state.navTarget != null && !state.routeLoading) {
            val route = state.route
            val off = route == null || (distanceMeters(route.start, here) > ROUTE_RECALC_M && route.guidance(here).offRouteMeters > ROUTE_RECALC_M)
            if (off) recomputeRoute()
        }

        // квартал/выдел под ногами — не на каждый сдвиг, а когда отошли на 15 м
        val prev = lastPlaceAt
        if (prev == null || distanceMeters(prev, here) >= PLACE_MIN_MOVE_M) {
            lastPlaceAt = here
            updatePlace(here)
        }
    }

    private fun updatePlace(here: LatLon) {
        val state = _uiState.value
        val vydel = state.vydela.lastOrNull { it.contains(here.lat, here.lon) }
        val kvartal = vydel?.kvartal ?: state.kvartaly.lastOrNull { it.contains(here.lat, here.lon) }?.kvartal
        val place = kvartal?.let { Place(state.selectedLesnichestvo, it, vydel?.vydel) }
        CurrentPlace.update(place)
        if (place != state.here) _uiState.value = _uiState.value.copy(here = place)
    }

    /** Тап по плашке "Вы в кв. …" — выделяем этот выдел и открываем его карточку. */
    fun openHere() {
        val place = _uiState.value.here ?: return
        val kind = if (place.vydel != null) ShapeKind.VYDEL else ShapeKind.KVARTAL
        _uiState.value = _uiState.value.copy(selection = MapSelection(place.kvartal, place.vydel, kind), cardOpen = false)
        openSelected()
    }

    // ------------------------------------------------------ веди до делянки ---

    /** Центр выбранного объекта (для "Вести сюда", навигатора и "Поделиться"). */
    fun selectedPoint(): LatLon? {
        val sel = _uiState.value.selection ?: return null
        val state = _uiState.value
        val shapes = when (sel.kind) {
            ShapeKind.KVARTAL -> state.kvartaly
            ShapeKind.VYDEL -> state.vydela
            ShapeKind.LESOSEKA -> state.lesoseki
            ShapeKind.LESOKULTURY -> if (sel.ownKontur) state.lesokulturyKontury.filter { it.refId == sel.refId } else state.vydela
        }
        val shape = shapes.lastOrNull { it.kvartal == sel.kvartal && it.vydel == sel.vydel } ?: return null
        return LatLon(shape.labelLat, shape.labelLon)
    }

    fun navigateTo(point: LatLon, label: String) {
        _uiState.value = _uiState.value.copy(navTarget = NavTarget(point, label), cardOpen = false, route = null, driving = false)
        recomputeRoute()
    }

    fun navigateToSelected(label: String) {
        selectedPoint()?.let { navigateTo(it, label) }
    }

    fun stopNavigation() {
        routeJob?.cancel()
        _uiState.value = _uiState.value.copy(navTarget = null, route = null, routeLoading = false, driving = false)
    }

    // ---------------------------------------------------------------- поиск ---

    fun openSearch(open: Boolean) {
        _uiState.value = _uiState.value.copy(search = if (open) _uiState.value.search.copy(open = true) else SearchState())
    }

    fun onSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(search = _uiState.value.search.copy(query = query, error = null))
        searchJob?.cancel()
        val q = query.trim()
        if (q.isEmpty()) {
            _uiState.value = _uiState.value.copy(search = _uiState.value.search.copy(results = emptyList(), loading = false))
            return
        }
        // кварталы лесничества уже в телефоне — их находим сразу и без связи
        val local = _uiState.value.kvartaly
            .filter { it.kvartal == q || (q.length >= 2 && it.kvartal.startsWith(q)) }
            .distinctBy { it.kvartal }
            .take(5)
            .map { SearchItem("kvartal", "Квартал ${it.kvartal}", "есть на карте", it.kvartal, null) }
        _uiState.value = _uiState.value.copy(search = _uiState.value.search.copy(results = local, loading = true))
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            repository.search(q, currentNum()).fold(
                onSuccess = { remote ->
                    val items = remote.map { r ->
                        SearchItem(r.type, r.title, r.subtitle, r.kvartal, r.vydel)
                    }
                    val merged = (local + items.filterNot { it.kind == "kvartal" && local.any { l -> l.kvartal == it.kvartal } })
                    _uiState.value = _uiState.value.copy(search = _uiState.value.search.copy(results = merged, loading = false))
                },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(
                        search = _uiState.value.search.copy(loading = false, error = if (local.isEmpty()) err.message else null),
                    )
                },
            )
        }
    }

    /** Результат поиска/задача: перелетаем туда и выделяем объект. */
    fun goTo(item: SearchItem) {
        val kvartal = item.kvartal ?: return
        _uiState.value = _uiState.value.copy(search = SearchState(), tasksOpen = false)
        focusOn(kvartal, item.vydel, openCard = true)
    }

    private fun focusOn(kvartal: String, vydel: String?, openCard: Boolean) {
        val state = _uiState.value
        val kind = if (vydel != null) ShapeKind.VYDEL else ShapeKind.KVARTAL
        _uiState.value = state.copy(selection = MapSelection(kvartal, vydel, kind), cardOpen = false)

        val loaded = (if (vydel != null) state.vydela.lastOrNull { it.kvartal == kvartal && it.vydel == vydel } else null)
            ?: state.kvartaly.lastOrNull { it.kvartal == kvartal && vydel == null }
        if (loaded != null) {
            setFocus(LatLon(loaded.labelLat, loaded.labelLon), if (vydel != null) 16.0 else 14.0)
            if (openCard) openSelected()
            return
        }
        val num = currentNum() ?: return
        if (vydel == null) {
            _uiState.value = _uiState.value.copy(message = "Квартал $kvartal не найден в этом лесничестве")
            return
        }
        viewModelScope.launch {
            val loc = repository.getVydelLocation(num, kvartal, vydel).getOrNull()
            if (loc?.found == true && loc.lat != null && loc.lon != null) {
                setFocus(LatLon(loc.lat, loc.lon), 16.0)
                if (openCard) openSelected()
            } else {
                // выдела нет в слое — хотя бы к кварталу
                val kv = _uiState.value.kvartaly.lastOrNull { it.kvartal == kvartal }
                if (kv != null) setFocus(LatLon(kv.labelLat, kv.labelLon), 14.0)
                _uiState.value = _uiState.value.copy(message = "Выдел $vydel не найден на карте — показан квартал $kvartal")
            }
        }
    }

    private fun setFocus(point: LatLon, zoom: Double) {
        focusCounter += 1
        _uiState.value = _uiState.value.copy(focus = MapFocus(point, zoom, focusCounter))
    }

    // ------------------------------------------------ сторож, азимут, SOS ---

    /** Контур выбранного объекта (выдел, делянка, культуры) — для сторожа границы. */
    private fun selectedShape(): MapShape? {
        val sel = _uiState.value.selection ?: return null
        val state = _uiState.value
        val shapes = when (sel.kind) {
            ShapeKind.KVARTAL -> state.kvartaly
            ShapeKind.VYDEL -> state.vydela
            ShapeKind.LESOSEKA -> state.lesoseki
            ShapeKind.LESOKULTURY -> if (sel.ownKontur) state.lesokulturyKontury.filter { it.refId == sel.refId } else state.vydela
        }
        return shapes.lastOrNull { it.kvartal == sel.kvartal && it.vydel == sel.vydel }
    }

    fun canGuardSelected(): Boolean = selectedShape() != null

    fun startGuardOnSelected() {
        val sel = _uiState.value.selection ?: return
        val shape = selectedShape() ?: return
        val what = when (sel.kind) {
            ShapeKind.LESOSEKA -> "Делянка"
            ShapeKind.LESOKULTURY -> "Культуры"
            ShapeKind.KVARTAL -> "Квартал"
            ShapeKind.VYDEL -> "Выдел"
        }
        val title = "$what, кв. ${sel.kvartal}" + (sel.vydel?.let { ", выд. $it" } ?: "")
        _uiState.value = _uiState.value.copy(guard = GuardState(shape, title), cardOpen = false, message = "Сторож включён: скажу, когда граница рядом")
    }

    fun stopGuard() {
        _uiState.value = _uiState.value.copy(guard = null)
    }

    /** Полноэкранный азимут к текущей цели «Вести сюда». */
    fun startAzimuth() {
        val t = _uiState.value.navTarget ?: return
        _uiState.value = _uiState.value.copy(azimuth = AzimuthState(_uiState.value.myLocation, t.point, t.label))
    }

    fun stopAzimuth() {
        _uiState.value = _uiState.value.copy(azimuth = null)
    }

    fun openSos(open: Boolean) {
        val cur = _uiState.value.sos
        if (!open && cur?.phase == SosPhase.SENDING) return
        _uiState.value = _uiState.value.copy(sos = if (open) SosState() else null)
    }

    /**
     * Тревога: ставим метку «SOS» в моей точке и сразу отправляем её мастерам/лесничему
     * (тот же путь, что «Отправить метку коллеге»: у них придёт уведомление с местом).
     */
    fun sendSos() {
        val state = _uiState.value
        val me = state.myLocation
        if (me == null) {
            _uiState.value = state.copy(sos = SosState(SosPhase.FAILED, error = "Нет GPS, место не определить. Звоните 112 или мастеру."))
            return
        }
        _uiState.value = state.copy(sos = SosState(SosPhase.SENDING))
        viewModelScope.launchMobile() launch@ {
            val stamp = java.text.SimpleDateFormat("HH:mm", java.util.Locale("ru")).format(java.util.Date())
            val text = "🆘 SOS! Нужна помощь. " + (state.here?.label?.let { "$it. " } ?: "") + "($stamp)"
            val res = botRepository.submitGeoNote(me.lat, me.lon, text, null, GeoNoteCategory.ZAMETKA.code)
            if (res.isFailure) {
                val offline = res.exceptionOrNull() is ConnectivityException
                if (offline) queueManager.enqueueGeoNote(me.lat, me.lon, text, GeoNoteCategory.ZAMETKA.code, null, null)
                _uiState.value = _uiState.value.copy(
                    sos = SosState(
                        SosPhase.FAILED,
                        error = if (offline) "Нет связи. Метка SOS уйдёт сама, когда появится сеть. Сейчас звоните 112 или отправьте СМС."
                        else "Не отправилось: ${res.exceptionOrNull()?.message}. Звоните 112 или отправьте СМС.",
                    ),
                )
                return@launch
            }
            val notes = repository.getGeoNotes(true).getOrNull()
            if (notes != null) _uiState.value = _uiState.value.copy(geoNotes = notes)
            val id = notes?.filter { it.noteText == text }?.maxByOrNull { it.id }?.id
            val coworkers = botRepository.listCoworkers().getOrNull().orEmpty()
            val bossWords = listOf("мастер", "лесничий", "помощник", "инженер", "начальник", "директор")
            val bosses = coworkers.filter { c -> val d = c.dolzhnost.orEmpty().lowercase(); bossWords.any { it in d } }
            val to = bosses.ifEmpty { coworkers }
            var sent = false
            if (id != null && to.isNotEmpty()) {
                sent = botRepository.shareGeoNote(id, to.map { it.id }, "SOS! Нужна помощь").isSuccess
            }
            _uiState.value = _uiState.value.copy(
                sos = if (sent) SosState(SosPhase.SENT, sentTo = to.map { c -> c.fio + (c.dolzhnost?.let { " ($it)" } ?: "") })
                else SosState(SosPhase.FAILED, error = "Метка SOS на карте стоит, но разослать не вышло. Звоните 112 или отправьте СМС."),
            )
        }
    }

    // ---------------------------------------------------------- что рядом ---

    fun openNearby(open: Boolean) {
        _uiState.value = _uiState.value.copy(
            nearbyOpen = open,
            cardOpen = if (open) false else _uiState.value.cardOpen,
            selectedGeoNote = if (open) null else _uiState.value.selectedGeoNote,
            selectedProba = if (open) null else _uiState.value.selectedProba,
            tasksOpen = if (open) false else _uiState.value.tasksOpen,
        )
    }

    /** Ближайшие ко мне объекты, самые близкие сверху. Без GPS — пусто. */
    fun nearby(limit: Int = 15): List<NearbyItem> {
        val state = _uiState.value
        val me = state.myLocation ?: return emptyList()
        val out = ArrayList<NearbyItem>()

        fun shapeItem(shape: MapShape, kind: NearbyKind, title: String, subtitle: String?) {
            val inside = shape.contains(me.lat, me.lon)
            var best = Double.MAX_VALUE
            var bestPoint = LatLon(shape.labelLat, shape.labelLon)
            for (ring in shape.rings) {
                var i = 0
                while (i + 1 < ring.size) {
                    val p = LatLon(ring[i], ring[i + 1])
                    val d = distanceMeters(me, p)
                    if (d < best) { best = d; bestPoint = p }
                    i += 2
                }
            }
            val target = if (inside) LatLon(shape.labelLat, shape.labelLon) else bestPoint
            val sub = if (inside) "вы внутри · до границы ${formatDistance(best)}" else subtitle
            out += NearbyItem(kind, title, sub, LatLon(shape.labelLat, shape.labelLon), if (inside) 0.0 else best, bearingDegrees(me, target), inside, shape.statusColor, shape = shape)
        }

        state.lesoseki.distinctBy { "${it.kvartal}|${it.vydel}" }.forEach { sh ->
            shapeItem(sh, NearbyKind.DELYANKA, "Делянка, кв. ${sh.kvartal}" + (sh.vydel?.let { ", выд. $it" } ?: ""), "лесосека")
        }
        if (state.layers.lesokultury) {
            state.lesokulturyKontury.distinctBy { it.refId ?: it.key.hashCode() }.forEach { sh ->
                shapeItem(sh, NearbyKind.KULTURY, "Лесные культуры, кв. ${sh.kvartal}" + (sh.vydel?.let { ", выд. $it" } ?: ""), "участок культур")
            }
        }
        (state.geoNotes + state.pendingGeoNotes).forEach { n ->
            val p = LatLon(n.lat, n.lon)
            val who = n.sharedFromFio ?: n.authorFio
            out += NearbyItem(
                NearbyKind.METKA,
                n.noteText?.takeIf { it.isNotBlank() }?.lineSequence()?.first()?.take(40) ?: n.category.label,
                listOfNotNull(n.category.label.takeIf { !n.noteText.isNullOrBlank() }, who, if (n.photoUrl != null) "с фото" else null).joinToString(" · ").ifBlank { null },
                p, distanceMeters(me, p), bearingDegrees(me, p), false, n.category.color, note = n,
            )
        }
        (state.proby + state.pendingProby).forEach { pr ->
            val d = distanceMeters(me, pr.center)
            out += NearbyItem(NearbyKind.PROBA, "Проба П${pr.nomer}", pr.dto?.razmerText(), pr.center, d, bearingDegrees(me, pr.center), false, null, proba = pr)
        }
        return out.sortedBy { it.distance }.take(limit)
    }

    /** Тап по строке «Что рядом» — летим туда и открываем карточку. */
    fun openNearbyItem(item: NearbyItem) {
        _uiState.value = _uiState.value.copy(nearbyOpen = false)
        setFocus(item.point, 17.0)
        when {
            item.note != null -> onGeoNoteTap(item.note)
            item.proba != null -> onProbaTap(item.proba)
            item.shape != null -> {
                _uiState.value = _uiState.value.copy(selection = null, cardOpen = false)
                onShapeTap(item.shape)
                openSelected()
            }
        }
    }

    /** «Отчёт отсюда»: подставить в формы отчёта выбранный (или мой) квартал и выдел. */
    fun prepareReportHere() {
        val state = _uiState.value
        val sel = state.selection
        val place = if (sel != null) Place(state.selectedLesnichestvo, sel.kvartal, sel.vydel) else state.here
        if (place != null) CurrentPlace.update(place)
    }

    /** «Метка здесь» из меню «+»: ставим в моей точке, без GPS — подсказываем долгое нажатие. */
    fun startNoteHere(): Boolean {
        val me = _uiState.value.myLocation
        if (me == null) {
            _uiState.value = _uiState.value.copy(message = "Пока нет GPS. Зажмите палец на карте там, где нужна метка")
            return false
        }
        startNoteDraft(me.lat, me.lon)
        return true
    }

    fun focusOnMe() {
        _uiState.value.myLocation?.let { setFocus(it, 16.0) }
    }

    // ---------------------------------------------------------- мои задачи ---

    fun openTasks(open: Boolean) {
        _uiState.value = _uiState.value.copy(tasksOpen = open)
    }

    fun goToTask(task: WorkPlanItemDto) {
        val kv = task.kvartal?.trim() ?: return
        _uiState.value = _uiState.value.copy(tasksOpen = false)
        focusOn(kv, task.vydel?.trim()?.takeIf { it.isNotEmpty() }, openCard = true)
    }

    /** Ключи "кв|выд" задач текущего лесничества — выделы обводятся на карте. */
    fun taskKeys(state: MapUiState): Set<String> = state.tasks
        .filter { lesnichestvoMatches(it.lesnichestvo, state.selectedLesnichestvo) }
        .mapNotNull { t ->
            val kv = t.kvartal?.trim().orEmpty()
            val vd = t.vydel?.trim().orEmpty()
            if (kv.isNotEmpty() && vd.isNotEmpty()) MapRepository.vydelKey(kv, vd) else null
        }.toSet()

    // -------------------------------------------------------------- склады ---

    fun onSkladTap(sklad: SkladDto) {
        _uiState.value = _uiState.value.copy(selectedSklad = sklad, selectedGeoNote = null)
    }

    fun dismissSklad() {
        _uiState.value = _uiState.value.copy(selectedSklad = null)
    }

    // ---------------------------------------------------------- инструменты ---

    fun setTool(tool: MapTool) {
        val current = _uiState.value
        if (current.walk.recording && tool != MapTool.WALK) return // сначала остановите обмер
        _uiState.value = current.copy(
            tool = tool,
            rulerPoints = if (tool == MapTool.RULER) current.rulerPoints else emptyList(),
            walk = if (tool == MapTool.WALK) current.walk else WalkState(),
            probaDraft = if (tool == MapTool.PROBA) current.probaDraft else null,
            roadDraft = if (tool == MapTool.ROAD) current.roadDraft ?: RoadDraft() else null,
            selectedRoad = null,
            selection = if (tool != MapTool.NONE) null else current.selection,
            cardOpen = false,
        )
    }

    /** Тап по карте, пока включён инструмент: линейка — точка, проба — центр вручную. */
    fun onToolTap(point: LatLon) {
        when (_uiState.value.tool) {
            MapTool.RULER -> onRulerTap(point)
            MapTool.ROAD -> updateRoadDraft { it.copy(points = it.points + point, error = null) }
            MapTool.PROBA -> {
                val draft = _uiState.value.probaDraft ?: return
                if (draft.forma == ProbaForma.KONTUR) return
                _uiState.value = _uiState.value.copy(
                    probaDraft = draft.copy(
                        center = point, averaging = false, manualCenter = true, accuracy = null, error = null,
                        uchastokId = if (draft.uchastokAuto) autoUchastok(point) else draft.uchastokId,
                    ),
                )
            }
            else -> Unit
        }
    }

    fun onRulerTap(point: LatLon) {
        _uiState.value = _uiState.value.copy(rulerPoints = _uiState.value.rulerPoints + point)
    }

    fun undoRulerPoint() {
        _uiState.value = _uiState.value.copy(rulerPoints = _uiState.value.rulerPoints.dropLast(1))
    }

    fun clearRuler() {
        _uiState.value = _uiState.value.copy(rulerPoints = emptyList())
    }

    fun startWalk() {
        val walk = _uiState.value.walk
        // первая точка — где стоим сейчас
        val first = _uiState.value.myLocation
        _uiState.value = _uiState.value.copy(
            walk = walk.copy(recording = true, error = null, points = if (walk.points.isEmpty() && first != null) listOf(first) else walk.points),
        )
    }

    fun pauseWalk() {
        _uiState.value = _uiState.value.copy(walk = _uiState.value.walk.copy(recording = false))
    }

    fun undoWalkPoint() {
        val walk = _uiState.value.walk
        _uiState.value = _uiState.value.copy(walk = walk.copy(points = walk.points.dropLast(1)))
    }

    fun finishWalk() {
        val walk = _uiState.value.walk
        if (walk.points.size < 3) {
            _uiState.value = _uiState.value.copy(walk = walk.copy(error = "Нужно минимум 3 точки — пройдите по границе участка"))
            return
        }
        _uiState.value = _uiState.value.copy(walk = walk.copy(recording = false, showSaveDialog = true, error = null))
    }

    fun dismissWalkDialog() {
        _uiState.value = _uiState.value.copy(walk = _uiState.value.walk.copy(showSaveDialog = false))
    }

    fun saveWalk(name: String, note: String) {
        val walk = _uiState.value.walk
        val here = _uiState.value.here
        _uiState.value = _uiState.value.copy(walk = walk.copy(saving = true, error = null))
        viewModelScope.launch {
            val request = TrackCreateRequest(
                nazvanie = name.trim().ifBlank { null },
                points = walk.points.map { listOf(it.lon, it.lat) },
                closed = true,
                kvartal = here?.kvartal,
                vydel = here?.vydel,
                lesnichestvo = _uiState.value.selectedLesnichestvo,
                noteText = note.trim().ifBlank { null },
            )
            botRepository.createTrack(request).fold(
                onSuccess = { created ->
                    val area = created.ploshadGa?.let { String.format(java.util.Locale("ru"), "%.2f га", it) }
                        ?: formatArea(walk.areaSquareMeters)
                    _uiState.value = _uiState.value.copy(
                        tool = MapTool.NONE,
                        walk = WalkState(),
                        message = "Контур сохранён: $area — он уже виден в QGIS",
                    )
                },
                onFailure = { err ->
                    _uiState.value = _uiState.value.copy(walk = _uiState.value.walk.copy(saving = false, error = err.message ?: "Не удалось сохранить"))
                },
            )
        }
    }

    // ------------------------------------------------------- пробы на карте ---

    private fun loadProby(num: Int, force: Boolean = false) {
        viewModelScope.launch {
            repository.getKartaProby(num, force).fold(
                onSuccess = { list ->
                    val shapes = list.map { it.toShape() }
                    val sel = _uiState.value.selectedProba
                    _uiState.value = _uiState.value.copy(
                        proby = shapes,
                        probyError = null,
                        selectedProba = sel?.let { s -> shapes.firstOrNull { it.id == s.id } ?: s.takeIf { it.pending } },
                    )
                },
                onFailure = { err ->
                    // старый сервер без /api/proby — просто нет слоя, не ошибка на весь экран
                    val text = err.message.orEmpty()
                    if (!text.contains("404") && !text.contains("Not Found")) {
                        _uiState.value = _uiState.value.copy(probyError = "Пробы не загрузились: $text")
                    }
                },
            )
        }
    }

    private var pendingProbaCounter = 0

    private fun pendingProbaShape(r: KartaProbaCreateRequest): ProbaShape? {
        val ring = when (ProbaForma.fromCode(r.forma)) {
            ProbaForma.KONTUR, ProbaForma.VESHKI -> r.tochki?.map { LatLon(it[1], it[0]) }
            ProbaForma.PRYAMOUGOLNIK -> if (r.lat != null && r.lon != null)
                pryamougolnikRing(LatLon(r.lat, r.lon), r.dlinaM ?: 10.0, r.shirinaM ?: 2.0, r.azimut ?: 0.0) else null
            ProbaForma.KRUG -> if (r.lat != null && r.lon != null) krugRing(LatLon(r.lat, r.lon), r.radiusM ?: 5.64) else null
        }?.takeIf { it.size >= 3 } ?: return null
        val center = if (r.lat != null && r.lon != null) LatLon(r.lat, r.lon)
        else LatLon(ring.sumOf { it.lat } / ring.size, ring.sumOf { it.lon } / ring.size)
        pendingProbaCounter += 1
        return ProbaShape(-pendingProbaCounter, r.nomer.orEmpty(), center, ring.toFlatRing(), null, pending = true)
    }

    /**
     * «Поставить пробу» (инструменты карты). Центр сразу — где стоим, дальше уточняется
     * усреднением GPS; нет GPS — центр карты, его можно поставить тапом. kontur — точки
     * «Обмера обходом» (кнопка «Сохранить как пробу»).
     */
    fun startProbaDraft(kontur: List<LatLon> = emptyList()) {
        val state = _uiState.value
        if (state.walk.recording && kontur.isEmpty()) {
            _uiState.value = state.copy(message = "Сначала остановите обмер обходом")
            return
        }
        probaGps.reset()
        val forma = if (kontur.size >= 3) ProbaForma.KONTUR else hub.prefs.lastProbaForma?.let { ProbaForma.fromCode(it) }
            ?.takeIf { it != ProbaForma.KONTUR } ?: ProbaForma.KRUG
        val me = state.myLocation
        val center = when {
            kontur.size >= 3 -> LatLon(kontur.sumOf { it.lat } / kontur.size, kontur.sumOf { it.lon } / kontur.size)
            me != null -> me.also { probaGps.add(it.lat, it.lon, state.myAccuracy) }
            else -> camera?.let { LatLon(it.latitude, it.longitude) }
        }
        val draft = ProbaDraft(
            forma = forma,
            radius = hub.prefs.lastProbaRadius ?: "5.64",
            dlina = hub.prefs.lastProbaDlina ?: "10",
            shirina = hub.prefs.lastProbaShirina ?: "2",
            center = center,
            averaging = kontur.isEmpty() && me != null,
            fixes = probaGps.count,
            accuracy = if (me != null) probaGps.accuracy else null,
            manualCenter = me == null && kontur.isEmpty(),
            kontur = kontur,
            uchastokId = center?.let { autoUchastok(it) },
        )
        _uiState.value = state.copy(
            tool = MapTool.PROBA, probaDraft = if (forma == ProbaForma.VESHKI) draft.zhdyotVeshku() else draft,
            walk = WalkState(), selection = null, cardOpen = false,
            selectedProba = null, selectedGeoNote = null, noteDraft = null,
        )
    }

    fun updateProbaDraft(change: (ProbaDraft) -> ProbaDraft) {
        val draft = _uiState.value.probaDraft ?: return
        var next = change(draft).copy(error = null)
        // переключились на вешки — точки, набранные до этого, к вешке не относятся
        if (draft.forma != ProbaForma.VESHKI && next.forma == ProbaForma.VESHKI && next.veshki.isEmpty()) next = next.zhdyotVeshku()
        _uiState.value = _uiState.value.copy(probaDraft = next)
    }

    /**
     * Вешки: GPS копим, только когда человек встал у вешки и нажал «Я у вешки» — иначе в
     * среднее попадают точки с дороги между вешками и угол уезжает в сторону.
     */
    private fun ProbaDraft.zhdyotVeshku(): ProbaDraft {
        probaGps.reset()
        return copy(center = null, fixes = 0, accuracy = null, averaging = false, manualCenter = false)
    }

    /** «Уточнить ещё раз»: заново набрать GPS-точки, стоя в центре пробы. */
    fun restartProbaAveraging() {
        probaGps.reset()
        val me = _uiState.value.myLocation
        if (me != null) probaGps.add(me.lat, me.lon, _uiState.value.myAccuracy)
        updateProbaDraft {
            it.copy(
                averaging = true, manualCenter = false, fixes = probaGps.count, accuracy = probaGps.accuracy,
                center = probaGps.center ?: it.center,
            )
        }
    }

    /** «Вешка здесь»: берём усреднённую точку как угол; следующую копим, только когда встанут у неё. */
    fun takeVeshka() {
        val draft = _uiState.value.probaDraft ?: return
        val point = draft.center ?: return
        _uiState.value = _uiState.value.copy(
            probaDraft = draft.copy(
                veshki = draft.veshki + point,
                veshkiTochnost = draft.veshkiTochnost + draft.accuracy.takeIf { !draft.manualCenter },
                error = null,
            ).zhdyotVeshku(),
        )
    }

    fun undoVeshka() {
        updateProbaDraft { it.copy(veshki = it.veshki.dropLast(1), veshkiTochnost = it.veshkiTochnost.dropLast(1)) }
    }

    fun pickProbaUchastok(id: Int?) = updateProbaDraft { it.copy(uchastokId = id, uchastokAuto = false) }

    /**
     * Участок культур в точке: свой контур участка, затем выдел с культурами (самый свежий
     * участок на этом кв./выд.). Нет — сервер попробует сам по кварталу/выделу.
     */
    private fun autoUchastok(point: LatLon): Int? {
        val state = _uiState.value
        state.lesokulturyKontury.lastOrNull { it.contains(point.lat, point.lon) }?.refId?.let { return it }
        val vydel = state.vydela.lastOrNull { it.contains(point.lat, point.lon) } ?: return null
        return state.lesokulturyList
            .filter { it.kvartal == vydel.kvartal && it.vydel == vydel.vydel }
            .maxByOrNull { it.godSozdaniya.orEmpty() }?.id
    }

    /** Участки для выбора в форме пробы: сначала на этом квартале. */
    fun probaUchastkiOptions(): List<LesokulturyMapDto> {
        val state = _uiState.value
        val kv = state.probaDraft?.center?.let { c -> state.vydela.lastOrNull { it.contains(c.lat, c.lon) }?.kvartal }
            ?: state.here?.kvartal
        return state.lesokulturyList.distinctBy { it.id }
            .sortedWith(compareBy<LesokulturyMapDto>({ it.kvartal != kv }, { it.kvartal.toIntOrNull() ?: Int.MAX_VALUE }, { it.vydel.toIntOrNull() ?: Int.MAX_VALUE }))
    }

    fun dismissProbaDraft() {
        probaGps.reset()
        _uiState.value = _uiState.value.copy(probaDraft = null, tool = MapTool.NONE)
    }

    fun saveProbaDraft() {
        val state = _uiState.value
        val draft = state.probaDraft ?: return
        if (draft.saving) return
        val podgonka = draft.podgonkaVeshek()
        // подогнанная по вешкам проба уходит ровным прямоугольником точного размера
        val veshki = draft.forma == ProbaForma.VESHKI && podgonka == null
        val pryam = draft.forma == ProbaForma.PRYAMOUGOLNIK
        val center = podgonka?.center ?: if (veshki) draft.veshkiCenter() else draft.center
        val error = when {
            draft.forma == ProbaForma.KONTUR && draft.kontur.size < 3 -> "Для обхода нужно минимум 3 точки"
            draft.forma == ProbaForma.VESHKI && draft.veshki.size < 3 -> "Отметь минимум 3 вешки (обычно 4)"
            draft.forma != ProbaForma.KONTUR && center == null -> "Нет точки центра — дождитесь GPS или нажмите на карту"
            draft.forma == ProbaForma.KRUG && draft.number(draft.radius)?.takeIf { it in 0.3..200.0 } == null -> "Радиус — от 0,3 до 200 м"
            draft.forma == ProbaForma.PRYAMOUGOLNIK && (draft.number(draft.dlina)?.takeIf { it in 0.3..500.0 } == null ||
                draft.number(draft.shirina)?.takeIf { it in 0.3..500.0 } == null) -> "Длина и ширина — от 0,3 до 500 м"
            else -> null
        }
        if (error != null) {
            _uiState.value = state.copy(probaDraft = draft.copy(error = error))
            return
        }
        val place = center?.let { c -> state.vydela.lastOrNull { it.contains(c.lat, c.lon) } }
        val request = KartaProbaCreateRequest(
            forma = when {
                podgonka != null -> ProbaForma.PRYAMOUGOLNIK.code
                veshki -> ProbaForma.KONTUR.code
                else -> draft.forma.code
            },
            lat = center?.lat,
            lon = center?.lon,
            radiusM = draft.number(draft.radius).takeIf { draft.forma == ProbaForma.KRUG },
            dlinaM = podgonka?.dlina ?: draft.number(draft.dlina).takeIf { pryam },
            shirinaM = podgonka?.shirina ?: draft.number(draft.shirina).takeIf { pryam },
            azimut = podgonka?.azimut ?: (draft.number(draft.azimut) ?: 0.0).let { ((it % 360) + 360) % 360 }.takeIf { pryam },
            tochki = when {
                veshki -> uporyadochitUgly(draft.veshki).map { listOf(it.lon, it.lat) }
                draft.forma == ProbaForma.KONTUR -> draft.kontur.map { listOf(it.lon, it.lat) }
                else -> null
            },
            tochnostM = if (draft.forma == ProbaForma.VESHKI) draft.veshkiTochnost.filterNotNull().takeIf { it.isNotEmpty() }?.average()
            else draft.accuracy?.toDouble()?.takeIf { !draft.manualCenter },
            nomer = draft.nomer.trim().ifEmpty { null },
            uchastokId = if (draft.forma == ProbaForma.VESHKI && draft.uchastokAuto && center != null) autoUchastok(center) ?: draft.uchastokId else draft.uchastokId,
            lesnichestvo = state.selectedLesnichestvo,
            kvartal = place?.kvartal ?: state.here?.kvartal,
            vydel = place?.vydel ?: state.here?.vydel,
            orientir = draft.orientir.trim().ifEmpty { null },
        )
        hub.prefs.lastProbaForma = draft.forma.code.takeIf { draft.forma != ProbaForma.KONTUR } ?: hub.prefs.lastProbaForma
        if (draft.forma == ProbaForma.KRUG) hub.prefs.lastProbaRadius = draft.radius.trim()
        if (pryam || podgonka != null) {
            hub.prefs.lastProbaDlina = draft.dlina.trim()
            hub.prefs.lastProbaShirina = draft.shirina.trim()
        }
        _uiState.value = state.copy(probaDraft = draft.copy(saving = true, error = null))
        viewModelScope.launchMobile() launch@ {
            var photoPath: String? = null
            if (draft.photoUri != null) {
                val upload = botRepository.uploadPhoto(getApplication<Application>(), draft.photoUri)
                if (upload.exceptionOrNull() is ConnectivityException) {
                    queueManager.enqueueKartaProba(request, draft.photoUri)
                    finishProbaDraft(PROBA_QUEUED_MESSAGE)
                    return@launch
                }
                upload.onFailure { err ->
                    _uiState.value.probaDraft?.let { d ->
                        _uiState.value = _uiState.value.copy(probaDraft = d.copy(saving = false, error = err.message ?: "Не удалось загрузить фото"))
                    }
                    return@launch
                }
                photoPath = upload.getOrNull()
            }
            val result = botRepository.createKartaProba(request.copy(photoPath = photoPath))
            if (result.exceptionOrNull() is ConnectivityException) {
                queueManager.enqueueKartaProba(request.copy(photoPath = photoPath), null)
                finishProbaDraft(PROBA_QUEUED_MESSAGE)
                return@launch
            }
            result.fold(
                onSuccess = { created ->
                    val shape = created.toShape()
                    _uiState.value = _uiState.value.copy(proby = _uiState.value.proby + shape)
                    val kuda = created.uchastok?.let { u ->
                        " · участок кв. ${u.kvartal.orEmpty()}, выд. ${u.vydel.orEmpty()}" + if (created.uchastokAvto) " (по месту)" else ""
                    } ?: " · без участка культур"
                    finishProbaDraft("Проба П${created.nomer.orEmpty()} сохранена$kuda — её видят все")
                    currentNum()?.let { loadProby(it, force = true) }
                },
                onFailure = { err ->
                    val text = err.message.orEmpty()
                    val msg = if (text.contains("404") || text.contains("Not Found"))
                        "Сервер ещё не обновлён — пробы появятся после обновления сервера" else text.ifEmpty { "Не удалось сохранить пробу" }
                    _uiState.value.probaDraft?.let { d -> _uiState.value = _uiState.value.copy(probaDraft = d.copy(saving = false, error = msg)) }
                },
            )
        }
    }

    private fun finishProbaDraft(message: String) {
        probaGps.reset()
        _uiState.value = _uiState.value.copy(probaDraft = null, tool = MapTool.NONE, message = message)
    }

    fun onProbaTap(proba: ProbaShape) {
        _uiState.value = _uiState.value.copy(
            selectedProba = proba, selectedGeoNote = null, selectedSklad = null, noteDraft = null,
            selection = null, cardOpen = false,
        )
    }

    fun dismissProba() {
        _uiState.value = _uiState.value.copy(selectedProba = null)
    }

    fun deleteProba(proba: ProbaShape) {
        viewModelScope.launch {
            botRepository.deleteKartaProba(proba.id).fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(
                        selectedProba = null,
                        proby = _uiState.value.proby.filterNot { it.id == proba.id },
                        message = "Проба П${proba.nomer} убрана с карты",
                    )
                    currentNum()?.let { loadProby(it, force = true) }
                },
                onFailure = { _uiState.value = _uiState.value.copy(message = it.message ?: "Не удалось убрать пробу") },
            )
        }
    }

    /** «Перенести центр сюда»: нашли колышек — ставим центр туда, где стоим (форма та же). */
    fun moveProbaToMe(proba: ProbaShape) {
        val me = _uiState.value.myLocation ?: run {
            _uiState.value = _uiState.value.copy(message = "Нет GPS — включите геолокацию")
            return
        }
        viewModelScope.launch {
            botRepository.moveKartaProba(proba.id, me.lat, me.lon, _uiState.value.myAccuracy?.toDouble()).fold(
                onSuccess = { updated ->
                    val shape = updated.toShape()
                    _uiState.value = _uiState.value.copy(
                        selectedProba = shape,
                        proby = _uiState.value.proby.map { if (it.id == shape.id) shape else it },
                        message = "Центр пробы П${proba.nomer} перенесён",
                    )
                    currentNum()?.let { loadProby(it, force = true) }
                },
                onFailure = { _uiState.value = _uiState.value.copy(message = it.message ?: "Не удалось перенести пробу") },
            )
        }
    }

    /** Из окна «Сохранить контур» обмера: этот контур — граница пробы. */
    fun walkToProba() {
        val points = _uiState.value.walk.points
        if (points.size < 3) return
        startProbaDraft(kontur = points)
    }

    // ------------------------------------------------------ офлайн-подложка ---

    /** Своя подложка: файл .mbtiles копируется в память приложения и дальше работает без сети. */
    // ------------------------------------------------------- лесные дороги ---

    fun loadRoads(force: Boolean = false) {
        viewModelScope.launch {
            repository.getDorogi(force).onSuccess { list ->
                val roads = list.dorogi.map { it.toRoad() }.filter { it.points.size >= 2 }
                synchronized(roadGraphs) { roadGraphs.clear() }
                val sel = _uiState.value.selectedRoad
                _uiState.value = _uiState.value.copy(
                    roads = roads,
                    mozhnoRisovat = list.mozhnoRisovat,
                    selectedRoad = sel?.let { s -> roads.firstOrNull { it.id == s.id } },
                )
                if (_uiState.value.navTarget != null) recomputeRoute()
            }
            // старый сервер без /api/dorogi — просто нет слоя
        }
    }

    private fun graphFor(vehicle: Vehicle, roads: List<Road>): RoadGraph =
        synchronized(roadGraphs) { roadGraphs.getOrPut(vehicle) { RoadGraph.build(roads, vehicle) } }

    /** Маршрут от меня до цели по дорогам выбранного транспорта; нет дорог — по прямой. */
    fun recomputeRoute() {
        val state = _uiState.value
        val target = state.navTarget ?: return
        val me = state.myLocation ?: return
        if (state.route?.byTrail == true) {
            trailRoute(state.trail.points, me)?.let { _uiState.value = state.copy(route = it, routeLoading = false) }
            return
        }
        val roads = state.roads
        val vehicle = state.routeVehicle
        routeJob?.cancel()
        _uiState.value = state.copy(routeLoading = true)
        routeJob = viewModelScope.launch {
            val route = withContext(Dispatchers.Default) { graphFor(vehicle, roads).route(me, target.point, vehicle) }
            if (_uiState.value.navTarget == target) {
                _uiState.value = _uiState.value.copy(route = route, routeLoading = false)
            }
        }
    }

    // ------------------------------------------------------------ след ---

    fun startTrail() {
        TrailStore.start()
        _uiState.value = _uiState.value.copy(message = "След пишется, пока открыта карта. Экран не погаснет")
    }

    fun pauseTrail() = TrailStore.pause()

    fun clearTrail() {
        TrailStore.clear()
        if (_uiState.value.route?.byTrail == true) stopNavigation()
    }

    /** «Назад по следу» — к началу следа (обычно там машина). */
    fun backByTrail() {
        val state = _uiState.value
        val me = state.myLocation
        val pts = state.trail.points
        if (me == null) { _uiState.value = state.copy(message = "Нет GPS — подождите, пока найдутся спутники"); return }
        val route = trailRoute(pts, me)
        if (route == null) { _uiState.value = state.copy(message = "След ещё короткий"); return }
        routeJob?.cancel()
        _uiState.value = state.copy(
            navTarget = NavTarget(pts.first(), "начало следа"), route = route, routeLoading = false, driving = false, cardOpen = false,
        )
    }

    /** На сервер — только по кнопке: виден в QGIS как линия. */
    fun saveTrail() {
        val trail = _uiState.value.trail
        if (trail.points.size < 2) return
        val day = java.text.SimpleDateFormat("dd.MM", java.util.Locale("ru")).format(java.util.Date(trail.startedAt.takeIf { it > 0 } ?: System.currentTimeMillis()))
        viewModelScope.launch {
            val request = TrackCreateRequest(
                nazvanie = "След $day",
                points = trail.points.map { listOf(it.lon, it.lat) },
                closed = false,
                lesnichestvo = _uiState.value.selectedLesnichestvo,
            )
            botRepository.createTrack(request).fold(
                onSuccess = { _uiState.value = _uiState.value.copy(message = "След сохранён: ${formatDistance(trail.lengthM)}, его видно в QGIS") },
                onFailure = { _uiState.value = _uiState.value.copy(message = "След не сохранился: ${it.message}") },
            )
        }
    }

    override fun onCleared() {
        TrailStore.flush()
        super.onCleared()
    }

    fun setRouteVehicle(vehicle: Vehicle) {
        if (vehicle == _uiState.value.routeVehicle) return
        _uiState.value = _uiState.value.copy(routeVehicle = vehicle, route = null)
        recomputeRoute()
    }

    fun setDriving(on: Boolean) {
        _uiState.value = _uiState.value.copy(driving = on)
        lastDriveFocus = null
        if (on) _uiState.value.myLocation?.let { lastDriveFocus = it; setFocus(it, 16.5) }
    }

    /**
     * «Отправить маршрут»: на месте цели ставим метку «🚩 Маршрут сюда …» и открываем
     * обычное окно «Отправить коллеге». Коллега примет метку и нажмёт «Вести сюда» —
     * телефон сам построит путь по тем же дорогам.
     */
    fun sendRoute() {
        val state = _uiState.value
        val target = state.navTarget ?: return
        val route = state.route
        val how = when {
            route == null -> ""
            route.byRoad -> " · ${route.vehicle.label}, ${formatDistance(route.totalMeters)} по дорогам"
            else -> " · ${formatDistance(route.straightMeters)} напрямую"
        }
        val text = "🚩 Маршрут сюда: ${target.label}$how"
        _uiState.value = state.copy(routeSending = true)
        viewModelScope.launch {
            val res = botRepository.submitGeoNote(target.point.lat, target.point.lon, text, null, GeoNoteCategory.ZAMETKA.code)
            if (res.isFailure) {
                _uiState.value = _uiState.value.copy(
                    routeSending = false,
                    message = if (res.exceptionOrNull() is ConnectivityException) "Нет связи — маршрут отправить не выйдет, попробуйте позже"
                    else "Не отправилось: ${res.exceptionOrNull()?.message}",
                )
                return@launch
            }
            val notes = repository.getGeoNotes(true).getOrNull()
            if (notes != null) _uiState.value = _uiState.value.copy(geoNotes = notes)
            val note = notes?.filter { it.noteText == text }?.maxByOrNull { it.id }
            _uiState.value = _uiState.value.copy(routeSending = false)
            if (note != null) openShare(note)
            else _uiState.value = _uiState.value.copy(message = "Метка маршрута стоит на карте — отправьте её коллеге из карточки метки")
        }
    }

    fun onRoadTap(road: Road) {
        _uiState.value = _uiState.value.copy(
            selectedRoad = road, selectedGeoNote = null, selectedSklad = null, selectedProba = null,
            noteDraft = null, selection = null, cardOpen = false,
        )
    }

    fun dismissRoad() {
        if (_uiState.value.selectedRoad != null) _uiState.value = _uiState.value.copy(selectedRoad = null)
    }

    /** «Вести к дороге» — к ближайшей ко мне точке дороги (нет GPS — к её началу). */
    fun navigateToRoad(road: Road) {
        val me = _uiState.value.myLocation
        val point = if (me == null) road.points.first() else road.points.minBy { distanceMeters(it, me) }
        _uiState.value = _uiState.value.copy(selectedRoad = null)
        navigateTo(point, road.title)
    }

    fun deleteRoad(road: Road) {
        viewModelScope.launch {
            botRepository.deleteDoroga(road.id).fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(selectedRoad = null, message = "Дорога «${road.title}» убрана с карты")
                    loadRoads(force = true)
                },
                onFailure = { _uiState.value = _uiState.value.copy(message = "Не удалось удалить: ${it.message}") },
            )
        }
    }

    fun startRoadDraft() {
        setTool(MapTool.ROAD)
    }

    fun updateRoadDraft(change: (RoadDraft) -> RoadDraft) {
        val d = _uiState.value.roadDraft ?: return
        _uiState.value = _uiState.value.copy(roadDraft = change(d))
    }

    fun addMyPointToRoad() {
        val me = _uiState.value.myLocation
        if (me == null) {
            updateRoadDraft { it.copy(error = "Нет GPS — ставьте точки нажатием на карту") }
            return
        }
        updateRoadDraft { it.copy(points = it.points + me, error = null) }
    }

    fun toggleRoadRecording() = updateRoadDraft { it.copy(recording = !it.recording, error = null) }

    fun undoRoadPoint() = updateRoadDraft { it.copy(points = it.points.dropLast(1)) }

    fun setRoadTip(tip: RoadTip) = updateRoadDraft { it.copy(tip = tip, proezd = defaultProezd(tip)) }

    fun toggleRoadVehicle(v: Vehicle) = updateRoadDraft { it.copy(proezd = if (v in it.proezd) it.proezd - v else it.proezd + v) }

    fun openRoadDetails(open: Boolean) = updateRoadDraft { it.copy(detailsOpen = open, recording = false, error = null) }

    fun dismissRoadDraft() {
        _uiState.value = _uiState.value.copy(roadDraft = null, tool = MapTool.NONE)
    }

    fun saveRoad() {
        val d = _uiState.value.roadDraft ?: return
        if (d.points.size < 2) { updateRoadDraft { it.copy(error = "Нужно хотя бы две точки") }; return }
        if (d.proezd.isEmpty()) { updateRoadDraft { it.copy(error = "Отметьте, кто проедет") }; return }
        updateRoadDraft { it.copy(saving = true, error = null) }
        val request = com.lesovod.mobile.data.network.dto.DorogaCreateRequest(
            nazvanie = d.name.trim().ifBlank { null },
            tip = d.tip.code,
            proezd = d.proezd.map { it.code },
            tochki = d.points.map { listOf(it.lon, it.lat) },
            lesnichestvo = _uiState.value.selectedLesnichestvo,
            kommentariy = d.comment.trim().ifBlank { null },
        )
        viewModelScope.launch {
            botRepository.createDoroga(request).fold(
                onSuccess = {
                    _uiState.value = _uiState.value.copy(
                        roadDraft = null, tool = MapTool.NONE,
                        message = "Дорога сохранена: ${formatDistance(d.lengthM)}. Теперь её видят все и по ней строится маршрут",
                    )
                    loadRoads(force = true)
                },
                onFailure = { err ->
                    val text = err.message.orEmpty()
                    updateRoadDraft {
                        it.copy(
                            saving = false,
                            error = when {
                                err is ConnectivityException -> "Нет связи. Дорога не потеряется: нажмите «Сохранить», когда появится сеть"
                                text.contains("404") -> "Сервер ещё старый — нужно обновление сервера (пакет vse81)"
                                else -> "Не сохранилось: $text"
                            },
                        )
                    }
                },
            )
        }
    }

    fun importOfflineBase(uri: Uri) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val name = queryDisplayName(app, uri) ?: "podlozhka.mbtiles"
                    if (!name.lowercase().endsWith(".mbtiles")) error("Нужен файл .mbtiles (в QGIS: «Создать XYZ-тайлы (MBTiles)»)")
                    val dir = java.io.File(app.filesDir, "offline_maps").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() } // одна подложка — старую убираем, чтобы не копить гигабайты
                    val target = java.io.File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { input.copyTo(it) }
                    } ?: error("Не удалось открыть файл")
                    target
                }
            }
            result.fold(
                onSuccess = { file ->
                    hub.prefs.offlineBasePath = file.path
                    _uiState.value = _uiState.value.copy(
                        offlineBasePath = file.path,
                        offlineBaseName = file.name,
                        layers = _uiState.value.layers.copy(offlineBase = true),
                        message = "Подложка «${file.name}» загружена — работает без интернета",
                    )
                },
                onFailure = { _uiState.value = _uiState.value.copy(message = it.message ?: "Не удалось загрузить подложку") },
            )
        }
    }

    fun removeOfflineBase() {
        _uiState.value.offlineBasePath?.let { java.io.File(it).delete() }
        hub.prefs.offlineBasePath = null
        _uiState.value = _uiState.value.copy(offlineBasePath = null, offlineBaseName = null, message = "Подложка удалена")
    }

    private fun queryDisplayName(context: Application, uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
}

package lab

import android.app.Application
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.*
import com.lesovod.mobile.data.local.PendingActionStore
import com.lesovod.mobile.data.network.NetworkModule
import com.lesovod.mobile.data.network.dto.WorkerLoginRequest
import com.lesovod.mobile.ui.bot.WorkReportViewModel
import com.lesovod.mobile.ui.bot.WorkReportLocationMode
import com.lesovod.mobile.ui.screens.WorkReportScreen
import com.lesovod.mobile.data.session.SessionManager
import com.lesovod.mobile.ui.bot.BreakdownViewModel
import com.lesovod.mobile.ui.screens.BreakdownScreen
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

class Delivery {
    @get:Rule val ui = createComposeRule()

    @Test fun submitAndRetry() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val session = SessionManager.getInstance(app)
        val store = PendingActionStore(app)
        val worker = WorkManager.getInstance(app)
        when (InstrumentationRegistry.getArguments().getString("phase")) {
            "login" -> {
                session.save(runBlocking { NetworkModule.api.workerLogin(WorkerLoginRequest("synthetic","123456")) })
                check(!session.session.value?.appIdentity.isNullOrBlank())
            }
            "click" -> {
                val image = File(app.cacheDir, "artificial.jpg")
                image.writeBytes(frame(app))
                check(image.length() > 100)
                val vm = BreakdownViewModel(app)
                ui.setContent { BreakdownScreen({}, vm) }
                ui.onNode(hasSetTextAction()).performTextInput("Lab")
                ui.runOnIdle { vm.onPhotoPicked(Uri.fromFile(image)) }
                ui.onNodeWithText("Сообщить о поломке").performScrollTo().performClick()
                ui.waitUntil(15000) { vm.uiState.value.queuedOffline }
                val item = store.list().single()
                check(File(item.photoLocalPath!!).readBytes().contentEquals(image.readBytes()))
                val network = app.getSystemService(android.net.ConnectivityManager::class.java)
                println("OFFLINE=" + (network.activeNetwork == null))
                ui.waitUntil(15000) {
                    worker.getWorkInfosForUniqueWork("reports-v1").get().any { it.state == WorkInfo.State.ENQUEUED }
                }
                image.delete()
                val scheduled = worker.getWorkInfosForUniqueWork("reports-v1").get().single { it.state == WorkInfo.State.ENQUEUED }
                check(network.activeNetwork == null) { "Сеть ещё доступна" }
                File(app.filesDir,"ready").writeText("yes")
                ui.waitUntil(120000) { worker.getWorkInfoById(scheduled.id).get()?.state == WorkInfo.State.SUCCEEDED }
                check(network.activeNetwork != null)
                check(store.list().isEmpty() && !File(item.photoLocalPath!!).exists())
            }
            "report" -> {
                val vm = WorkReportViewModel(app)
                ui.setContent { WorkReportScreen({}, viewModel=vm) }
                ui.runOnIdle {
                    vm.setLocationMode(WorkReportLocationMode.MANUAL)
                    vm.onTipRabotyChange("Lab")
                    vm.onKvartalChange("12")
                }
                ui.onNodeWithText("Отправить отчёт").performScrollTo().performClick()
                ui.waitUntil(45000) { vm.uiState.value.submitted }
                check(store.list().isEmpty())
            }
            "attendance" -> {
                val vm = com.lesovod.mobile.ui.bot.AttendanceViewModel(app)
                ui.setContent { com.lesovod.mobile.ui.screens.AttendanceScreen({}, vm) }
                ui.waitUntil(15000) { !vm.uiState.value.isLoadingLatest }
                ui.onNodeWithText("Работаю").performClick()
                ui.waitUntil(30000) { vm.uiState.value.latest?.status == "работаю" }
                check(store.list().isEmpty())
            }
            "note" -> {
                val vm = com.lesovod.mobile.ui.notes.NotesViewModel(app)
                ui.setContent { com.lesovod.mobile.ui.notes.NotesScreen(vm) }
                ui.runOnIdle { vm.onNoteTextChange("Lab note") }
                ui.onNodeWithContentDescription("Отправить").performClick()
                ui.waitUntil(20000) { vm.uiState.value.sentNotes.isNotEmpty() }
                check(store.list().isEmpty())
            }
            "crash" -> {
                val source = File(app.cacheDir, "source.jpg")
                source.writeBytes(ByteArray(65536) { 42 })
                ui.runOnIdle {
                    BreakdownViewModel(app).apply {
                        onDetailTextChange("Test")
                        onPhotoPicked(Uri.fromFile(source))
                        submit()
                    }
                }
                Thread.sleep(7000)
                error("Остановка не произошла")
            }
            "inspect" -> {
                val rows = store.list()
                val expected = InstrumentationRegistry.getArguments().getString("count")!!.toInt()
                check(rows.size == expected)
                check(rows.map { it.id }.distinct().size == expected)
                rows.forEach {
                    check(it.payload.contains("Test") && it.owner == session.session.value?.appIdentity)
                    val source = if (it.unfinished) File(Uri.parse(it.source1!!).path!!) else File(it.photoLocalPath!!)
                    check(source.readBytes().contentEquals(ByteArray(65536) { 42 }))
                }
                if (expected == 8) {
                    runBlocking { com.lesovod.mobile.data.repository.OfflineQueueManager.getInstance(app).deliver() }
                    check(store.list().size == expected)
                    check(!store.list().first().unfinished)
                }
            }
            else -> error("Этап не указан")
        }
    }
}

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
import com.lesovod.mobile.data.repository.QueueDeliveryWorker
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
                image.outputStream().use {
                    val bitmap = android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,90,it))
                }
                val vm = BreakdownViewModel(app)
                ui.setContent { BreakdownScreen({}, vm) }
                ui.onNode(hasSetTextAction()).performTextInput("Lab")
                ui.runOnIdle { vm.onPhotoPicked(Uri.fromFile(image)) }
                ui.onNodeWithText("Сообщить о поломке").performScrollTo().performClick()
                ui.waitUntil(15000) { vm.uiState.value.queuedOffline }
                val item = store.list().single()
                check(File(item.photoLocalPath!!).readBytes().contentEquals(image.readBytes()))
                check(worker.getWorkInfosForUniqueWork("reports-v1").get().any { it.state == WorkInfo.State.ENQUEUED })
                image.delete()
            }
            "deliver" -> {
                val item = store.list().single()
                val photo = File(item.photoLocalPath!!)
                check(photo.exists())
                // Внешняя сеть отключена. Для лабораторного туннеля запускаем тот же Worker без сетевого ограничения.
                val work = OneTimeWorkRequestBuilder<QueueDeliveryWorker>().build()
                worker.enqueue(work).result.get()
                ui.waitUntil(30000) { worker.getWorkInfoById(work.id).get()?.state == WorkInfo.State.SUCCEEDED }
                check(store.list().isEmpty() && !photo.exists())
            }
            else -> error("Этап не указан")
        }
    }
}

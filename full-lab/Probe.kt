package lab

import android.app.Application
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.lesovod.mobile.data.local.*
import com.lesovod.mobile.data.session.SessionManager
import com.lesovod.mobile.ui.bot.BreakdownViewModel
import java.io.File
import org.junit.Test

class Probe {
    @Test fun cycle() {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = test.targetContext.applicationContext as Application
        val store = PendingActionStore(app)
        val prefs = app.getSharedPreferences("lesovod_session", 0)
        fun seed(user: String) {
            check(prefs.edit().putString("app_identity", user).putString("token","lab-$user")
                .putString("login",user).putString("remembered_login",user).commit())
        }
        fun send() {
            val source = File(app.cacheDir, "sample.jpg")
            source.writeBytes(byteArrayOf(1,2,3))
            test.runOnMainSync {
                BreakdownViewModel(app).apply {
                    onDetailTextChange("Проба")
                    onPhotoPicked(Uri.fromFile(source))
                    submit()
                }
            }
            for (i in 1..100) {
                if (store.list().singleOrNull()?.photoLocalPath != null) break
                Thread.sleep(100)
            }
            check(store.list().single().owner == "app:1")
            source.delete()
        }
        fun verify() {
            val row = store.list().single()
            check(row.owner == "app:1")
            check(File(row.photoLocalPath!!).readBytes().contentEquals(byteArrayOf(1,2,3)))
        }
        when (InstrumentationRegistry.getArguments().getString("phase")) {
            "seed" -> seed("app:1")
            "old" -> send()
            "upgrade" -> {
                verify()
                check(SessionManager.getInstance(app).session.value?.token == "lab-app:1")
                check(prefs.getString("remembered_login",null) == "app:1")
                SessionManager.getInstance(app).clear()
                verify()
                seed("app:2")
            }
            "other" -> {
                check(com.lesovod.mobile.data.repository.OfflineQueueManager.getInstance(app).pending.value.isEmpty())
                verify()
                seed("app:1")
            }
            "back" -> {
                verify()
                // №51 не записывал организацию. Даже совпадение сотрудника не даёт права отправлять.
                val queue = com.lesovod.mobile.data.repository.OfflineQueueManager.getInstance(app)
                check(queue.pending.value.isEmpty())
                store.add(store.list().single().copy(id="anonymous", owner=null))
                kotlinx.coroutines.runBlocking { queue.deliver() }
                check(queue.unassigned.value && queue.pending.value.isEmpty() && store.list().size == 2)
            }
            "fresh" -> send()
            "restart" -> {
                verify()
                check(com.lesovod.mobile.data.repository.OfflineQueueManager.getInstance(app).pending.value.single().owner == "app:1")
            }
            else -> error("Этап не указан")
        }
    }
}

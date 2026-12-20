package test.queue

import androidx.test.platform.app.InstrumentationRegistry
import com.lesovod.mobile.data.local.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class QueueTest {
    @Test fun restart() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val store = PendingActionStore(context)
        val report = PendingAction("test-operation",PendingActionType.REPORT,1L,"{}")
        if (InstrumentationRegistry.getArguments().getString("phase") == "write") {
            store.add(report)
            store.failed(report.id,"offline")
            assertEquals(1,store.list().single().attempts)
        } else {
            assertEquals(report.id,store.list().single().id)
            assertEquals(1,store.list().single().attempts)
            val file = File(context.noBackupFilesDir,"queue-v1/current")
            file.appendText("!")
            val original = file.readBytes()
            assertTrue(runCatching { store.add(report.copy(id="other")) }.exceptionOrNull() is QueueBlocked)
            assertArrayEquals(original,file.readBytes())
        }
    }
}

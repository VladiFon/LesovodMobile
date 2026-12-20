package test.queue

import androidx.test.platform.app.InstrumentationRegistry
import com.lesovod.mobile.data.local.*
import com.lesovod.mobile.data.network.MobileOperation
import com.lesovod.mobile.data.network.dto.*
import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.http.*

interface TestApi {
    @POST("api/auth/worker-login")
    suspend fun login(@Body data: WorkerLoginRequest): LoginResponseDto
    @Multipart @POST("api/bot/photo")
    suspend fun photo(@Header("Authorization") auth: String, @Part file: MultipartBody.Part): PhotoUploadResponseDto
    @POST("api/bot/reports")
    suspend fun report(@Header("Authorization") auth: String, @Body data: RawReportRequest): ResponseBody
}

class QueueTest {
    @Test fun restart() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = PendingActionStore(context)
        val phase = InstrumentationRegistry.getArguments().getString("phase")
        val api = Retrofit.Builder().baseUrl("http://127.0.0.1:18092/")
            .callFactory(MobileOperation.factory(OkHttpClient.Builder().retryOnConnectionFailure(false).build()))
            .addConverterFactory(Json { ignoreUnknownKeys = true }.asConverterFactory("application/json".toMediaType()))
            .build().create(TestApi::class.java)
        val login = WorkerLoginRequest("synthetic","123456")
        val picture = File(context.filesDir,"test.jpg")
        if (phase == "offline") {
            assertTrue(runCatching { api.login(login) }.exceptionOrNull() is IOException)
            picture.writeText("artificial")
            val report = PendingAction(MobileOperation.id(),PendingActionType.REPORT,1,"{}",picture.path)
            store.add(report)
            store.failed(report.id,"offline")
            assertEquals(1,store.list().single().attempts)
            return@runBlocking
        }
        val session = api.login(login)
        val auth = "Bearer "+session.token
        val item = store.list().single()
        assertEquals(1,item.attempts)
        withContext(MobileOperation.context(item.id)) {
            val image = MultipartBody.Part.createFormData("file","test.jpg",
                File(requireNotNull(item.photoLocalPath)).readBytes().toRequestBody("image/jpeg".toMediaType()))
            val path = api.photo(auth,image).photoPath
            val body = RawReportRequest(requireNotNull(session.worker?.appIdentity),"test",photoPath=path)
            if (phase == "lost") {
                assertTrue(runCatching { api.report(auth,body) }.exceptionOrNull() is IOException)
                assertEquals(item,store.list().single())
                assertTrue(picture.exists())
            } else {
                assertTrue(api.report(auth,body).string().contains("\"id\""))
                store.remove(item.id)
                assertTrue(store.list().isEmpty())
                store.add(item)
                val file = File(context.noBackupFilesDir,"queue-v1/current")
                file.appendText("!")
                val original = file.readBytes()
                assertTrue(runCatching { store.add(item.copy(id="other")) }.exceptionOrNull() is QueueBlocked)
                assertArrayEquals(original,file.readBytes())
            }
        }
    }
}

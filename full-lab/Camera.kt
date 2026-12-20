package lab

import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Один кадр виртуальной камеры. Только в тестовой сборке. */
fun frame(context: android.content.Context): ByteArray {
    val manager = context.getSystemService(CameraManager::class.java)
    val id = manager.cameraIdList.first()
    val size = manager.getCameraCharacteristics(id)
        .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        .getOutputSizes(ImageFormat.JPEG).minBy { it.width * it.height }
    val thread = HandlerThread("test-camera").apply { start() }
    val handler = Handler(thread.looper)
    val result = ArrayBlockingQueue<ByteArray>(1)
    val reader = ImageReader.newInstance(size.width,size.height,ImageFormat.JPEG,2)
    reader.setOnImageAvailableListener({ r ->
        r.acquireLatestImage()?.use {
            val buffer = it.planes[0].buffer
            result.offer(ByteArray(buffer.remaining()).also { bytes -> buffer.get(bytes) })
        }
    },handler)
    var device: CameraDevice? = null
    try {
        manager.openCamera(id,object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                camera.createCaptureSession(listOf(reader.surface),object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                        request.addTarget(reader.surface)
                        session.capture(request.build(),null,handler)
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) { session.close() }
                },handler)
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice,error: Int) { camera.close() }
        },handler)
        return checkNotNull(result.poll(20,TimeUnit.SECONDS))
    } finally {
        device?.close()
        reader.close()
        thread.quitSafely()
    }
}

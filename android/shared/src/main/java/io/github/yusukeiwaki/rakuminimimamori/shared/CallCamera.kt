package io.github.yusukeiwaki.rakuminimimamori.shared

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

enum class CallCameraStatus { OFF, STARTING, ON, UNAVAILABLE }

internal class CallCamera private constructor(
    private val capturer: CameraVideoCapturer,
    private val surface: SurfaceTextureHelper,
    private val source: VideoSource,
    val track: VideoTrack,
) {
    var capturing = false
        private set

    fun setEnabled(enabled: Boolean) {
        if (enabled == capturing) return
        if (enabled) {
            capturer.startCapture(480, 640, 20)
            capturing = true
            track.setEnabled(true)
            Log.i("MimamoriCamera", "Call camera enabled")
        } else {
            track.setEnabled(false)
            capturer.stopCapture()
            capturing = false
            Log.i("MimamoriCamera", "Call camera disabled")
        }
    }

    fun close() {
        runCatching { setEnabled(false) }
        runCatching { capturer.dispose() }
        surface.dispose()
        source.dispose()
        track.dispose()
    }

    companion object {
        fun create(
            context: Context,
            factory: PeerConnectionFactory,
            egl: EglBase.Context,
            onCaptureChanged: (Boolean) -> Unit,
        ): CallCamera? {
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return null
            val enumerator = if (Camera2Enumerator.isSupported(context)) Camera2Enumerator(context) else Camera1Enumerator(true)
            val device = enumerator.deviceNames.firstOrNull(enumerator::isFrontFacing) ?: enumerator.deviceNames.firstOrNull() ?: return null
            val events = object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(message: String) {
                    Log.w("MimamoriCamera", message)
                    onCaptureChanged(false)
                }
                override fun onCameraDisconnected() {
                    Log.w("MimamoriCamera", "Camera disconnected")
                    onCaptureChanged(false)
                }
                override fun onCameraFreezed(message: String) {
                    Log.w("MimamoriCamera", message)
                    onCaptureChanged(false)
                }
                override fun onCameraOpening(name: String) = Unit
                override fun onFirstFrameAvailable() {
                    Log.i("MimamoriCamera", "First local video frame")
                    onCaptureChanged(true)
                }
                override fun onCameraClosed() = Unit
            }
            val capturer = enumerator.createCapturer(device, events) ?: return null
            val surface = SurfaceTextureHelper.create("MimamoriVideoCapture", egl)
            if (surface == null) {
                capturer.dispose()
                return null
            }
            val source = factory.createVideoSource(false)
            return try {
                capturer.initialize(surface, context, source.capturerObserver)
                val track = factory.createVideoTrack("mimamori-camera", source).apply { setEnabled(false) }
                CallCamera(capturer, surface, source, track)
            } catch (error: Exception) {
                capturer.dispose()
                surface.dispose()
                source.dispose()
                Log.w("MimamoriCamera", "Cannot initialize the call camera", error)
                null
            }
        }
    }
}

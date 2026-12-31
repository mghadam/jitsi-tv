package com.bravia.jitsinative

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCParam
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process WebRTC VideoCapturer backed directly by libuvc (UVCAndroid).
 * Renders decoded UVC frames directly onto WebRTC's SurfaceTextureHelper so
 * frames travel as GPU TextureBuffers into HardwareVideoEncoder's COLOR_FormatSurface
 * input (avoiding CPU YUV conversions and MediaTek ByteBuffer chroma mismatches).
 */
class UvcVideoCapturer(
    private val targetWidth: Int = 1280,
    private val targetHeight: Int = 720,
    private val targetFps: Int = 24
) : VideoCapturer {

    private val minFrameIntervalNs: Long = if (targetFps > 0) 1_000_000_000L / targetFps else 0L
    @Volatile
    private var lastFramePushedNs: Long = 0L

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var cameraHelper: ICameraHelper? = null
    private var previewSurface: Surface? = null
    private var selectedDeviceName: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var capturing = false

    @Volatile
    var actualWidth: Int = targetWidth
        private set

    @Volatile
    var actualHeight: Int = targetHeight
        private set

    @Volatile
    private var frameCount = 0L

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper?,
        applicationContext: Context?,
        capturerObserver: CapturerObserver?
    ) {
        Log.d(TAG, "initialize() called (surfaceTextureHelper=${surfaceTextureHelper != null})")
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        Log.d(TAG, "startCapture(req=${width}x${height}@${framerate}, target=${targetWidth}x${targetHeight}@${targetFps})")
        capturing = true
        mainHandler.post { startUvc() }
    }

    override fun stopCapture() {
        Log.d(TAG, "stopCapture()")
        capturing = false
        mainHandler.post { stopUvc() }
        capturerObserver?.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        Log.d(TAG, "changeCaptureFormat(${width}x${height}@${framerate}) ignored — keeping ${actualWidth}x${actualHeight}")
    }

    override fun dispose() {
        Log.d(TAG, "dispose()")
        capturing = false
        mainHandler.post { stopUvc() }
    }

    override fun isScreencast(): Boolean = false

    private fun isUvcCamera(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_VIDEO) {
                return true
            }
        }
        return false
    }

    private fun startUvc() {
        if (cameraHelper != null) return
        val helper = CameraHelper()
        cameraHelper = helper
        helper.setStateCallback(object : ICameraHelper.StateCallback {
            override fun onAttach(device: UsbDevice) {
                if (!isUvcCamera(device)) return
                if (selectedDeviceName == device.deviceName) return
                selectedDeviceName = device.deviceName
                Log.d(TAG, "UVC attached: ${device.productName}")
                awaitingUsbPermission.set(true)
                helper.selectDevice(device)
            }

            override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
                awaitingUsbPermission.set(false)
                if (!isUvcCamera(device) || !isFirstOpen) return
                Log.d(TAG, "UVC device opened: ${device.productName}")
                helper.openCamera(UVCParam())
            }

            override fun onCameraOpen(device: UsbDevice) {
                Log.d(TAG, "UVC camera opened: ${device.productName}")
                try {
                    val sth = surfaceTextureHelper
                    if (sth == null) {
                        Log.e(TAG, "SurfaceTextureHelper is null — cannot start UVC capture")
                        capturerObserver?.onCapturerStarted(false)
                        return
                    }

                    val sizes = helper.supportedSizeList ?: emptyList()
                    val chosen = pickBestSize(sizes, targetWidth, targetHeight)
                    if (chosen != null) {
                        if (chosen.fps > targetFps) chosen.fps = targetFps
                        actualWidth = chosen.width
                        actualHeight = chosen.height
                        Log.d(TAG, "Selecting UVC size: ${chosen.width}x${chosen.height} type=${chosen.type} fps=${chosen.fps}")
                        helper.previewSize = chosen
                    }

                    cleanupSurface(helper)

                    sth.setTextureSize(actualWidth, actualHeight)
                    sth.startListening { frame ->
                        if (!capturing) return@startListening
                        val nowNs = System.nanoTime()
                        if (minFrameIntervalNs > 0L && nowNs - lastFramePushedNs < minFrameIntervalNs) {
                            return@startListening
                        }
                        lastFramePushedNs = nowNs
                        capturerObserver?.onFrameCaptured(frame)
                        val c = ++frameCount
                        if (c == 1L || c % 180L == 0L) {
                            Log.d(TAG, "Native WebRTC texture frame #$c pushed (${actualWidth}x${actualHeight} @ <=${targetFps}fps)")
                        }
                    }

                    val surface = Surface(sth.surfaceTexture)
                    previewSurface = surface
                    helper.addSurface(surface, false)
                    helper.startPreview()

                    capturerObserver?.onCapturerStarted(true)
                    Log.d(TAG, "UVC native WebRTC SurfaceTexture capturer STARTED at ${actualWidth}x${actualHeight}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start UVC capturer", e)
                    capturerObserver?.onCapturerStarted(false)
                }
            }

            override fun onCameraClose(device: UsbDevice) {
                Log.d(TAG, "UVC camera closed")
                cleanupSurface(helper)
            }

            override fun onDeviceClose(device: UsbDevice) {}
            override fun onDetach(device: UsbDevice) { selectedDeviceName = null }
            override fun onCancel(device: UsbDevice) {
                awaitingUsbPermission.set(false)
                Log.w(TAG, "USB permission denied")
                capturerObserver?.onCapturerStarted(false)
            }
        })

        val existing = helper.deviceList?.firstOrNull { isUvcCamera(it) }
        if (existing != null && selectedDeviceName != existing.deviceName) {
            selectedDeviceName = existing.deviceName
            Log.d(TAG, "Selecting already-attached UVC camera: ${existing.productName}")
            awaitingUsbPermission.set(true)
            helper.selectDevice(existing)
        }
    }

    private fun pickBestSize(sizes: List<Size>, wantW: Int, wantH: Int): Size? {
        if (sizes.isEmpty()) return null
        val exact = sizes.filter { it.width == wantW && it.height == wantH }
        if (exact.isNotEmpty()) {
            return exact.firstOrNull { it.type == UVCCamera.UVC_VS_FRAME_MJPEG } ?: exact.first()
        }
        return sizes
            .filter { it.width <= wantW && it.height <= wantH }
            .maxByOrNull { it.width * it.height }
            ?: sizes.first()
    }

    private fun cleanupSurface(helper: ICameraHelper?) {
        try {
            surfaceTextureHelper?.stopListening()
        } catch (_: Exception) {}
        previewSurface?.let { surface ->
            try {
                helper?.removeSurface(surface)
            } catch (_: Exception) {}
            try {
                surface.release()
            } catch (_: Exception) {}
        }
        previewSurface = null
    }

    private fun stopUvc() {
        awaitingUsbPermission.set(false)
        val helper = cameraHelper
        cameraHelper = null
        selectedDeviceName = null
        cleanupSurface(helper)
        try {
            helper?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing CameraHelper", e)
        }
    }

    companion object {
        private const val TAG = "JitsiNative-UVC"
        val awaitingUsbPermission = AtomicBoolean(false)
    }
}

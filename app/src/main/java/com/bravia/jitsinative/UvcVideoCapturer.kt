package com.bravia.jitsinative

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCParam
import org.webrtc.CapturerObserver
import org.webrtc.NV21Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * In-process WebRTC VideoCapturer backed directly by libuvc (UVCAndroid).
 * Feeds 1280x720 NV21 frames directly into WebRTC's hardware encoder with zero
 * WebView/WebSocket/JPEG overhead.
 */
class UvcVideoCapturer(
    private val targetWidth: Int = 1280,
    private val targetHeight: Int = 720,
    private val targetFps: Int = 30
) : VideoCapturer {

    private var capturerObserver: CapturerObserver? = null
    private var cameraHelper: ICameraHelper? = null
    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var selectedDeviceName: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Reusable NV21 byte[] pool so zero GC allocations happen at 30fps
    private val bufferPool = ConcurrentLinkedQueue<ByteArray>()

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
        Log.d(TAG, "initialize() called")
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
                helper.selectDevice(device)
            }

            override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
                if (!isUvcCamera(device) || !isFirstOpen) return
                Log.d(TAG, "UVC device opened: ${device.productName}")
                helper.openCamera(UVCParam())
            }

            override fun onCameraOpen(device: UsbDevice) {
                Log.d(TAG, "UVC camera opened: ${device.productName}")
                try {
                    val sizes = helper.supportedSizeList ?: emptyList()
                    val chosen = pickBestSize(sizes, targetWidth, targetHeight)
                    if (chosen != null) {
                        if (chosen.fps > targetFps) chosen.fps = targetFps
                        actualWidth = chosen.width
                        actualHeight = chosen.height
                        Log.d(TAG, "Selecting UVC size: ${chosen.width}x${chosen.height} type=${chosen.type} fps=${chosen.fps}")
                        helper.previewSize = chosen
                    }

                    val ht = HandlerThread("uvc-native-reader").apply { start() }
                    readerThread = ht
                    val ir = ImageReader.newInstance(actualWidth, actualHeight, PixelFormat.RGBA_8888, 2)
                    ir.setOnImageAvailableListener({ reader ->
                        try { reader.acquireLatestImage()?.close() } catch (_: Exception) {}
                    }, Handler(ht.looper))
                    imageReader = ir
                    helper.addSurface(ir.surface, false)

                    helper.startPreview()

                    helper.setFrameCallback(IFrameCallback { frame ->
                        onRawFrame(frame)
                    }, UVCCamera.PIXEL_FORMAT_NV21)

                    capturerObserver?.onCapturerStarted(true)
                    Log.d(TAG, "UVC native WebRTC capturer STARTED at ${actualWidth}x${actualHeight}")
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start UVC capturer", e)
                    capturerObserver?.onCapturerStarted(false)
                }
            }

            override fun onCameraClose(device: UsbDevice) {
                Log.d(TAG, "UVC camera closed")
                cleanupReader(helper)
            }

            override fun onDeviceClose(device: UsbDevice) {}
            override fun onDetach(device: UsbDevice) { selectedDeviceName = null }
            override fun onCancel(device: UsbDevice) {
                Log.w(TAG, "USB permission denied")
                capturerObserver?.onCapturerStarted(false)
            }
        })

        val existing = helper.deviceList?.firstOrNull { isUvcCamera(it) }
        if (existing != null && selectedDeviceName != existing.deviceName) {
            selectedDeviceName = existing.deviceName
            Log.d(TAG, "Selecting already-attached UVC camera: ${existing.productName}")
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

    private fun onRawFrame(frame: ByteBuffer) {
        if (!capturing) return
        val observer = capturerObserver ?: return
        val len = frame.remaining()
        val w = actualWidth
        val h = actualHeight
        val expected = w * h * 3 / 2
        if (len < expected) return

        var buf = bufferPool.poll()
        if (buf == null || buf.size != len) {
            buf = ByteArray(len)
        }
        frame.get(buf, 0, len)

        val recycled = buf
        val nv21Buffer = NV21Buffer(recycled, w, h) {
            if (bufferPool.size < 4) {
                bufferPool.offer(recycled)
            }
        }
        val videoFrame = VideoFrame(nv21Buffer, 0, System.nanoTime())
        observer.onFrameCaptured(videoFrame)
        videoFrame.release()

        val c = ++frameCount
        if (c == 1L || c % 180L == 0L) {
            Log.d(TAG, "Native WebRTC frame #$c pushed (${w}x${h})")
        }
    }

    private fun cleanupReader(helper: ICameraHelper?) {
        imageReader?.let {
            try {
                helper?.removeSurface(it.surface)
                it.close()
            } catch (_: Exception) {}
        }
        imageReader = null
        readerThread?.quitSafely()
        readerThread = null
    }

    private fun stopUvc() {
        val helper = cameraHelper
        cameraHelper = null
        selectedDeviceName = null
        cleanupReader(helper)
        try {
            helper?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing CameraHelper", e)
        }
    }

    companion object {
        private const val TAG = "JitsiNative-UVC"
    }
}

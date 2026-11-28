package com.oney.WebRTCModule;

import android.content.Context;
import android.util.Log;
import androidx.core.util.Consumer;
import com.bravia.jitsinative.UvcVideoCapturer;
import com.facebook.react.bridge.ReadableMap;
import com.facebook.react.bridge.WritableMap;
import org.webrtc.CameraEnumerator;
import org.webrtc.VideoCapturer;

/**
 * Drop-in override of react-native-webrtc's CameraCaptureController that feeds
 * our direct libuvc 1280x720@30fps UvcVideoCapturer straight into WebRTC.
 */
public class CameraCaptureController extends AbstractVideoCaptureController {
    private static final String TAG = "JitsiNative-CamCtrl";
    private static final String UVC_DEVICE_ID = "0";

    private final Context context;
    private final CameraEnumerator cameraEnumerator;
    private ReadableMap constraints;

    public CameraCaptureController(
            Context context,
            CameraEnumerator cameraEnumerator,
            ReadableMap constraints) {
        super(1280, 720, 30);
        this.context = context;
        this.cameraEnumerator = cameraEnumerator;
        this.constraints = constraints;
        this.actualWidth = 1280;
        this.actualHeight = 720;
        this.actualFps = 30;
        Log.d(TAG, "Custom UVC CameraCaptureController created (1280x720@30)");
    }

    @Override
    public String getDeviceId() {
        return UVC_DEVICE_ID;
    }

    @Override
    public WritableMap getSettings() {
        WritableMap settings = super.getSettings();
        settings.putString("deviceId", UVC_DEVICE_ID);
        settings.putString("facingMode", "user");
        settings.putInt("width", actualWidth);
        settings.putInt("height", actualHeight);
        settings.putDouble("frameRate", (double) actualFps);
        return settings;
    }

    @Override
    public void applyConstraints(ReadableMap constraints, Consumer<Exception> constraintsCallback) {
        this.constraints = constraints;
        if (constraintsCallback != null) {
            constraintsCallback.accept(null);
        }
    }

    @Override
    protected VideoCapturer createVideoCapturer() {
        Log.d(TAG, "createVideoCapturer() -> UvcVideoCapturer(1280x720@30)");
        return new UvcVideoCapturer(1280, 720, 30);
    }
}

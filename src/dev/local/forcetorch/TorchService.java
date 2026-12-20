package dev.local.forcetorch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.service.quicksettings.TileService;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Keeps the flash LED on. Three ways of doing it:
 *
 * "system"  CameraManager.setTorchMode(): what the built-in flashlight uses.
 *           Fails with "camera in use", or when the camera claims to have no flash.
 * "camera2" Open the camera like a camera app, run an invisible preview and
 *           request FLASH_MODE_TORCH. We ask for torch even if the camera
 *           reports "no flash", since a half-connected camera board can report
 *           wrong metadata while the LED still works.
 * "legacy"  The old android.hardware.Camera API with flash-mode=torch, which
 *           many third-party camera apps still use.
 */
public class TorchService extends Service {
    static final String TAG = "ForceTorch";
    static final String ACTION_ON = "dev.local.forcetorch.ON";
    static final String ACTION_OFF = "dev.local.forcetorch.OFF";
    static final String ACTION_TOGGLE = "dev.local.forcetorch.TOGGLE";
    static final String ACTION_GESTURE_ON = "dev.local.forcetorch.GESTURE_ON";
    static final String ACTION_GESTURE_OFF = "dev.local.forcetorch.GESTURE_OFF";

    static final String PREFS = "prefs";
    static final String PREF_METHOD = "method";   // auto | camera2 | legacy
    static final String PREF_CAMERA = "camera";   // "" = auto, else a camera id
    static final String PREF_GESTURE = "gesture";          // boolean: chop gesture wanted
    static final String PREF_SENSITIVITY = "sensitivity";  // "0" low, "1" medium, "2" high
    static final String METHOD_AUTO = "auto";
    static final String METHOD_CAMERA2 = "camera2";
    static final String METHOD_LEGACY = "legacy";

    private static final String CHANNEL = "torch";
    private static final String CHANNEL_GESTURE = "gesture";
    private static final int NOTIF_ID = 1;

    // Read by the UI and the Quick Settings tile.
    static volatile boolean running;
    static volatile String status = "Off";
    static volatile boolean gestureActive;

    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler cam;
    private CameraManager cm;
    private boolean inForeground;

    // Chop gesture state
    private SensorManager sensors;
    private ChopDetector chop;
    private PowerManager.WakeLock wakeLock;

    // "system" state
    private String systemTorchId;
    private boolean systemTorchSeenOn;
    private CameraManager.TorchCallback torchCallback;

    // "camera2" state
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;

    // "legacy" state
    @SuppressWarnings("deprecation")
    private android.hardware.Camera legacy;
    private SurfaceTexture legacyTexture;

    @Override
    public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("torch-camera");
        thread.start();
        cam = new Handler(thread.getLooper());
        cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_ON : intent.getAction();
        if (ACTION_TOGGLE.equals(action)) action = running ? ACTION_OFF : ACTION_ON;

        if (ACTION_OFF.equals(action)) {
            shutdown("Off");
        } else if (ACTION_GESTURE_OFF.equals(action)) {
            stopGesture();
            if (!running) stopEverything();
            else updateNotification();
        } else if (ACTION_GESTURE_ON.equals(action)) {
            if (!ensureForeground()) return START_NOT_STICKY;
            startGesture();
        } else if (!running) {
            if (!ensureForeground()) return START_NOT_STICKY;
            torchOn();
        }
        return START_NOT_STICKY;
    }

    /**
     * Must happen while one of our screens is visible: Android only lets a
     * camera foreground service use the camera later if it started that way.
     */
    private boolean ensureForeground() {
        if (inForeground) return true;
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIF_ID, n);
            }
            inForeground = true;
            return true;
        } catch (RuntimeException e) {
            Log.e(TAG, "startForeground failed", e);
            setStatus("Failed: could not start (" + e.getMessage() + ")");
            toast("Force Torch: open the app once so it can use the camera");
            if (!running && !gestureActive) stopSelf();
            return false;
        }
    }

    private void torchOn() {
        running = true;
        setStatus("Turning on…");
        updateNotification();
        cam.post(this::turnOn);
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Flashlight on",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CHANNEL_GESTURE) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_GESTURE,
                    "Chop gesture ready (you can hide this)", NotificationManager.IMPORTANCE_MIN);
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        if (running || !gestureActive) {
            PendingIntent off = PendingIntent.getService(this, 0,
                    new Intent(this, TorchService.class).setAction(ACTION_OFF),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            return new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_torch)
                    .setContentTitle("Flashlight is on")
                    .setContentText("Tap \"Turn off\" to switch it off")
                    .setContentIntent(open)
                    .setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "Turn off", off).build())
                    .build();
        }
        PendingIntent gestureOff = PendingIntent.getService(this, 2,
                new Intent(this, TorchService.class).setAction(ACTION_GESTURE_OFF),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_GESTURE)
                .setSmallIcon(R.drawable.ic_torch)
                .setContentTitle("Chop gesture ready")
                .setContentText("Chop the phone twice to toggle the flashlight")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Disable gesture", gestureOff).build())
                .build();
    }

    private void updateNotification() {
        if (!inForeground) return;
        getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification());
    }

    // ---- chop gesture ----

    private void startGesture() {
        if (gestureActive) return;
        sensors = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        Sensor accel = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null) {
            toast("Force Torch: no accelerometer found");
            if (!running) stopEverything();
            return;
        }
        int sensitivity = 1;
        try {
            sensitivity = Integer.parseInt(getSharedPreferences(PREFS, MODE_PRIVATE)
                    .getString(PREF_SENSITIVITY, "1"));
        } catch (NumberFormatException ignored) {
        }
        chop = new ChopDetector(sensitivity, () -> main.post(this::onChop));
        sensors.registerListener(chop, accel, SensorManager.SENSOR_DELAY_GAME, cam);
        // Keep the CPU awake enough to read the sensor with the screen off.
        wakeLock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ForceTorch:chop");
        wakeLock.acquire();
        gestureActive = true;
        updateNotification();
        refreshTile(this);
    }

    private void stopGesture() {
        if (chop != null) {
            sensors.unregisterListener(chop);
            chop = null;
        }
        if (wakeLock != null) {
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        }
        gestureActive = false;
    }

    private void onChop() {
        if (!gestureActive) return;
        Vibrator v = getSystemService(Vibrator.class);
        if (v != null) v.vibrate(VibrationEffect.createOneShot(running ? 40 : 90,
                VibrationEffect.DEFAULT_AMPLITUDE));
        if (running) shutdown("Off");
        else torchOn();
    }

    // ---- runs on the camera thread ----

    private void turnOn() {
        if (!running) return;
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String method = prefs.getString(PREF_METHOD, METHOD_AUTO);
        String id = prefs.getString(PREF_CAMERA, "");
        if (id.isEmpty()) {
            List<String> c = candidateCameras(cm);
            if (c.isEmpty()) {
                fail("no cameras are visible to apps");
                return;
            }
            id = c.get(0);
        }

        if (METHOD_LEGACY.equals(method)) {
            legacyTorch(id, false);
            return;
        }
        if (METHOD_AUTO.equals(method) && hasFlashFlag(cm, id)) {
            try {
                cm.setTorchMode(id, true);
                systemTorchId = id;
                watchSystemTorch();
                setStatus("On (system torch, camera " + id + ")");
                return;
            } catch (CameraAccessException | RuntimeException e) {
                Log.w(TAG, "setTorchMode failed, falling back to camera method", e);
            }
        }
        // In auto mode, if Camera2 cannot even open a session, try the legacy API next.
        camera2Torch(id, METHOD_AUTO.equals(method));
    }

    /** Stop the service if something else switches the system torch off. */
    private void watchSystemTorch() {
        systemTorchSeenOn = false;
        torchCallback = new CameraManager.TorchCallback() {
            @Override
            public void onTorchModeChanged(String cameraId, boolean enabled) {
                if (!cameraId.equals(systemTorchId)) return;
                if (enabled) {
                    systemTorchSeenOn = true;
                } else if (systemTorchSeenOn) {
                    systemTorchId = null; // already off, nothing to undo
                    main.post(() -> shutdown("Off"));
                }
            }
        };
        cm.registerTorchCallback(torchCallback, cam);
    }

    private void camera2Torch(String id, boolean legacyFallback) {
        setStatus("Opening camera " + id + "…");
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (!running) {
                        d.close();
                        return;
                    }
                    device = d;
                    startTorchSession(id, legacyFallback);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (device == d) device = null;
                    if (running) fail("another app took the camera");
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    if (device == d) device = null;
                    if (running) camera2Failed(id, "camera error " + error, legacyFallback);
                }
            }, cam);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.e(TAG, "openCamera failed", e);
            camera2Failed(id, "could not open camera " + id + ": " + e.getMessage(), legacyFallback);
        }
    }

    private void camera2Failed(String id, String why, boolean legacyFallback) {
        releaseCamera();
        if (legacyFallback && running) {
            Log.w(TAG, "camera2 failed (" + why + "), trying legacy API");
            legacyTorch(id, true);
        } else {
            fail(why);
        }
    }

    private void startTorchSession(String id, boolean legacyFallback) {
        try {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size small = new Size(320, 240);
            if (map != null) {
                Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                if (sizes != null && sizes.length > 0) {
                    small = sizes[0];
                    for (Size s : sizes) {
                        if ((long) s.getWidth() * s.getHeight()
                                < (long) small.getWidth() * small.getHeight()) small = s;
                    }
                }
            }
            reader = ImageReader.newInstance(small.getWidth(), small.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            // Throw frames away as they arrive so the camera never stalls.
            reader.setOnImageAvailableListener(r -> {
                Image img = r.acquireLatestImage();
                if (img != null) img.close();
            }, cam);
            final Surface surface = reader.getSurface();

            device.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (!running || device == null) {
                                s.close();
                                return;
                            }
                            session = s;
                            try {
                                CaptureRequest.Builder b =
                                        device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(surface);
                                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                                s.setRepeatingRequest(b.build(), null, cam);
                                setStatus("On (camera method, camera " + id + ")");
                            } catch (CameraAccessException | RuntimeException e) {
                                Log.e(TAG, "repeating request failed", e);
                                camera2Failed(id, "torch request failed: " + e.getMessage(),
                                        legacyFallback);
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            camera2Failed(id, "camera session could not be configured", legacyFallback);
                        }
                    }, cam);
        } catch (CameraAccessException | RuntimeException e) {
            Log.e(TAG, "session setup failed", e);
            camera2Failed(id, "camera session failed: " + e.getMessage(), legacyFallback);
        }
    }

    /**
     * The old API numbers cameras 0..n-1, which does not always match the new API's ids.
     * Try the most likely index for the chosen camera first, then the other
     * back cameras, then everything else.
     */
    @SuppressWarnings("deprecation")
    private void legacyTorch(String id, boolean isFallback) {
        if (!running) return;
        int n = android.hardware.Camera.getNumberOfCameras();
        List<Integer> order = new ArrayList<>();
        try {
            List<String> listed = new ArrayList<>();
            Collections.addAll(listed, cm.getCameraIdList());
            int pos = listed.indexOf(id);
            if (pos >= 0 && pos < n) order.add(pos);
        } catch (Exception ignored) {
        }
        try {
            int parsed = Integer.parseInt(id);
            if (parsed < n && !order.contains(parsed)) order.add(parsed);
        } catch (NumberFormatException ignored) {
        }
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < n; i++) {
                if (order.contains(i)) continue;
                android.hardware.Camera.CameraInfo info = new android.hardware.Camera.CameraInfo();
                try {
                    android.hardware.Camera.getCameraInfo(i, info);
                } catch (RuntimeException e) {
                    continue;
                }
                boolean back = info.facing == android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK;
                if (pass == 1 || back) order.add(i);
            }
        }
        if (order.isEmpty()) {
            fail("the legacy camera API sees no cameras");
            return;
        }

        String lastError = "";
        for (int index : order) {
            if (!running) return;
            setStatus("Opening legacy camera " + index + "…");
            try {
                legacy = android.hardware.Camera.open(index);
                boolean set = setLegacyTorch();
                legacyTexture = new SurfaceTexture(0);
                legacy.setPreviewTexture(legacyTexture);
                legacy.startPreview();
                // Some devices only accept torch once preview is running.
                set = setLegacyTorch() || set;
                if (set) {
                    setStatus("On (legacy method, legacy camera " + index + ")"
                            + (isFallback ? " – camera method failed" : ""));
                    return;
                }
                lastError = "legacy camera " + index + " refused torch (flash modes: "
                        + legacy.getParameters().getSupportedFlashModes() + ")";
            } catch (Exception e) {
                Log.e(TAG, "legacy torch failed on " + index, e);
                lastError = "legacy camera " + index + ": " + e.getMessage();
            }
            releaseCamera();
        }
        fail(lastError);
    }

    @SuppressWarnings("deprecation")
    private boolean setLegacyTorch() {
        try {
            android.hardware.Camera.Parameters p = legacy.getParameters();
            p.set("flash-mode", "torch"); // set raw, even if not in the "supported" list
            legacy.setParameters(p);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "legacy setParameters(torch) refused", e);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private void releaseCamera() {
        if (torchCallback != null) {
            cm.unregisterTorchCallback(torchCallback);
            torchCallback = null;
        }
        if (systemTorchId != null) {
            try {
                cm.setTorchMode(systemTorchId, false);
            } catch (Exception ignored) {
            }
            systemTorchId = null;
        }
        if (session != null) {
            try {
                session.stopRepeating();
            } catch (Exception ignored) {
            }
            session.close();
            session = null;
        }
        if (device != null) {
            device.close();
            device = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        if (legacy != null) {
            try {
                android.hardware.Camera.Parameters p = legacy.getParameters();
                p.set("flash-mode", "off");
                legacy.setParameters(p);
            } catch (Exception ignored) {
            }
            try {
                legacy.stopPreview();
            } catch (Exception ignored) {
            }
            legacy.release();
            legacy = null;
        }
        if (legacyTexture != null) {
            legacyTexture.release();
            legacyTexture = null;
        }
    }

    private void fail(String why) {
        Log.e(TAG, "torch failed: " + why);
        toast("Force Torch: " + why);
        main.post(() -> shutdown("Failed: " + why));
    }

    // ---- main thread ----

    private void shutdown(String finalStatus) {
        running = false;
        cam.post(this::releaseCamera);
        setStatus(finalStatus);
        if (gestureActive) updateNotification(); // keep listening for the next chop
        else stopEverything();
    }

    private void stopEverything() {
        inForeground = false;
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopGesture();
        running = false;
        cam.post(this::releaseCamera);
        thread.quitSafely();
        refreshTile(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void setStatus(String s) {
        status = s;
        refreshTile(this);
    }

    private void toast(String msg) {
        main.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }

    static void refreshTile(Context ctx) {
        try {
            TileService.requestListeningState(ctx, new ComponentName(ctx, TorchTileService.class));
        } catch (Exception ignored) {
        }
    }

    // ---- camera discovery (shared with the UI) ----

    /** Listed camera ids plus any unlisted ids 0-15 the camera service will still describe. */
    static List<String> allCameraIds(CameraManager cm) {
        Set<String> ids = new LinkedHashSet<>();
        try {
            Collections.addAll(ids, cm.getCameraIdList());
        } catch (Exception e) {
            Log.e(TAG, "camera enumeration failed", e);
        }
        for (int i = 0; i < 16; i++) {
            String id = String.valueOf(i);
            if (ids.contains(id)) continue;
            try {
                cm.getCameraCharacteristics(id);
                ids.add(id);
            } catch (Exception ignored) {
            }
        }
        return new ArrayList<>(ids);
    }

    static boolean hasFlashFlag(CameraManager cm, String id) {
        try {
            return Boolean.TRUE.equals(cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        } catch (Exception e) {
            return false;
        }
    }

    static Integer facing(CameraManager cm, String id) {
        try {
            return cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Best guesses first: back camera with flash, any camera with flash, then back
     * cameras that claim no flash (the flag may be wrong), then everything else.
     */
    static List<String> candidateCameras(CameraManager cm) {
        List<String> all = allCameraIds(cm);
        List<String> out = new ArrayList<>();
        for (int pass = 0; pass < 4; pass++) {
            for (String id : all) {
                if (out.contains(id)) continue;
                boolean flash = hasFlashFlag(cm, id);
                Integer f = facing(cm, id);
                boolean back = f != null && f == CameraCharacteristics.LENS_FACING_BACK;
                if ((pass == 0 && flash && back) || (pass == 1 && flash)
                        || (pass == 2 && back) || pass == 3) {
                    out.add(id);
                }
            }
        }
        return out;
    }
}

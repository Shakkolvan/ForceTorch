package dev.local.forcetorch;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String[] MOTO_CAMERA_PACKAGES = {
            "com.motorola.camera3", "com.motorola.camera2",
            "com.motorola.camera", "com.motorola.cameraone",
    };

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Button toggle;
    private TextView statusView;
    private TextView diagView;
    private CameraManager cm;
    private LinearLayout cameraSpinnerHolder;
    private Switch gestureSwitch;
    private boolean updatingSwitch;
    private String lastSensitivity;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 400);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        int pad = dp(20);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        toggle = new Button(this);
        toggle.setTextSize(28);
        toggle.setMinHeight(dp(140));
        toggle.setOnClickListener(v -> toggleTorch());
        root.addView(toggle, matchWrap());

        statusView = new TextView(this);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(0, dp(8), 0, dp(16));
        root.addView(statusView, matchWrap());

        SharedPreferences prefs = getSharedPreferences(TorchService.PREFS, MODE_PRIVATE);
        addLabel(root, "Method");
        String[] methodValues = {TorchService.METHOD_AUTO, TorchService.METHOD_CAMERA2,
                TorchService.METHOD_LEGACY};
        String[] methodLabels = {"Auto (system torch → camera → legacy)",
                "Camera method", "Legacy camera method (old API)"};
        root.addView(prefSpinner(prefs, TorchService.PREF_METHOD, methodValues, methodLabels),
                matchWrap());

        addLabel(root, "Camera");
        cameraSpinnerHolder = new LinearLayout(this);
        root.addView(cameraSpinnerHolder, matchWrap());
        buildCameraSpinner();

        TextView hint = new TextView(this);
        hint.setText("If it says \"On\" but the LED stays dark, try another method or camera. "
                + "Changes apply the next time you turn it on.");
        hint.setPadding(0, dp(8), 0, 0);
        root.addView(hint, matchWrap());

        addHeading(root, "Chop gesture");
        gestureSwitch = new Switch(this);
        gestureSwitch.setText("Chop twice to toggle the flashlight");
        gestureSwitch.setOnCheckedChangeListener((b, on) -> {
            if (updatingSwitch) return;
            prefs.edit().putBoolean(TorchService.PREF_GESTURE, on).apply();
            setGesture(on);
        });
        root.addView(gestureSwitch, matchWrap());

        addLabel(root, "Gesture sensitivity");
        Spinner sens = prefSpinner(prefs, TorchService.PREF_SENSITIVITY,
                new String[]{"1", "0", "2"},
                new String[]{"Medium", "Low (fewer accidental triggers)", "High (gentler chop)"});
        root.addView(sens, matchWrap());

        Button battery = new Button(this);
        battery.setText("Let it run in the background (battery setting)");
        battery.setOnClickListener(v -> askBatteryExemption());
        root.addView(battery, matchWrap());

        TextView gestureHint = new TextView(this);
        gestureHint.setText("Works with the screen off. It keeps the motion sensor running, so expect "
                + "some extra battery use. After a restart, tap the notification (or open this app) "
                + "once to re-enable it.");
        gestureHint.setPadding(0, dp(8), 0, 0);
        root.addView(gestureHint, matchWrap());

        addHeading(root, "Fix the built-in flashlight");

        Button kick = new Button(this);
        kick.setText("Try to release stuck camera");
        kick.setOnClickListener(v -> releaseStuckCamera());
        root.addView(kick, matchWrap());

        Button forceStop = new Button(this);
        forceStop.setText("Open camera app info (Force stop)");
        forceStop.setOnClickListener(v -> openCameraAppInfo());
        root.addView(forceStop, matchWrap());

        addHeading(root, "Diagnostics");
        Button diag = new Button(this);
        diag.setText("Deep scan (briefly opens each camera)");
        diag.setOnClickListener(v -> deepScan());
        root.addView(diag, matchWrap());

        diagView = new TextView(this);
        diagView.setTextIsSelectable(true);
        diagView.setTypeface(android.graphics.Typeface.MONOSPACE);
        diagView.setPadding(0, dp(8), 0, 0);
        root.addView(diagView, matchWrap());

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);

        askPermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Re-arm the gesture if it was on before a reboot or update.
        if (hasCamera() && !TorchService.gestureActive
                && getSharedPreferences(TorchService.PREFS, MODE_PRIVATE)
                .getBoolean(TorchService.PREF_GESTURE, false)) {
            setGesture(true);
        }
        ui.post(poll);
        if (hasCamera()) runDiagnostics(null);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(poll);
        super.onPause();
    }

    private void refresh() {
        updatingSwitch = true;
        gestureSwitch.setChecked(TorchService.gestureActive);
        updatingSwitch = false;
        // Sensitivity is read when the gesture starts, so restart it after a change.
        String sens = getSharedPreferences(TorchService.PREFS, MODE_PRIVATE)
                .getString(TorchService.PREF_SENSITIVITY, "1");
        if (lastSensitivity != null && !lastSensitivity.equals(sens) && TorchService.gestureActive) {
            setGesture(false);
            ui.postDelayed(() -> setGesture(true), 300);
        }
        lastSensitivity = sens;
        toggle.setText(TorchService.running ? "TURN OFF" : "TURN ON");
        statusView.setText("Status: " + TorchService.status);
    }

    private void toggleTorch() {
        if (!hasCamera()) {
            askPermissions();
            return;
        }
        startService(new Intent(this, TorchService.class).setAction(TorchService.ACTION_TOGGLE));
    }

    private void setGesture(boolean on) {
        if (on && !hasCamera()) {
            askPermissions();
            return;
        }
        startService(new Intent(this, TorchService.class).setAction(
                on ? TorchService.ACTION_GESTURE_ON : TorchService.ACTION_GESTURE_OFF));
    }

    private void askBatteryExemption() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "Already allowed to run in the background", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private boolean hasCamera() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void askPermissions() {
        List<String> need = new ArrayList<>();
        if (!hasCamera()) need.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (hasCamera()) {
            buildCameraSpinner();
            runDiagnostics(null);
        } else Toast.makeText(this, "Camera permission is needed to drive the flash LED",
                Toast.LENGTH_LONG).show();
    }

    /**
     * Option 2: briefly open (and close) every camera as a foreground app. If a
     * dead or background client is still holding a camera, the camera service
     * evicts it in our favour; once we close, the system torch may become
     * available again for the built-in flashlight tile.
     */
    private void releaseStuckCamera() {
        if (!hasCamera()) {
            askPermissions();
            return;
        }
        if (TorchService.running) {
            Toast.makeText(this, "Turn the light off first", Toast.LENGTH_SHORT).show();
            return;
        }
        diagView.setText("Opening each camera to evict stuck clients…");
        HandlerThread t = new HandlerThread("kick");
        t.start();
        Handler h = new Handler(t.getLooper());
        h.post(() -> {
            String[] ids = TorchService.allCameraIds(cm).toArray(new String[0]);
            StringBuilder log = new StringBuilder();
            kickNext(ids, 0, h, log, () -> {
                t.quitSafely();
                // Give cameraserver a moment to update torch availability.
                ui.postDelayed(() -> runDiagnostics(log.toString()), 800);
            });
        });
    }

    private void kickNext(String[] ids, int i, Handler h, StringBuilder log, Runnable done) {
        if (i >= ids.length) {
            done.run();
            return;
        }
        String id = ids[i];
        Runnable next = () -> kickNext(ids, i + 1, h, log, done);
        try {
            cm.openCamera(id, new CameraDevice.StateCallback() {
                boolean finished;

                private void finish(String what) {
                    if (finished) return;
                    finished = true;
                    log.append("camera ").append(id).append(": ").append(what).append('\n');
                    h.postDelayed(next, 300);
                }

                @Override
                public void onOpened(CameraDevice d) {
                    d.close();
                    finish("opened + released");
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    finish("disconnected");
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    finish("error " + error);
                }
            }, h);
        } catch (Exception e) {
            log.append("camera ").append(id).append(": ").append(e.getMessage()).append('\n');
            h.post(next);
        }
    }

    private void openCameraAppInfo() {
        PackageManager pm = getPackageManager();
        for (String pkg : MOTO_CAMERA_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
            } catch (PackageManager.NameNotFoundException e) {
                continue;
            }
            Toast.makeText(this, "Tap \"Force stop\", then come back and try the built-in flashlight",
                    Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + pkg)));
            return;
        }
        Toast.makeText(this, "Moto camera app not found; opening the app list",
                Toast.LENGTH_LONG).show();
        startActivity(new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS));
    }

    /** List cameras, what they report, and whether the system torch is usable. */
    private void runDiagnostics(String prefix) {
        if (!hasCamera()) return;
        Map<String, String> torch = new LinkedHashMap<>();
        CameraManager.TorchCallback cb = new CameraManager.TorchCallback() {
            @Override
            public void onTorchModeChanged(String id, boolean enabled) {
                torch.put(id, enabled ? "ON" : "available");
            }

            @Override
            public void onTorchModeUnavailable(String id) {
                torch.put(id, "UNAVAILABLE (in use)");
            }
        };
        cm.registerTorchCallback(cb, ui);
        ui.postDelayed(() -> {
            cm.unregisterTorchCallback(cb);
            StringBuilder sb = new StringBuilder();
            if (prefix != null) sb.append(prefix).append('\n');
            List<String> listed = new ArrayList<>();
            try {
                Collections.addAll(listed, cm.getCameraIdList());
            } catch (Exception e) {
                sb.append("Could not list cameras: ").append(e).append('\n');
            }
            for (String id : TorchService.allCameraIds(cm)) {
                sb.append("camera ").append(id).append("  ")
                        .append(facingName(TorchService.facing(cm, id)))
                        .append(TorchService.hasFlashFlag(cm, id) ? "  flash" : "  no flash(?)");
                if (!listed.contains(id)) sb.append("  [hidden]");
                try {
                    CameraCharacteristics c = cm.getCameraCharacteristics(id);
                    Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
                    sb.append("\n   hw level ").append(level);
                    if (Build.VERSION.SDK_INT >= 28 && !c.getPhysicalCameraIds().isEmpty()) {
                        sb.append(", physical ").append(c.getPhysicalCameraIds());
                    }
                } catch (Exception ignored) {
                }
                if (torch.containsKey(id)) sb.append("\n   system torch: ").append(torch.get(id));
                sb.append('\n');
            }
            List<String> cands = TorchService.candidateCameras(cm);
            sb.append("\nauto camera choice: ").append(cands.isEmpty() ? "none" : cands.get(0));
            sb.append("\n(\"no flash(?)\" may be wrong on a damaged board; Force Torch tries anyway)");
            diagView.setText(sb.toString());
        }, 500);
    }

    /** Also ask the old camera API what each camera supports; it needs to open them. */
    @SuppressWarnings("deprecation")
    private void deepScan() {
        if (!hasCamera()) {
            askPermissions();
            return;
        }
        if (TorchService.running) {
            Toast.makeText(this, "Turn the light off first", Toast.LENGTH_SHORT).show();
            return;
        }
        diagView.setText("Scanning…");
        new Thread(() -> {
            StringBuilder sb = new StringBuilder("Legacy API view:\n");
            int n = android.hardware.Camera.getNumberOfCameras();
            sb.append("  ").append(n).append(" camera(s)\n");
            for (int i = 0; i < n; i++) {
                android.hardware.Camera.CameraInfo info = new android.hardware.Camera.CameraInfo();
                sb.append("  camera ").append(i).append(": ");
                try {
                    android.hardware.Camera.getCameraInfo(i, info);
                    sb.append(info.facing == android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK
                            ? "back" : "front");
                    android.hardware.Camera c = android.hardware.Camera.open(i);
                    try {
                        sb.append(", flash modes ")
                                .append(c.getParameters().getSupportedFlashModes());
                    } finally {
                        c.release();
                    }
                } catch (Exception e) {
                    sb.append("error ").append(e.getMessage());
                }
                sb.append('\n');
            }
            ui.post(() -> runDiagnostics(sb.toString()));
        }).start();
    }

    private void buildCameraSpinner() {
        SharedPreferences prefs = getSharedPreferences(TorchService.PREFS, MODE_PRIVATE);
        List<String> ids = hasCamera() ? TorchService.allCameraIds(cm) : new ArrayList<>();
        String[] values = new String[ids.size() + 1];
        String[] labels = new String[ids.size() + 1];
        values[0] = "";
        labels[0] = "Auto";
        for (int i = 0; i < ids.size(); i++) {
            String id = ids.get(i);
            values[i + 1] = id;
            labels[i + 1] = "Camera " + id + " (" + facingName(TorchService.facing(cm, id)).trim()
                    + (TorchService.hasFlashFlag(cm, id) ? ", flash" : "") + ")";
        }
        cameraSpinnerHolder.removeAllViews();
        cameraSpinnerHolder.addView(prefSpinner(prefs, TorchService.PREF_CAMERA, values, labels),
                matchWrap());
    }

    private Spinner prefSpinner(SharedPreferences prefs, String key, String[] values, String[] labels) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        String cur = prefs.getString(key, values[0]);
        for (int i = 0; i < values.length; i++) if (values[i].equals(cur)) sp.setSelection(i);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.edit().putString(key, values[pos]).apply();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        return sp;
    }

    private void addLabel(LinearLayout root, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setPadding(0, dp(12), 0, 0);
        root.addView(tv, matchWrap());
    }

    private static String facingName(Integer f) {
        if (f == null) return "unknown";
        switch (f) {
            case CameraCharacteristics.LENS_FACING_BACK: return "back ";
            case CameraCharacteristics.LENS_FACING_FRONT: return "front";
            default: return "external";
        }
    }

    private void addHeading(LinearLayout root, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(18);
        tv.setPadding(0, dp(24), 0, dp(4));
        root.addView(tv, matchWrap());
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}

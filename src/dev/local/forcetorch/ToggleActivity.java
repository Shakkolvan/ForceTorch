package dev.local.forcetorch;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;

/** Invisible activity: toggles the light and closes. Used by the launcher icon and the QS tile. */
public class ToggleActivity extends Activity {
    static final String ACTION_START_GESTURE = "dev.local.forcetorch.START_GESTURE";

    @Override
    protected void onResume() {
        super.onResume();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            startActivity(new Intent(this, MainActivity.class));
        } else {
            // Started while this activity is visible, so the camera foreground service is allowed.
            String action = ACTION_START_GESTURE.equals(getIntent().getAction())
                    ? TorchService.ACTION_GESTURE_ON : TorchService.ACTION_TOGGLE;
            startService(new Intent(this, TorchService.class).setAction(action));
        }
        finish();
        overridePendingTransition(0, 0);
    }
}

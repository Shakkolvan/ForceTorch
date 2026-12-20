package dev.local.forcetorch;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** Quick Settings tile. Add it from the pull-down shade's edit (pencil) screen. */
public class TorchTileService extends TileService {
    @Override
    public void onStartListening() {
        update();
    }

    @Override
    public void onClick() {
        if (TorchService.running) {
            // Our foreground service is already running, so we can talk to it directly.
            startService(new Intent(this, TorchService.class).setAction(TorchService.ACTION_OFF));
            return;
        }
        // Turning on needs a visible activity so Android lets us use the camera.
        Intent i = new Intent(this, ToggleActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapseCompat(i);
        }
    }

    @SuppressWarnings("deprecation")
    private void startActivityAndCollapseCompat(Intent i) {
        startActivityAndCollapse(i);
    }

    private void update() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(TorchService.running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.updateTile();
    }
}

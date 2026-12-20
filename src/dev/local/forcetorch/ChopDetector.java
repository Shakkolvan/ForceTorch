package dev.local.forcetorch;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.os.SystemClock;

/**
 * Detects a quick chop/shake: several hard jolts within a short window.
 * A double "chop" (like Motorola's gesture) produces about four jolts;
 * normal handling, walking and putting the phone down produce one or two.
 */
class ChopDetector implements SensorEventListener {
    interface Listener {
        void onChop();
    }

    private static final int JOLTS_NEEDED = 3;
    private static final long WINDOW_MS = 900;
    private static final long JOLT_GAP_MS = 120;   // one swing counts once
    private static final long COOLDOWN_MS = 1500;  // don't toggle twice per gesture

    private final Listener listener;
    private final float threshold;
    private final float[] gravity = new float[3];
    private boolean primed;
    private final long[] jolts = new long[JOLTS_NEEDED];
    private int joltCount;
    private long lastJolt;
    private long lastTrigger;

    /** sensitivity: 0 = low, 1 = medium, 2 = high */
    ChopDetector(int sensitivity, Listener listener) {
        this.listener = listener;
        this.threshold = sensitivity <= 0 ? 24f : sensitivity == 1 ? 18f : 13f; // m/s², gravity removed
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        // Low-pass filter tracks gravity; what's left is the motion we care about.
        if (!primed) {
            System.arraycopy(e.values, 0, gravity, 0, 3);
            primed = true;
            return;
        }
        float lx = 0, ly = 0, lz = 0;
        for (int i = 0; i < 3; i++) {
            gravity[i] = 0.85f * gravity[i] + 0.15f * e.values[i];
        }
        lx = e.values[0] - gravity[0];
        ly = e.values[1] - gravity[1];
        lz = e.values[2] - gravity[2];
        float mag = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);

        long now = SystemClock.elapsedRealtime();
        if (mag < threshold || now - lastJolt < JOLT_GAP_MS || now - lastTrigger < COOLDOWN_MS) return;
        lastJolt = now;

        // Keep the timestamps of the last few jolts in a ring.
        jolts[joltCount % JOLTS_NEEDED] = now;
        joltCount++;
        if (joltCount >= JOLTS_NEEDED) {
            long oldest = jolts[joltCount % JOLTS_NEEDED];
            if (now - oldest <= WINDOW_MS) {
                lastTrigger = now;
                joltCount = 0;
                listener.onChop();
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}

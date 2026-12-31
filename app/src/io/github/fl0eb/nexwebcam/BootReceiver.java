package io.github.fl0eb.nexwebcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Adds "webcam" to the camera's USB setting each time the camera starts. RAM only, see usbmode.sh.
 * Android wakes from a saved state here, so BOOT_COMPLETED never comes. The package manager reads the installed apps
 * about 3 seconds after power-on and announces the list once: that is the signal used. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        // The root script runs outside the app, so nothing has to stay alive here.
        Log.i("WebcamTest", "USB mode: " + Setup.usbMode(c));
    }
}

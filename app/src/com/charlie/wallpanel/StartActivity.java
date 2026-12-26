package com.charlie.wallpanel;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * Starts the service from the foreground (Android 11 only lets it use the camera and location that
 * way) and closes. Any app can open it, so it passes nothing on: settings and commands are extras of
 * the service, which is not exported.
 */
public class StartActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        startForegroundService(new Intent(this, PanelService.class));
        finish();
        overridePendingTransition(0, 0);
    }
}

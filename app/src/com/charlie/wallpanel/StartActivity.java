package com.charlie.wallpanel;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Starts the service from the foreground (Android 11 only lets it use the camera and location that way) and closes. */
public class StartActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent i = new Intent(this, PanelService.class);
        if (getIntent().getExtras() != null) i.putExtras(getIntent().getExtras());
        startForegroundService(i);
        finish();
        overridePendingTransition(0, 0);
    }
}

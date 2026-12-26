package com.charlie.wallpanel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** At boot, and after an update, opens StartActivity (allowed from the background because the app may draw overlays). */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        String what = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(what) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(what)) return;
        Intent a = new Intent(c, StartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            c.startActivity(a);
        } catch (Exception e) {
            c.startForegroundService(new Intent(c, PanelService.class));
        }
    }
}

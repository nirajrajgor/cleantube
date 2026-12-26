package com.cleantube.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Gets the result of an install from Android 12 on. It is in the manifest, so Android can
 * deliver a Cancel even when it closed CleanTube while the install prompt was open.
 */
public class InstallResult extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Updater u = Updater.alive;
        if (u != null) u.result(i);
        else Updater.resultWhileClosed(c, i);
    }
}

package com.quickchat.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Accept / Decline buttons of the connection request notification. */
public class RequestReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String eid = i.getStringExtra(RequestUi.EX_EID);
        NearbyManager nm = NearbyManager.get();
        if (eid == null || nm == null) return;
        nm.respondTo(eid, RequestUi.ACTION_ACCEPT.equals(i.getAction()));
    }
}

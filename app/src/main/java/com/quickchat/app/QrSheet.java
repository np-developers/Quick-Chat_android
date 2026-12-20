package com.quickchat.app;

import android.app.Activity;
import android.graphics.Color;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.lifecycle.Observer;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;

/** "Share using QR code" bottom sheet. While it is open, a phone that scans the code connects at once. */
public class QrSheet {
    public static void show(Activity a) {
        NearbyManager nm = NearbyManager.get();
        String payload = nm.beginQr();
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_qr, null);
        ((QrView) v.findViewById(R.id.qr)).setData(payload);

        BottomSheetDialog d = new BottomSheetDialog(a);
        d.setContentView(v);

        nm.qrIncoming.setValue(null);
        Observer<String> obs = dev -> {
            if (dev == null) return;
            nm.qrIncoming.setValue(null);
            d.dismiss();
            Toast.makeText(a, "Connected", Toast.LENGTH_SHORT).show();
        };
        nm.qrIncoming.observeForever(obs);

        d.setOnShowListener(x -> {
            FrameLayout sheet = d.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                sheet.setBackgroundColor(Color.TRANSPARENT);   // our own rounded background shows
                BottomSheetBehavior<FrameLayout> b = BottomSheetBehavior.from(sheet);
                b.setSkipCollapsed(true);
                b.setState(BottomSheetBehavior.STATE_EXPANDED);
            }
        });
        d.setOnDismissListener(x -> {
            nm.qrIncoming.removeObserver(obs);
            nm.endQr();
        });
        d.show();
    }
}

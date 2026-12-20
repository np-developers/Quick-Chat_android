package com.quickchat.app;

import android.os.Bundle;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;

/**
 * Quick Share style bottom sheet for an incoming connection request.
 * Opens over the lock screen and over other apps; closes itself once the request is answered.
 */
public class ConnectionRequestActivity extends AppCompatActivity {
    private NearbyManager nm;
    private TextView tvFrom, tvPin;
    private android.view.View sheet;
    private boolean slid = false, closing = false;

    @Override
    protected void onCreate(@Nullable Bundle b) {
        if (Prefs.dynamic(this)) DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(b);
        overridePendingTransition(0, 0);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        setContentView(R.layout.activity_request);
        nm = NearbyManager.get();
        sheet = findViewById(R.id.sheet);
        tvFrom = findViewById(R.id.tvFrom);
        tvPin = findViewById(R.id.tvPin);
        // navigation bar continues the sheet colour
        getWindow().setNavigationBarColor(MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorSurfaceContainerLow, 0));
        getWindow().setNavigationBarContrastEnforced(false);

        nm.pending.observe(this, pc -> {
            if (pc == null) {
                finish();
                return;
            }
            tvFrom.setText("From " + pc.name);
            tvPin.setText("PIN: " + pc.code);
            findViewById(R.id.btnAccept).setOnClickListener(v -> nm.respond(pc, true));
            findViewById(R.id.btnDecline).setOnClickListener(v -> nm.respond(pc, false));
        });

        // slide up from the bottom (emphasized-decelerate feel), the dark scrim fades in by itself
        sheet.setVisibility(android.view.View.INVISIBLE);
        sheet.post(() -> {
            if (slid) return;
            slid = true;
            sheet.setTranslationY(sheet.getHeight());
            sheet.setVisibility(android.view.View.VISIBLE);
            sheet.animate().translationY(0f).setDuration(140)
                    .setInterpolator(new android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f)).start();
        });
    }

    /** Slides the sheet back down before the screen closes (Accept / Decline / request cancelled). */
    @Override
    public void finish() {
        if (!slid) {
            super.finish();
            return;
        }
        if (closing) return;
        closing = true;
        sheet.animate().cancel();
        sheet.animate().translationY(sheet.getHeight()).setDuration(120)
                .setInterpolator(new android.view.animation.AccelerateInterpolator(1.4f))
                .withEndAction(() -> ConnectionRequestActivity.super.finish()).start();
        // safety net: if the animation never ends (screen off), still close
        sheet.postDelayed(() -> ConnectionRequestActivity.super.finish(), 300);
    }
}

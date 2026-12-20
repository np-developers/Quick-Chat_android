package com.quickchat.app;

import android.os.Bundle;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;

/** Applies dynamic color and system bar colours. (Connection requests: ConnectionRequestActivity.) */
public abstract class BaseActivity extends AppCompatActivity {
    private int seenUiVersion;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        if (Prefs.dynamic(this)) DynamicColors.applyToActivityIfAvailable(this);
        super.onCreate(savedInstanceState);
        seenUiVersion = Prefs.uiVersion;
        // Files-style: window, status bar and navigation bar share the tinted background (cards are plain surface on top)
        final int bg = Util.bgColor(this);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bg));
        getWindow().setStatusBarColor(bg);
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat ic = new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
        ic.setAppearanceLightStatusBars(!night);
        // gesture / button navigation area: same colour as the screen, no extra strip or divider line
        setNavBarColor(bg);
    }

    /** Paints the system navigation bar in [color] (no scrim, no divider) with matching icon contrast. */
    protected void setNavBarColor(int color) {
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        getWindow().setNavigationBarColor(color);
        getWindow().setNavigationBarDividerColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView())
                .setAppearanceLightNavigationBars(!night);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (seenUiVersion != Prefs.uiVersion) recreate();
    }

}

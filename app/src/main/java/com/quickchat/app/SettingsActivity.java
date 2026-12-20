package com.quickchat.app;

import android.animation.ValueAnimator;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.DynamicColors;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SettingsActivity extends BaseActivity {
    private static final long ANIM_MS = 220;

    private AvatarView avatar;
    private TextView tvName;
    private MaterialButton btnRemove;
    private MaterialButton[] themeBtns;
    private final float[] themeT = new float[3];   // 1 = selected, 0 = not
    private final ValueAnimator[] themeAnims = new ValueAnimator[3];
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private final androidx.activity.result.ActivityResultLauncher<PickVisualMediaRequest> picker =
            registerForActivityResult(new ActivityResultContracts.PickVisualMedia(), uri -> {
                if (uri == null) return;
                io.execute(() -> {
                    boolean ok = Util.saveProfilePhoto(getApplicationContext(), uri);
                    runOnUiThread(() -> {
                        if (isDestroyed()) return;
                        if (ok) {
                            refreshProfile();
                            NearbyManager.get().broadcastMyPhoto();
                        }
                        else Toast.makeText(this, "Couldn't use that photo", Toast.LENGTH_SHORT).show();
                    });
                });
            });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        MaterialToolbar tb = findViewById(R.id.toolbar);
        tb.setNavigationOnClickListener(v -> finish());

        // ---- profile: photo + name
        avatar = findViewById(R.id.avatar);
        tvName = findViewById(R.id.tvName);
        btnRemove = findViewById(R.id.btnRemovePhoto);
        Runnable pick = () -> picker.launch(new PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE).build());
        avatar.setOnClickListener(v -> pick.run());
        findViewById(R.id.badge).setOnClickListener(v -> pick.run());
        btnRemove.setOnClickListener(v -> {
            Prefs.photoFile(this).delete();
            Prefs.bumpPhotoVersion(this);
            refreshProfile();
            NearbyManager.get().broadcastMyPhoto();
        });
        findViewById(R.id.btnEditName).setOnClickListener(v ->
                Util.prompt(this, "Edit name", Prefs.myName(this), s -> {
                    Prefs.setMyName(this, s);
                    NearbyManager.get().restartAdvertising();
                    refreshProfile();
                }));
        refreshProfile();
        // changed in the Files app: this page follows
        Prefs.profileChanged.observe(this, n -> refreshProfile());

        // ---- cards: same soft tint as the Connect screen
        int card = Util.cardColor(this);
        ((MaterialCardView) findViewById(R.id.cardDynamic)).setCardBackgroundColor(card);
        ((MaterialCardView) findViewById(R.id.cardTheme)).setCardBackgroundColor(card);
        ((MaterialCardView) findViewById(R.id.cardNav)).setCardBackgroundColor(card);
        setupNavTiles();

        // ---- dynamic colour: let the switch finish its animation, then rebuild the screen
        MaterialSwitch sw = findViewById(R.id.swDynamic);
        boolean avail = DynamicColors.isDynamicColorAvailable();
        sw.setEnabled(avail);
        sw.setChecked(Prefs.dynamic(this) && avail);
        sw.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setDynamic(this, checked);
            sw.setEnabled(false);
            sw.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) recreate();
            }, 320);
        });
        findViewById(R.id.cardDynamic).setOnClickListener(v -> {
            if (sw.isEnabled()) sw.toggle();
        });

        // ---- theme: three buttons, the selected one is filled with the theme colour and less round
        themeBtns = new MaterialButton[]{findViewById(R.id.btnThemeSystem),
                findViewById(R.id.btnThemeDark), findViewById(R.id.btnThemeLight)};
        int sel = Prefs.theme(this);
        for (int i = 0; i < 3; i++) {
            themeT[i] = i == sel ? 1f : 0f;
            styleThemeBtn(i);
            final int idx = i;
            themeBtns[i].setOnClickListener(v -> selectTheme(idx));
        }
    }


    // ---- navigation style: two preview tiles, the chosen one gets a coloured border + tick
    private MaterialCardView[] navTiles;
    private android.view.View[] navChecks;
    private final float[] navT = new float[2];
    private final ValueAnimator[] navAnims = new ValueAnimator[2];

    private void setupNavTiles() {
        navTiles = new MaterialCardView[]{findViewById(R.id.tileClassic), findViewById(R.id.tileCapsule)};
        navChecks = new android.view.View[]{findViewById(R.id.tileClassicCheck), findViewById(R.id.tileCapsuleCheck)};
        int sel = Prefs.navStyle(this);
        for (int i = 0; i < 2; i++) {
            navT[i] = i == sel ? 1f : 0f;
            styleNavTile(i);
            final int idx = i;
            navTiles[i].setOnClickListener(v -> selectNav(idx));
        }
    }

    private void selectNav(int idx) {
        if (Prefs.navStyle(this) == idx) return;
        Prefs.setNavStyle(this, idx);      // the main screen switches to the new look when you go back to it
        for (int i = 0; i < 2; i++) animateNavTile(i, i == idx ? 1f : 0f);
    }

    private void animateNavTile(int i, float to) {
        if (navAnims[i] != null) navAnims[i].cancel();
        ValueAnimator a = ValueAnimator.ofFloat(navT[i], to);
        a.setDuration(ANIM_MS);
        a.addUpdateListener(an -> {
            navT[i] = (float) an.getAnimatedValue();
            styleNavTile(i);
        });
        navAnims[i] = a;
        a.start();
    }

    private void styleNavTile(int i) {
        float t = navT[i];
        int off = MaterialColors.getColor(navTiles[i], com.google.android.material.R.attr.colorOutlineVariant);
        int on = MaterialColors.getColor(navTiles[i], androidx.appcompat.R.attr.colorPrimary);
        navTiles[i].setStrokeColor(ColorUtils.blendARGB(off, on, t));
        navChecks[i].setAlpha(t);
        navChecks[i].setScaleX(0.6f + 0.4f * t);
        navChecks[i].setScaleY(0.6f + 0.4f * t);
    }

    private void refreshProfile() {
        tvName.setText(Prefs.myName(this));
        avatar.refresh();
        btnRemove.setVisibility(Prefs.hasPhoto(this) ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private void selectTheme(int idx) {
        if (idx == Prefs.theme(this) && themeT[idx] == 1f) return;
        for (int i = 0; i < 3; i++) animateThemeBtn(i, i == idx ? 1f : 0f);
        // apply after the button animation so it does not stutter (the switch recreates the screen)
        themeBtns[idx].postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) Prefs.setTheme(this, idx);
        }, ANIM_MS + 40);
    }

    private void animateThemeBtn(int i, float to) {
        if (themeAnims[i] != null) themeAnims[i].cancel();
        ValueAnimator a = ValueAnimator.ofFloat(themeT[i], to);
        a.setDuration(ANIM_MS);
        a.addUpdateListener(an -> {
            themeT[i] = (float) an.getAnimatedValue();
            styleThemeBtn(i);
        });
        themeAnims[i] = a;
        a.start();
    }

    /** t = 1: filled primary, small corners. t = 0: tonal, fully round. */
    private void styleThemeBtn(int i) {
        MaterialButton b = themeBtns[i];
        float t = themeT[i];
        int onBg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorSecondaryContainer);
        int onFg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnSecondaryContainer);
        int selBg = MaterialColors.getColor(b, androidx.appcompat.R.attr.colorPrimary);
        int selFg = MaterialColors.getColor(b, com.google.android.material.R.attr.colorOnPrimary);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(ColorUtils.blendARGB(onBg, selBg, t)));
        b.setTextColor(ColorUtils.blendARGB(onFg, selFg, t));
        float round = Util.dp(this, 26), small = Util.dp(this, 12);
        b.setCornerRadius(Math.round(round + (small - round) * t));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdown();
    }
}

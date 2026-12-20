package com.quickchat.app;

import android.Manifest;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.os.SystemClock;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.UseCaseGroup;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.media.ThumbnailUtils;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewOutlineProvider;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.activity.OnBackPressedCallback;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.ZoomState;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FallbackStrategy;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * In-app camera opened from the chat "+" panel. Layout: dark top bar (close | flash, grid), the viewfinder
 * (always 4:3, photo and video; finds documents and outlines them) and a dark bottom bar (shutter, camera switch,
 * PHOTO | VIDEO). The picture / video is handed back to the chat as a content Uri and waits in its tray.
 */
public class CameraActivity extends BaseActivity {
    private static final float[] PRESET = {0.5f, 1f, 2f};
    private static final String[] PRESET_LABEL = {".5", "1x", "2x"};
    public static final String EXTRA_SEND_NOW = "send_now";
    private static final int MAX_SHOTS = 20;
    // Material 3 emphasized-decelerate easing (no overshoot / bounce anywhere)
    private static final PathInterpolator EASE = new PathInterpolator(0.2f, 0f, 0f, 1f);

    private PreviewView preview;
    private ProcessCameraProvider provider;
    private Camera camera;
    private ImageCapture imageCapture;
    private VideoCapture<Recorder> videoCapture;
    private Recording recording;

    private boolean front = false, videoMode = false, busy = false, grid = false;
    private boolean scaling = false, zoomTapping = false;
    private int flashIdx = 0;                       // 0 off, 1 on
    private float zoomMin = 1f, zoomMax = 1f;
    private ValueAnimator zoomAnim, shutterTint;
    private float fillBase = 1f;                   // resting scale of the shutter dot (photo 1, video small)
    private ImageAnalysis analysis;
    private final ExecutorService analysisExec = Executors.newSingleThreadExecutor();
    private DocOutlineView docOutline;
    private float[] docCand, liveQuad;              // last seen document (0..1 corners, upright)
    private int docHits, docMiss;
    private long liveQuadTime, lastAnalysis;

    private ImageButton btnFlash, btnGrid;
    private View shutterFill, gridView, previewBox, previewHost, focusRing, screenFlash;
    private TextView tvRecTime;
    private PillSegmented zoomSeg, modeSeg;

    // shots taken so far (many photos, at most one video) - they wait in the tray until Send
    private static class Shot {
        File file;
        boolean video;
    }
    private final List<Shot> shots = new ArrayList<>();
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final Map<String, Bitmap> bitmaps = new HashMap<>();
    private View previewOverlay;
    private ImageView lastThumb;                   // round preview of the last shot, left of the shutter
    private Preview previewUse;
    private boolean discardRecording = false;
    private boolean docMode = false;                // document outline + auto crop, off by default
    private ImageButton btnDoc;
    private View btnSendFab;
    private int devDeg = 0;                         // how the phone is held: 0 upright, 90 turned right, 180, 270 turned left
    private float zoomRotCur = 0f;
    private OrientationEventListener orient;
    private TextView shotCount;
    private ViewPager2 pager;
    private boolean delivered = false;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final ActivityResultLauncher<String> camPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), ok -> {
                if (ok) startCamera();
                else {
                    Toast.makeText(this, "Camera permission is required", Toast.LENGTH_SHORT).show();
                    finish();
                }
            });

    private final ActivityResultLauncher<String> micPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), ok -> startRecording(ok));

    /** The camera is always dark, whatever the phone / app theme is. */
    @Override
    protected void attachBaseContext(Context base) {
        getDelegate().setLocalNightMode(AppCompatDelegate.MODE_NIGHT_YES);
        super.attachBaseContext(base);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (orient != null && orient.canDetectOrientation()) orient.enable();
    }

    @Override
    protected void onPause() {
        if (orient != null) orient.disable();
        super.onPause();
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // the camera screen is one flat surface (no tinted background): bars follow it
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Util.surface(this)));
        getWindow().setStatusBarColor(Util.surface(this));
        setNavBarColor(Util.surface(this));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setupUi();
        orient = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o == ORIENTATION_UNKNOWN) return;
                int snap = ((o + 45) / 90 * 90) % 360;
                if (snap != devDeg) {
                    devDeg = snap;
                    onDeviceRotated();
                }
            }
        };
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (previewOverlay.getVisibility() == View.VISIBLE) closePreview();
                else askClose();
            }
        });
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera();
        else camPermission.launch(Manifest.permission.CAMERA);
    }

    /** The screen stays upright. Only the picture / video follows how the phone is held (+ the zoom capsule). */
    private int surfaceRotation() {
        switch (devDeg) {
            case 90: return Surface.ROTATION_270;
            case 180: return Surface.ROTATION_180;
            case 270: return Surface.ROTATION_90;
            default: return Surface.ROTATION_0;
        }
    }

    private void applyRotation() {
        int r = surfaceRotation();
        if (imageCapture != null) imageCapture.setTargetRotation(r);
        if (videoCapture != null && recording == null) videoCapture.setTargetRotation(r);
        // the frame analysis stays on the screen's rotation, so the document outline matches the viewfinder
    }

    private void onDeviceRotated() {
        applyRotation();
        placeZoom(true);
    }

    /**
     * The 1x / 2x capsule sits on the side of the viewfinder that is "down" for the person and is turned so its
     * text reads upright: this shows which way the phone is turned.
     */
    private void placeZoom(boolean animate) {
        if (zoomSeg == null || previewBox.getWidth() == 0) return;
        final float W = previewBox.getWidth(), H = previewBox.getHeight();
        final float along = Util.dp(this, 36), side = Util.dp(this, 34);
        float tx = 0, ty = 0, rot = 0;
        switch (devDeg) {
            case 90: tx = W / 2f - side; rot = -90f; break;          // phone turned right: "down" is the right edge
            case 180: ty = -(H / 2f - along); rot = 180f; break;     // upside down: "down" is the top edge
            case 270: tx = -(W / 2f - side); rot = 90f; break;       // phone turned left: "down" is the left edge
            default: ty = H / 2f - along;
        }
        float delta = ((rot - zoomRotCur) % 360f + 540f) % 360f - 180f;   // shortest way round
        final float target = zoomRotCur + delta;
        zoomRotCur = target;
        zoomSeg.animate().cancel();
        if (!animate) {
            zoomSeg.setTranslationX(tx);
            zoomSeg.setTranslationY(ty);
            zoomSeg.setRotation(target);
        } else {
            zoomSeg.animate().translationX(tx).translationY(ty).rotation(target)
                    .setDuration(300).setInterpolator(EASE).start();
        }
    }

    private void updateDocButton() {
        btnDoc.setVisibility(!videoMode && !front ? View.VISIBLE : View.GONE);
    }

    /** Finds the views of the current layout and wires them; also restores what the screen was showing. */
    private void setupUi() {
        setContentView(R.layout.activity_camera);
        docOutline = findViewById(R.id.docOutline);
        preview = findViewById(R.id.preview);
        previewBox = findViewById(R.id.previewBox);
        previewHost = findViewById(R.id.previewHost);
        gridView = findViewById(R.id.gridOverlay);
        focusRing = findViewById(R.id.focusRing);
        screenFlash = findViewById(R.id.screenFlash);
        btnFlash = findViewById(R.id.camFlash);
        btnGrid = findViewById(R.id.camGrid);
        shutterFill = findViewById(R.id.camShutterFill);
        tvRecTime = findViewById(R.id.camRecTime);
        zoomSeg = findViewById(R.id.zoomSeg);
        modeSeg = findViewById(R.id.modeSeg);
        btnSendFab = findViewById(R.id.camSend);
        btnDoc = findViewById(R.id.camDoc);
        lastThumb = findViewById(R.id.camLast);
        previewOverlay = findViewById(R.id.previewOverlay);
        pager = findViewById(R.id.shotPager);
        shotCount = findViewById(R.id.shotCount);
        View shutter = findViewById(R.id.camShutter);
        View close = findViewById(R.id.camClose);
        View flip = findViewById(R.id.camFlip);

        zoomSeg.setItems(PRESET_LABEL);
        zoomSeg.select(1, false);
        zoomSeg.setListener(i -> zoomTo(i, PRESET[i]));
        modeSeg.setItems("VIDEO", "PHOTO");
        modeSeg.select(videoMode ? 0 : 1, false);
        modeSeg.setListener(i -> {
            if (!setMode(i == 0)) modeSeg.select(videoMode ? 0 : 1, true);   // refused (recording): glide back
        });

        close.setOnClickListener(v -> askClose());
        btnSendFab.setOnClickListener(v -> deliver());
        btnDoc.setOnClickListener(v -> {
            docMode = !docMode;
            setToggle(btnDoc, docMode);
            if (!docMode) {
                docOutline.setQuad(null);
                liveQuad = null;
                docCand = null;
                docHits = docMiss = 0;
            }
        });
        lastThumb.setOnClickListener(v -> openPreview(shots.size() - 1));
        findViewById(R.id.shotBack).setOnClickListener(v -> closePreview());
        findViewById(R.id.shotDelete).setOnClickListener(v -> {
            int i = pager.getCurrentItem();
            if (i >= 0 && i < shots.size()) removeShot(i);
        });
        flip.setOnClickListener(v -> {
            if (busy || recording != null) return;
            front = !front;
            flip.animate().rotationBy(180f).setDuration(420).setInterpolator(EASE).start();
            bindUseCases();
        });
        btnFlash.setOnClickListener(v -> {
            if (!front && camera != null && !camera.getCameraInfo().hasFlashUnit()) {
                Toast.makeText(this, "This camera has no flash", Toast.LENGTH_SHORT).show();
                return;
            }
            flashIdx = flashIdx == 0 ? 1 : 0;
            applyFlash();
        });
        btnGrid.setOnClickListener(v -> {
            grid = !grid;
            gridView.setVisibility(grid ? View.VISIBLE : View.GONE);
            setToggle(btnGrid, grid);
        });
        shutter.setOnClickListener(v -> onShutter());
        for (View v : new View[]{close, flip, btnFlash, btnGrid, btnDoc, lastThumb}) pressFx(v);
        shutterPressFx(shutter);
        gridView.setVisibility(grid ? View.VISIBLE : View.GONE);
        setToggle(btnGrid, grid);
        setToggle(btnDoc, docMode);
        updateDocButton();
        applyFlashIcon();
        updateShutterStyle(false);
        setupTouch();
        refreshTray(false);
        if (recording != null) {
            tvRecTime.setVisibility(View.VISIBLE);
            modeSeg.setAlpha(0f);
        }

        // the viewfinder is always 4:3 and fades back in when frames are flowing again
        previewBox.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> placeZoom(false));
        previewHost.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            if (r - l != or - ol || bt - t != ob - ot) resizeBox(false);
        });
        preview.getPreviewStreamState().observe(this, st -> {
            if (st == PreviewView.StreamState.STREAMING) previewBox.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(320).setInterpolator(EASE).start();
        });
    }

    /** Material press: shrinks a little while held and returns with the same easing - no overshoot. */
    private void pressFx(View v) {
        v.setOnTouchListener((x, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x.animate().scaleX(0.92f).scaleY(0.92f).setDuration(100).setInterpolator(EASE).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    x.animate().scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(EASE).start();
                    break;
            }
            return false;
        });
    }

    /** Shutter: the filled circle is pressed in a little and comes straight back (no bounce). */
    private void shutterPressFx(View shutter) {
        shutter.setOnTouchListener((x, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    shutterFill.animate().scaleX(fillBase * 0.86f).scaleY(fillBase * 0.86f)
                            .setDuration(80).setInterpolator(EASE).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    shutterFill.animate().scaleX(fillBase).scaleY(fillBase)
                            .setDuration(180).setInterpolator(EASE).start();
                    break;
            }
            return false;
        });
    }

    // ---------------------------------------------------------------- camera setup

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> f = ProcessCameraProvider.getInstance(this);
        f.addListener(() -> {
            try {
                provider = f.get();
                bindUseCases();
            } catch (Exception e) {
                Toast.makeText(this, "Camera not available", Toast.LENGTH_SHORT).show();
                finish();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    /** Photo and video are both 4:3. Photo mode (back camera) also analyses frames to find a document. */
    private void bindUseCases() {
        if (provider == null) return;
        provider.unbindAll();
        docOutline.setQuad(null);
        docCand = null;
        liveQuad = null;
        docHits = docMiss = 0;
        Preview pv = new Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3).build();
        previewUse = pv;
        pv.setSurfaceProvider(preview.getSurfaceProvider());
        CameraSelector sel = front ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
        try {
            if (videoMode) {
                Recorder rec = new Recorder.Builder().setAspectRatio(AspectRatio.RATIO_4_3)
                        .setQualitySelector(QualitySelector.from(Quality.FHD,
                                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))).build();
                videoCapture = VideoCapture.withOutput(rec);
                imageCapture = null;
                analysis = null;
                camera = provider.bindToLifecycle(this, sel, pv, videoCapture);
            } else {
                // fastest shutter: minimise latency. Flash is done with the torch (see takePhoto / updateTorch)
                imageCapture = new ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setTargetAspectRatio(AspectRatio.RATIO_4_3)
                        .setJpegQuality(92)
                        .setFlashMode(ImageCapture.FLASH_MODE_OFF).build();
                videoCapture = null;
                camera = null;
                if (!front) {
                    try {
                        analysis = new ImageAnalysis.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
                        analysis.setAnalyzer(analysisExec, this::analyze);
                        camera = provider.bindToLifecycle(this, sel, pv, imageCapture, analysis);
                    } catch (Exception e) {
                        analysis = null;
                        provider.unbindAll();
                    }
                }
                if (camera == null) {
                    analysis = null;
                    camera = provider.bindToLifecycle(this, sel, pv, imageCapture);
                }
            }
        } catch (Exception e) {
            Toast.makeText(this, "Could not start the camera", Toast.LENGTH_SHORT).show();
            return;
        }
        applyRotation();
        updateDocButton();
        applyFlash();
        camera.getCameraInfo().getZoomState().observe(this, this::onZoomState);
        resizeBox(true);
    }

    // ---------------------------------------------------------------- viewfinder shape

    /** The viewfinder is always 4:3 (3:4 upright, 4:3 when the phone is horizontal), centred; never flatter. */
    private void resizeBox(boolean unused) {
        final int w = previewHost.getWidth(), h = previewHost.getHeight();
        if (w == 0 || h == 0) return;
        int bw, bh;
        if (w <= h) {                                   // phone upright: 3 wide, 4 tall
            bw = w;
            bh = Math.round(w * 4f / 3f);
            if (bh > h) {
                bh = h;
                bw = Math.round(h * 3f / 4f);
            }
        } else {                                        // phone horizontal: 4 wide, 3 tall
            bh = h;
            bw = Math.round(h * 4f / 3f);
            if (bw > w) {
                bw = w;
                bh = Math.round(w * 3f / 4f);
            }
        }
        final ViewGroup.LayoutParams lp = previewBox.getLayoutParams();
        if (lp.width != bw || lp.height != bh) {
            lp.width = bw;
            lp.height = bh;
            previewBox.setLayoutParams(lp);
        }
    }

    // ---------------------------------------------------------------- document detection

    private boolean docWanted() {
        return docMode && !videoMode && !front && recording == null && !busy && previewOverlay.getVisibility() != View.VISIBLE;
    }

    /** Runs on the analysis thread for ~6 frames a second. */
    private void analyze(ImageProxy img) {
        try {
            long now = SystemClock.uptimeMillis();
            if (now - lastAnalysis < 160 || !docWanted()) return;
            lastAnalysis = now;
            ImageProxy.PlaneProxy pl = img.getPlanes()[0];
            ByteBuffer bb = pl.getBuffer();
            int rs = pl.getRowStride(), ps = pl.getPixelStride(), w = img.getWidth(), h = img.getHeight();
            int gw = w / 4, gh = h / 4;
            byte[] g = new byte[gw * gh];
            for (int y = 0; y < gh; y++) {
                for (int x = 0; x < gw; x++) {
                    int sum = 0;
                    for (int dy = 1; dy <= 2; dy++)
                        for (int dx = 1; dx <= 2; dx++)
                            sum += bb.get((y * 4 + dy) * rs + (x * 4 + dx) * ps) & 0xFF;
                    g[y * gw + x] = (byte) (sum >> 2);
                }
            }
            float[] q = DocScanner.detect(g, gw, gh);
            final float[] up = q == null ? null : DocScanner.toUpright(q, gw, gh,
                    img.getImageInfo().getRotationDegrees());
            handler.post(() -> onDocFrame(up));
        } catch (Throwable ignored) {
        } finally {
            img.close();
        }
    }

    /** A document must be seen in two frames in a row before the outline shows; it hides after a few misses. */
    private void onDocFrame(float[] up) {
        if (isDestroyed()) return;
        if (!docWanted()) {
            docOutline.setQuad(null);
            return;
        }
        if (up != null) {
            docHits = (docCand != null && DocScanner.close(docCand, up, 0.07f)) ? docHits + 1 : 1;
            docCand = up;
            docMiss = 0;
            if (docHits >= 2) {
                liveQuad = up;
                liveQuadTime = SystemClock.uptimeMillis();
                docOutline.setQuad(up);
            }
        } else {
            docHits = 0;
            if (++docMiss >= 3) {
                docOutline.setQuad(null);
                liveQuad = null;
            }
        }
    }

    /**
     * Straightens the photo on disk: finds the document again in the full picture (live outline as fallback),
     * cuts it out and un-skews / rotates it flat. Returns quietly if nothing is found.
     */
    private void cropDocument(File f, float[] fallback) {
        Bitmap src = null, out = null;
        try {
            BitmapFactory.Options bo = new BitmapFactory.Options();
            bo.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
            bo.inJustDecodeBounds = false;
            bo.inSampleSize = Math.max(bo.outWidth, bo.outHeight) > 4200 ? 2 : 1;
            src = BitmapFactory.decodeFile(f.getAbsolutePath(), bo);
            if (src == null) return;
            int deg = 0;
            int o = new android.media.ExifInterface(f.getAbsolutePath()).getAttributeInt(
                    android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL);
            if (o == android.media.ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
            else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
            else if (o == android.media.ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
            if (deg != 0) {
                Matrix rm = new Matrix();
                rm.postRotate(deg);
                Bitmap r = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), rm, true);
                src.recycle();
                src = r;
            }
            int sw = 240, sh = Math.max(16, Math.round(240f * src.getHeight() / src.getWidth()));
            Bitmap small = Bitmap.createScaledBitmap(src, sw, sh, true);
            int[] px = new int[sw * sh];
            small.getPixels(px, 0, sw, 0, 0, sw, sh);
            small.recycle();
            byte[] g = new byte[sw * sh];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                g[i] = (byte) (((c >> 16 & 0xFF) * 77 + (c >> 8 & 0xFF) * 151 + (c & 0xFF) * 28) >> 8);
            }
            float[] q = DocScanner.detect(g, sw, sh);
            float[] n = q != null ? DocScanner.normalize(q, sw, sh) : fallback;
            if (n == null) return;
            float bw = src.getWidth(), bh = src.getHeight();
            float[] s = new float[8];
            for (int i = 0; i < 4; i++) {
                s[i * 2] = n[i * 2] * bw;
                s[i * 2 + 1] = n[i * 2 + 1] * bh;
            }
            float top = len(s, 0, 1), bot = len(s, 3, 2), left = len(s, 0, 3), right = len(s, 1, 2);
            float ow = Math.max(top, bot), oh = Math.max(left, right);
            float k = Math.min(1f, 3600f / Math.max(ow, oh));
            int iw = Math.round(ow * k), ih = Math.round(oh * k);
            if (iw < 200 || ih < 200) return;
            out = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888);
            Matrix m = new Matrix();
            m.setPolyToPoly(s, 0, new float[]{0, 0, iw, 0, iw, ih, 0, ih}, 0, 4);
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
            new Canvas(out).drawBitmap(src, m, p);
            try (FileOutputStream fo = new FileOutputStream(f)) {
                out.compress(Bitmap.CompressFormat.JPEG, 92, fo);
            }
        } catch (Throwable ignored) {
        } finally {
            if (src != null) src.recycle();
            if (out != null) out.recycle();
        }
    }

    private static float len(float[] p, int i, int j) {
        float dx = p[i * 2] - p[j * 2], dy = p[i * 2 + 1] - p[j * 2 + 1];
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    // ---------------------------------------------------------------- zoom

    private void onZoomState(ZoomState zs) {
        if (zs == null) return;
        zoomMin = zs.getMinZoomRatio();
        zoomMax = zs.getMaxZoomRatio();
        zoomSeg.setVisibility(front ? View.GONE : View.VISIBLE);
        zoomSeg.setItemVisible(0, zoomMin < 0.95f);
        zoomSeg.setItemVisible(2, zoomMax >= 2f);
        if (zoomTapping) return;                    // the drop is already gliding to its pill
        float r = zs.getZoomRatio();
        int idx = 1;
        float bd = Float.MAX_VALUE;
        for (int i = 0; i < PRESET.length; i++) {
            if (i == 0 && zoomMin >= 0.95f) continue;
            if (i == 2 && zoomMax < 2f) continue;
            float d = Math.abs(r - PRESET[i]);
            if (d < bd) {
                bd = d;
                idx = i;
            }
        }
        for (int i = 0; i < PRESET.length; i++) zoomSeg.setText(i, PRESET_LABEL[i]);
        if (bd >= 0.05f) zoomSeg.setText(idx, String.format(Locale.US, "%.1fx", r));   // free (pinch) zoom
        zoomSeg.select(idx, false);
    }

    /** Pill tapped: the glass drop glides and the zoom itself ramps smoothly to the same value. */
    private void zoomTo(int idx, float ratio) {
        if (camera == null) return;
        ZoomState zs = camera.getCameraInfo().getZoomState().getValue();
        if (zs == null) return;
        final float from = zs.getZoomRatio();
        final float to = Math.max(zoomMin, Math.min(zoomMax, ratio));
        for (int i = 0; i < PRESET.length; i++) zoomSeg.setText(i, PRESET_LABEL[i]);
        zoomSeg.select(idx, true);
        if (zoomAnim != null) zoomAnim.cancel();
        zoomTapping = true;
        zoomAnim = ValueAnimator.ofFloat(from, to);
        zoomAnim.setDuration(420);
        zoomAnim.setInterpolator(EASE);
        zoomAnim.addUpdateListener(a -> {
            if (camera != null) camera.getCameraControl().setZoomRatio((float) a.getAnimatedValue());
        });
        zoomAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                zoomTapping = false;
            }
        });
        zoomAnim.start();
    }

    /** Tap = focus, pinch = zoom, swipe sideways = PHOTO / VIDEO. */
    private void setupTouch() {
        final ScaleGestureDetector sd = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector d) {
                        scaling = true;
                        if (zoomAnim != null) zoomAnim.cancel();
                        zoomTapping = false;
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector d) {
                        if (camera == null) return true;
                        ZoomState zs = camera.getCameraInfo().getZoomState().getValue();
                        if (zs != null) camera.getCameraControl().setZoomRatio(
                                Math.max(zoomMin, Math.min(zoomMax, zs.getZoomRatio() * d.getScaleFactor())));
                        return true;
                    }
                });
        final float[] down = new float[2];
        preview.setOnTouchListener((v, ev) -> {
            sd.onTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    down[0] = ev.getX();
                    down[1] = ev.getY();
                    scaling = false;
                    break;
                case MotionEvent.ACTION_UP:
                    if (scaling || camera == null) break;
                    float dx = ev.getX() - down[0], dy = ev.getY() - down[1];
                    if (Math.abs(dx) > Util.dp(this, 70) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                        if (setMode(dx > 0)) modeSeg.select(videoMode ? 0 : 1, true);   // finger right -> VIDEO (left), left -> PHOTO
                    } else if (Math.abs(dx) < Util.dp(this, 12) && Math.abs(dy) < Util.dp(this, 12)
                            && ev.getEventTime() - ev.getDownTime() < 350) {
                        focusAt(ev.getX(), ev.getY());
                    }
                    break;
            }
            return true;
        });
    }

    private void focusAt(float x, float y) {
        MeteringPoint mp = preview.getMeteringPointFactory().createPoint(x, y);
        camera.getCameraControl().startFocusAndMetering(new FocusMeteringAction.Builder(mp)
                .setAutoCancelDuration(3, TimeUnit.SECONDS).build());
        preview.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) focusRing.getLayoutParams();
        int s = lp.width;
        lp.leftMargin = Math.round(x - s / 2f);
        lp.topMargin = Math.round(y - s / 2f);
        focusRing.setLayoutParams(lp);
        focusRing.animate().cancel();
        focusRing.setVisibility(View.VISIBLE);
        focusRing.setAlpha(1f);
        focusRing.setScaleX(1.5f);
        focusRing.setScaleY(1.5f);
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(280).setInterpolator(EASE)
                .withEndAction(() -> focusRing.animate().alpha(0f).setStartDelay(700).setDuration(250)
                        .withEndAction(() -> focusRing.setVisibility(View.GONE)).start()).start();
    }

    // ---------------------------------------------------------------- flash / mode

    /**
     * Flash is ON or OFF. ON (back camera) = the light stays on for photo and video. The front camera has no
     * lamp, so the screen lights up for the photo instead.
     */
    private void applyFlash() {
        applyFlashIcon();
        if (camera == null) return;
        if (imageCapture != null) imageCapture.setFlashMode(ImageCapture.FLASH_MODE_OFF);   // torch does the job
        updateTorch();
    }

    private void updateTorch() {
        if (camera == null) return;
        boolean unit = camera.getCameraInfo().hasFlashUnit();
        camera.getCameraControl().enableTorch(unit && !front && flashIdx == 1);
    }

    private void applyFlashIcon() {
        btnFlash.setImageResource(flashIdx == 0 ? R.drawable.ic_cam_flash_off : R.drawable.ic_cam_flash_on);
        setToggle(btnFlash, flashIdx != 0);
    }

    /** @return false when the switch is not possible right now (recording / busy) */
    private boolean setMode(boolean video) {
        if (recording != null || busy) return false;
        if (video == videoMode) return true;
        videoMode = video;
        updateShutterStyle(true);
        // viewfinder dims a little while the other mode starts, then fades back (stream observer)
        previewBox.animate().alpha(0.25f).scaleX(0.97f).scaleY(0.97f).setDuration(140).setInterpolator(EASE).start();
        handler.postDelayed(() -> previewBox.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(EASE).start(), 1200);
        bindUseCases();
        return true;
    }

    /**
     * Shutter look: white all over. Photo = ring + big filled circle. Video = the same ring with a small filled
     * circle inside; while recording the little circle turns red.
     */
    private void updateShutterStyle(boolean animate) {
        final boolean rec = recording != null;
        final float toScale = rec ? 0.42f : videoMode ? 0.6f : 1f;
        final int to = rec ? 0xFFFF3B30 : Color.WHITE;
        fillBase = toScale;
        if (shutterTint != null) shutterTint.cancel();
        if (!animate) {
            shutterFill.setScaleX(toScale);
            shutterFill.setScaleY(toScale);
            shutterFill.setBackgroundTintList(ColorStateList.valueOf(to));
            return;
        }
        shutterFill.animate().scaleX(toScale).scaleY(toScale).setDuration(250).setInterpolator(EASE).start();
        ColorStateList cur = shutterFill.getBackgroundTintList();
        int from = cur == null ? Color.WHITE : cur.getDefaultColor();
        shutterTint = ValueAnimator.ofObject(new ArgbEvaluator(), from, to);
        shutterTint.setDuration(250);
        shutterTint.addUpdateListener(a -> shutterFill.setBackgroundTintList(
                ColorStateList.valueOf((int) a.getAnimatedValue())));
        shutterTint.start();
    }

    // ---------------------------------------------------------------- shutter

    private void onShutter() {
        if (recording != null) {                       // stop the running video
            recording.stop();
            return;
        }
        if (busy || camera == null) return;
        if (videoMode) {
            if (hasVideo()) {
                Toast.makeText(this, "Only one video at a time - remove the video first", Toast.LENGTH_SHORT).show();
                return;
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) startRecording(true);
            else micPermission.launch(Manifest.permission.RECORD_AUDIO);
        } else {
            if (photoCount() >= MAX_SHOTS) {
                Toast.makeText(this, "Up to " + MAX_SHOTS + " photos at a time", Toast.LENGTH_SHORT).show();
                return;
            }
            takePhoto();
        }
    }

    private File newFile(String prefix, String ext) {
        File dir = new File(getCacheDir(), "camera");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return new File(dir, prefix + "_" + ts + "." + ext);
    }

    private void takePhoto() {
        if (imageCapture == null) return;
        busy = true;
        docOutline.setQuad(null);
        if (front && flashIdx == 1) {                      // screen flash for the front camera
            WindowManager.LayoutParams wp = getWindow().getAttributes();
            wp.screenBrightness = 1f;
            getWindow().setAttributes(wp);
            screenFlash.setAlpha(0f);
            screenFlash.setVisibility(View.VISIBLE);
            screenFlash.animate().alpha(1f).setDuration(120).setInterpolator(EASE).start();
            handler.postDelayed(this::shoot, 300);
        } else {
            shoot();
        }
    }

    private void shoot() {
        if (imageCapture == null) {
            endScreenFlash();
            busy = false;
            return;
        }
        final File f = newFile("IMG", "jpg");
        final float[] quad = devDeg == 0 && liveQuad != null && SystemClock.uptimeMillis() - liveQuadTime < 1500
                ? liveQuad : null;       // (outline is in screen coordinates: only valid when the phone is upright)
        final boolean docShot = docMode && !front && analysis != null;
        ImageCapture.Metadata md = new ImageCapture.Metadata();
        md.setReversedHorizontal(front);               // selfies are saved the way they were seen
        ImageCapture.OutputFileOptions o = new ImageCapture.OutputFileOptions.Builder(f).setMetadata(md).build();
        imageCapture.takePicture(o, ContextCompat.getMainExecutor(this), new ImageCapture.OnImageSavedCallback() {
            @Override
            public void onImageSaved(ImageCapture.OutputFileResults r) {
                endScreenFlash();
                updateTorch();                         // AUTO: the one-shot light goes off again
                previewBox.animate().cancel();
                previewBox.setAlpha(0.6f);                     // quick "shutter" blink
                previewBox.animate().alpha(1f).setDuration(150).setInterpolator(EASE).start();
                if (!docShot) {
                    busy = false;
                    addShot(f, false);
                    return;
                }
                // document: crop + straighten in the background, the shot appears when it is done
                io.execute(() -> {
                    cropDocument(f, quad);
                    handler.post(() -> {
                        if (isDestroyed()) return;
                        busy = false;
                        addShot(f, false);
                    });
                });
            }

            @Override
            public void onError(ImageCaptureException e) {
                busy = false;
                endScreenFlash();
                updateTorch();
                Toast.makeText(CameraActivity.this, "Could not take the photo", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void endScreenFlash() {
        screenFlash.setVisibility(View.GONE);
        WindowManager.LayoutParams wp = getWindow().getAttributes();
        wp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(wp);
    }

    private void startRecording(boolean withAudio) {
        if (videoCapture == null || recording != null) return;
        discardRecording = false;
        videoCapture.setTargetRotation(surfaceRotation());
        final File f = newFile("VID", "mp4");
        PendingRecording pr = videoCapture.getOutput().prepareRecording(this, new FileOutputOptions.Builder(f).build());
        if (withAudio && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) pr = pr.withAudioEnabled();
        tvRecTime.setText("00:00");
        tvRecTime.setVisibility(View.VISIBLE);       // sits in the middle of the top bar, between the buttons
        modeSeg.animate().alpha(0f).setDuration(160).setInterpolator(EASE).start();
        recording = pr.start(ContextCompat.getMainExecutor(this), ev -> {
            if (ev instanceof VideoRecordEvent.Status) {
                long s = TimeUnit.NANOSECONDS.toSeconds(ev.getRecordingStats().getRecordedDurationNanos());
                tvRecTime.setText(String.format(Locale.US, "%02d:%02d", s / 60, s % 60));
            } else if (ev instanceof VideoRecordEvent.Finalize) {
                VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) ev;
                recording = null;
                if (discardRecording || isDestroyed()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    return;
                }
                tvRecTime.setVisibility(View.GONE);
                updateShutterStyle(true);
                modeSeg.animate().alpha(1f).setDuration(160).setInterpolator(EASE).start();
                if (!fin.hasError() || (f.exists() && f.length() > 0
                        && fin.getError() == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED)) {
                    addShot(f, true);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    Toast.makeText(this, "Could not record the video", Toast.LENGTH_SHORT).show();
                }
            }
        });
        updateShutterStyle(true);                      // little dot turns red while recording
    }

    // ---------------------------------------------------------------- shots tray, preview, result

    private int attr(int a) {
        return MaterialColors.getColor(this, a, Color.GRAY);
    }

    /** Round tonal button <-> filled primary button (flash on, grid on). */
    private void setToggle(ImageButton b, boolean on) {
        b.setBackgroundResource(on ? R.drawable.bg_cam_primary : R.drawable.bg_cam_tonal);
        b.setColorFilter(attr(on ? com.google.android.material.R.attr.colorOnPrimary
                : com.google.android.material.R.attr.colorOnSecondaryContainer));
    }

    private boolean hasVideo() {
        for (Shot s : shots) if (s.video) return true;
        return false;
    }

    private int photoCount() {
        int n = 0;
        for (Shot s : shots) if (!s.video) n++;
        return n;
    }

    private void addShot(File f, boolean video) {
        Shot s = new Shot();
        s.file = f;
        s.video = video;
        shots.add(s);
        refreshTray(true);
    }

    private void removeShot(int i) {
        Shot s = shots.remove(i);
        //noinspection ResultOfMethodCallIgnored
        s.file.delete();
        refreshTray(false);
        if (previewOverlay.getVisibility() == View.VISIBLE) {
            if (shots.isEmpty()) closePreview();
            else {
                pager.getAdapter().notifyDataSetChanged();
                updateShotCount();
            }
        }
    }

    private void loadBitmap(final Shot s, final int px, final Consumer<Bitmap> cb) {
        final String key = s.file.getAbsolutePath() + "@" + px;
        Bitmap c = bitmaps.get(key);
        if (c != null) {
            cb.accept(c);
            return;
        }
        io.execute(() -> {
            Bitmap bm = null;
            try {
                Size sz = new Size(px, px);
                bm = s.video ? ThumbnailUtils.createVideoThumbnail(s.file, sz, null)
                        : ThumbnailUtils.createImageThumbnail(s.file, sz, null);
            } catch (Exception ignored) {
            }
            final Bitmap r = bm;
            handler.post(() -> {
                if (isDestroyed()) return;
                if (r != null) bitmaps.put(key, r);
                cb.accept(r);
            });
        });
    }

    /** Round preview of the last shot (tap = look at / remove shots, no x) and the round Send button in the corner. */
    private void refreshTray(boolean added) {
        boolean has = !shots.isEmpty();
        if (has && btnSendFab.getVisibility() != View.VISIBLE) {
            btnSendFab.setScaleX(0.8f);
            btnSendFab.setScaleY(0.8f);
            btnSendFab.setAlpha(0f);
            btnSendFab.setVisibility(View.VISIBLE);
            btnSendFab.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(220).setInterpolator(EASE).start();
        } else if (!has) {
            btnSendFab.setVisibility(View.GONE);
        }
        btnSendFab.setContentDescription(shots.size() > 1 ? "Send " + shots.size() : "Send");
        if (!has) {
            lastThumb.setVisibility(View.INVISIBLE);
            lastThumb.setImageDrawable(null);
            return;
        }
        final Shot s = shots.get(shots.size() - 1);
        lastThumb.setContentDescription("Last " + (s.video ? "video" : "photo"));
        lastThumb.setImageDrawable(null);
        loadBitmap(s, 256, bm -> {
            if (bm != null && !shots.isEmpty() && shots.get(shots.size() - 1) == s) lastThumb.setImageBitmap(bm);
        });
        boolean wasHidden = lastThumb.getVisibility() != View.VISIBLE;
        lastThumb.setVisibility(View.VISIBLE);
        if (added || wasHidden) {
            lastThumb.setScaleX(0.8f);
            lastThumb.setScaleY(0.8f);
            lastThumb.setAlpha(0f);
            lastThumb.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(250).setInterpolator(EASE).start();
        }
    }

    private void openPreview(int idx) {
        if (idx < 0 || idx >= shots.size()) return;
        pager.setAdapter(new ShotAdapter());
        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                updateShotCount();
            }
        });
        pager.setCurrentItem(idx, false);
        updateShotCount();
        previewOverlay.setAlpha(0f);
        previewOverlay.setVisibility(View.VISIBLE);
        previewOverlay.animate().alpha(1f).setDuration(200).start();
    }

    private void closePreview() {
        previewOverlay.animate().alpha(0f).setDuration(160).withEndAction(() -> {
            previewOverlay.setVisibility(View.GONE);
            pager.setAdapter(null);
        }).start();
    }

    private void updateShotCount() {
        shotCount.setText((pager.getCurrentItem() + 1) + " / " + shots.size());
    }

    /** One page of the full-screen preview: the picture, or the video with a play button. */
    private class ShotAdapter extends RecyclerView.Adapter<ShotAdapter.VH> {
        class VH extends RecyclerView.ViewHolder {
            final ImageView img, play;
            final VideoView vv;

            VH(FrameLayout root, ImageView img, VideoView vv, ImageView play) {
                super(root);
                this.img = img;
                this.vv = vv;
                this.play = play;
            }
        }

        @Override
        public VH onCreateViewHolder(ViewGroup p, int t) {
            FrameLayout root = new FrameLayout(CameraActivity.this);
            root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            ImageView img = new ImageView(CameraActivity.this);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            root.addView(img, new FrameLayout.LayoutParams(-1, -1));
            VideoView vv = new VideoView(CameraActivity.this);
            vv.setVisibility(View.GONE);
            root.addView(vv, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            ImageView play = new ImageView(CameraActivity.this);
            play.setImageResource(R.drawable.ic_play);
            play.setBackgroundResource(R.drawable.bg_cam_primary);
            play.setPadding(Util.dp(CameraActivity.this, 18), Util.dp(CameraActivity.this, 18),
                    Util.dp(CameraActivity.this, 18), Util.dp(CameraActivity.this, 18));
            play.setColorFilter(attr(com.google.android.material.R.attr.colorOnPrimary));
            root.addView(play, new FrameLayout.LayoutParams(Util.dp(CameraActivity.this, 72),
                    Util.dp(CameraActivity.this, 72), Gravity.CENTER));
            return new VH(root, img, vv, play);
        }

        @Override
        public void onBindViewHolder(VH h, int pos) {
            final Shot s = shots.get(pos);
            h.vv.stopPlayback();
            h.vv.setVisibility(View.GONE);
            h.img.setVisibility(View.VISIBLE);
            h.img.setImageDrawable(null);
            loadBitmap(s, 1600, bm -> {
                if (bm != null && h.getBindingAdapterPosition() == pos) h.img.setImageBitmap(bm);
            });
            h.play.setVisibility(s.video ? View.VISIBLE : View.GONE);
            if (s.video) {
                h.play.setOnClickListener(v -> {
                    h.play.setVisibility(View.GONE);
                    h.img.setVisibility(View.INVISIBLE);
                    h.vv.setVisibility(View.VISIBLE);
                    h.vv.setVideoURI(Uri.fromFile(s.file));
                    h.vv.setOnPreparedListener(mp -> h.vv.start());
                    h.vv.setOnCompletionListener(mp -> {
                        h.vv.setVisibility(View.GONE);
                        h.img.setVisibility(View.VISIBLE);
                        h.play.setVisibility(View.VISIBLE);
                    });
                });
                h.vv.setOnClickListener(v -> {
                    if (h.vv.isPlaying()) h.vv.pause();
                    else h.vv.start();
                });
            }
        }

        @Override
        public void onViewRecycled(VH h) {
            h.vv.stopPlayback();
        }

        @Override
        public int getItemCount() {
            return shots.size();
        }
    }

    /** Close / back with shots waiting: ask before throwing them away. */
    private void askClose() {
        if (recording != null) {                       // leaving while filming: stop and throw this video away
            discardRecording = true;
            recording.stop();
        }
        if (shots.isEmpty()) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("Discard " + (shots.size() == 1 ? "this " + (shots.get(0).video ? "video" : "photo")
                        : "these " + shots.size() + " shots") + "?")
                .setMessage("Nothing has been sent yet.")
                .setPositiveButton("Discard", (d, w) -> finish())
                .setNegativeButton("Keep", null)
                .show();
    }

    /** Send: everything in the tray goes back to the chat and is sent from there. */
    private void deliver() {
        if (shots.isEmpty() || recording != null) return;
        ClipData cd = null;
        for (Shot s : shots) {
            Uri u = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", s.file);
            if (cd == null) cd = ClipData.newRawUri("camera", u);
            else cd.addItem(new ClipData.Item(u));
        }
        Intent r = new Intent();
        r.setClipData(cd);
        r.putExtra(EXTRA_SEND_NOW, true);
        r.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        delivered = true;
        setResult(RESULT_OK, r);
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (recording != null) {
            recording.stop();
            recording = null;
        }
        io.shutdownNow();
        analysisExec.shutdownNow();
        if (!delivered) for (Shot s : shots) //noinspection ResultOfMethodCallIgnored
            s.file.delete();
        super.onDestroy();
    }
}

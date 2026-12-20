package com.quickchat.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import com.quickchat.app.data.AppDb;
import com.quickchat.app.data.MessageEntity;

import java.util.ArrayList;
import java.util.List;

/**
 * In-app viewer: images (pinch zoom), videos and audio (Media3 player). Nothing leaves the app.
 * When opened from a chat ({@link #EX_DEV}) all pictures + videos of that chat are in one gallery:
 * swipe left / right to move through them, like a phone gallery.
 */
public class ViewerActivity extends BaseActivity {
    public static final String EX_URI = "uri", EX_NAME = "name", EX_KIND = "kind", EX_DEV = "dev";
    public static final int IMAGE = 0, VIDEO = 1, AUDIO = 2;

    private ExoPlayer player;
    private TextView tvNA, tvTitle, tvCount;
    private boolean destroyed = false;
    private View topBar;
    private boolean barShown = true;

    // ---- gallery
    private static final class Item {
        final String uri, name;
        final boolean video;

        Item(String uri, String name, boolean video) {
            this.uri = uri;
            this.name = name == null ? "" : name;
            this.video = video;
        }
    }

    private final List<Item> items = new ArrayList<>();
    private ViewPager2 pager;
    private PageAdapter pageAdapter;
    private int current = -1;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);
        getWindow().setStatusBarColor(Color.BLACK);
        new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView())
                .setAppearanceLightStatusBars(false);

        final String uri = getIntent().getStringExtra(EX_URI);
        final String name = getIntent().getStringExtra(EX_NAME);
        final int kind = getIntent().getIntExtra(EX_KIND, IMAGE);
        final String dev = getIntent().getStringExtra(EX_DEV);
        if (uri == null) {
            finish();
            return;
        }
        tvNA = findViewById(R.id.tvNA);
        tvTitle = findViewById(R.id.tvTitle);
        tvCount = findViewById(R.id.tvCount);
        topBar = findViewById(R.id.topBar);
        tvTitle.setText(name);
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());

        if (kind != AUDIO && dev != null) {
            startGallery(uri, name, kind == VIDEO, dev);
            return;
        }

        if (kind == IMAGE) {
            ZoomImageView zoom = findViewById(R.id.zoom);
            zoom.setVisibility(View.VISIBLE);
            zoom.setOnTapListener(this::toggleBar);
            AppDb.COPY.execute(() -> {
                Bitmap b = null;
                try {
                    b = Thumbs.decodeMax(getApplicationContext(), Uri.parse(uri), 2048);
                } catch (Throwable ignored) {
                }
                final Bitmap bmp = b;
                runOnUiThread(() -> {
                    if (destroyed) return;
                    if (bmp == null) showNotAvailable("Image not available");
                    else zoom.setImageBitmap(bmp);
                });
            });
            return;
        }

        PlayerView pv = findViewById(R.id.player);
        pv.setVisibility(View.VISIBLE);
        if (kind == AUDIO) {
            findViewById(R.id.audioArt).setVisibility(View.VISIBLE);
            ((TextView) findViewById(R.id.tvAudioName)).setText(name);
            // audio has no picture: keep the controls on screen all the time
            pv.setControllerShowTimeoutMs(0);
            pv.setControllerHideOnTouch(false);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            // tap on the video: its controls and the top bar come and go together
            pv.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) vis -> setBar(vis == View.VISIBLE));
        }
        player = new ExoPlayer.Builder(this).build();
        pv.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                showNotAvailable(kind == AUDIO ? "Audio not available" : "Video not available");
            }
        });
        player.setMediaItem(MediaItem.fromUri(Uri.parse(uri)));
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private void toggleBar() {
        setBar(!barShown);
    }

    /** Top bar (back arrow + title) fades in / out, like a gallery: tap once to hide, tap again to show. */
    private void setBar(boolean show) {
        if (topBar == null || show == barShown) return;
        barShown = show;
        topBar.animate().cancel();
        if (show) {
            topBar.setVisibility(View.VISIBLE);
            topBar.animate().alpha(1f).translationY(0f).setDuration(180).start();
        } else {
            topBar.animate().alpha(0f).translationY(-topBar.getHeight() / 3f).setDuration(180)
                    .withEndAction(() -> {
                        if (!barShown) topBar.setVisibility(View.GONE);
                    }).start();
        }
    }

    private void showNotAvailable(String msg) {
        tvNA.setText(msg);
        tvNA.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------------ gallery

    private void startGallery(final String firstUri, final String firstName, final boolean firstVideo, final String dev) {
        pager = findViewById(R.id.pager);
        pager.setVisibility(View.VISIBLE);
        final Context app = getApplicationContext();
        AppDb.COPY.execute(() -> {
            List<Item> list = new ArrayList<>();
            try {
                for (MessageEntity m : AppDb.get(app).messages().doneFilesFor(dev)) {
                    String cat = Storage.category(m.mime, m.fileName, false);
                    boolean img = "Images".equals(cat), vid = "Videos".equals(cat);
                    if (!img && !vid) continue;
                    // a file that was deleted from the phone is not part of the gallery
                    if (!m.uri.equals(firstUri) && !Thumbs.available(app, m.uri)) continue;
                    list.add(new Item(m.uri, m.fileName, vid));
                }
            } catch (Throwable ignored) {
            }
            int start = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).uri.equals(firstUri)) {
                    start = i;
                    break;
                }
            }
            if (start < 0) {              // not found (should not happen): show just the tapped one
                list.clear();
                list.add(new Item(firstUri, firstName, firstVideo));
                start = 0;
            }
            final int at = start;
            runOnUiThread(() -> {
                if (destroyed) return;
                items.clear();
                items.addAll(list);
                setupPager(at);
            });
        });
    }

    private void setupPager(int start) {
        player = new ExoPlayer.Builder(this).build();
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                showNotAvailable("Video not available");
            }
        });
        pageAdapter = new PageAdapter();
        pager.setAdapter(pageAdapter);
        pager.setOffscreenPageLimit(1);
        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                showPage(position);
            }
        });
        pager.setCurrentItem(start, false);
        showPage(start);
    }

    /** The page in front changed: title + counter, and the player follows the video (or stops on a picture). */
    private void showPage(int pos) {
        if (pos < 0 || pos >= items.size() || pos == current) return;
        current = pos;
        Item it = items.get(pos);
        tvTitle.setText(it.name);
        tvNA.setVisibility(View.GONE);
        if (items.size() > 1) {
            tvCount.setVisibility(View.VISIBLE);
            tvCount.setText((pos + 1) + " / " + items.size());
        }
        player.stop();
        player.clearMediaItems();
        if (it.video) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            player.setMediaItem(MediaItem.fromUri(Uri.parse(it.uri)));
            player.prepare();
            player.setPlayWhenReady(true);
            attachPlayerToCurrent();
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void attachPlayerToCurrent() {
        if (pager == null || pager.getChildCount() == 0) return;
        RecyclerView inner = (RecyclerView) pager.getChildAt(0);
        RecyclerView.ViewHolder vh = inner.findViewHolderForAdapterPosition(current);
        if (vh instanceof PageVH && ((PageVH) vh).player != null) ((PageVH) vh).player.setPlayer(player);
    }

    private final class PageAdapter extends RecyclerView.Adapter<PageVH> {
        @NonNull
        @Override
        public PageVH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context c = parent.getContext();
            FrameLayout root = new FrameLayout(c);
            root.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            final PageVH vh = new PageVH(root, viewType == 1);
            if (vh.zoom != null) vh.zoom.setOnTapListener(ViewerActivity.this::toggleBar);
            if (vh.player != null) {
                vh.player.setControllerVisibilityListener((PlayerView.ControllerVisibilityListener) vis -> {
                    if (vh.getBindingAdapterPosition() == current) setBar(vis == View.VISIBLE);
                });
            }
            return vh;
        }

        @Override
        public int getItemViewType(int position) {
            return items.get(position).video ? 1 : 0;
        }

        @Override
        public void onBindViewHolder(@NonNull PageVH h, int position) {
            final Item it = items.get(position);
            h.token = it.uri + "#" + position;
            if (h.zoom != null) {
                h.zoom.setImageDrawable(null);
                h.na.setVisibility(View.GONE);
                final String token = h.token;
                final Context app = getApplicationContext();
                AppDb.COPY.execute(() -> {
                    Bitmap b = null;
                    try {
                        b = Thumbs.decodeMax(app, Uri.parse(it.uri), 2048);
                    } catch (Throwable ignored) {
                    }
                    final Bitmap bmp = b;
                    runOnUiThread(() -> {
                        if (destroyed || !token.equals(h.token)) return;
                        if (bmp == null) h.na.setVisibility(View.VISIBLE);
                        else h.zoom.setImageBitmap(bmp);
                    });
                });
            }
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        @Override
        public void onViewAttachedToWindow(@NonNull PageVH h) {
            if (h.player != null && h.getBindingAdapterPosition() == current) h.player.setPlayer(player);
        }

        @Override
        public void onViewDetachedFromWindow(@NonNull PageVH h) {
            if (h.player != null) h.player.setPlayer(null);
        }

        @Override
        public void onViewRecycled(@NonNull PageVH h) {
            h.token = null;
            if (h.zoom != null) h.zoom.setImageDrawable(null);
            if (h.player != null) h.player.setPlayer(null);
        }
    }

    /** One page of the gallery: a zoomable picture, or a video surface. */
    private static final class PageVH extends RecyclerView.ViewHolder {
        final ZoomImageView zoom;
        final PlayerView player;
        final TextView na;
        String token;

        PageVH(@NonNull FrameLayout root, boolean video) {
            super(root);
            Context c = root.getContext();
            if (video) {
                player = new PlayerView(c);
                player.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(player);
                zoom = null;
                na = null;
            } else {
                zoom = new ZoomImageView(c, null);
                zoom.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                root.addView(zoom);
                na = new TextView(c);
                na.setText("Image not available");
                na.setTextColor(Color.WHITE);
                na.setTextSize(18f);
                na.setVisibility(View.GONE);
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
                root.addView(na, lp);
                player = null;
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null) player.pause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }
}

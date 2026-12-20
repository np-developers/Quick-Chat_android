package com.quickchat.app;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.PopupMenu;
import android.widget.Toast;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.File;
import java.util.Collections;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.quickchat.app.data.AppDb;
import com.quickchat.app.data.MessageEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** All files / links shared with one device, split into categories (like WhatsApp "Media, links and docs"). */
public class MediaActivity extends BaseActivity {
    static final String[] CATS = {"All", "Images", "Videos", "Audio", "Links", "APKs", "Docs"};
    private static final Pattern URL = Pattern.compile("(https?://[^\\s]+|www\\.[^\\s]+)");

    private final List<MediaAdapter.Item> all = new ArrayList<>();
    private MediaAdapter adapter;
    private RecyclerView rv;
    private View empty;
    private String cat = "All";
    private String dev;
    private long[] restoreSel;      // selection to bring back after a recreation
    private AppDb db;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_media);
        if (savedInstanceState != null) restoreSel = savedInstanceState.getLongArray("sel_ids");
        dev = getIntent().getStringExtra(ChatActivity.EXTRA_DEVICE);
        if (dev == null) {
            finish();
            return;
        }
        db = AppDb.get(this);
        // same tone as the chat header: header + chips sit on it, the list is the lighter rounded sheet below
        getWindow().setStatusBarColor(Util.bgColor(this));
        // selection header sits on the same tone as the bar behind it
        findViewById(R.id.selBar).setBackgroundColor(Util.bgColor(this));

        MaterialToolbar tb = findViewById(R.id.toolbar);
        tb.setNavigationOnClickListener(v -> finish());
        db.chats().observe(dev).observe(this, c -> {
            if (c != null) tb.setTitle(c.name);       // only the device name
        });
        setupSelectionHeader();

        rv = findViewById(R.id.rvMedia);
        empty = findViewById(R.id.tvEmpty);
        adapter = new MediaAdapter(item -> {
            if (item.kind == MediaAdapter.LINK) Util.openLink(this, item.title);
            else if (MessageEntity.FOLDER_MIME.equals(item.mime)) Util.openFolder(this, item.uri);
            else Util.openAttachment(this, item.uri, item.mime, item.title, false, dev);
        });
        adapter.setLongClick((it, anchor) -> {
            if (it.kind == MediaAdapter.LINK) showLinkMenu(it, anchor);
            else adapter.beginOrToggle(it);
        });
        adapter.setSelectionListener(this::onSelectionChanged);
        rv.setAdapter(adapter);

        ChipGroup chips = findViewById(R.id.chips);
        for (String c : CATS) {
            Chip chip = new Chip(this);
            chip.setId(View.generateViewId());
            chip.setText(c);
            chip.setCheckable(true);
            chip.setChecked(c.equals(cat));
            chip.setOnClickListener(v -> {
                cat = c;
                render();
            });
            chips.addView(chip);
        }

        db.messages().observeShared(dev).observe(this, list -> {
            all.clear();
            for (MessageEntity m : list) {
                if (m.type == MessageEntity.TEXT) {
                    if (m.text == null) continue;
                    Matcher mt = URL.matcher(m.text);
                    while (mt.find()) {
                        MediaAdapter.Item li = new MediaAdapter.Item(m.id * 100 + all.size() % 100, MediaAdapter.LINK,
                                mt.group(), Util.dayLabel(m.time), null, null, m.time, null);
                        li.msgId = m.id;
                        all.add(li);
                    }
                } else if (m.status == MessageEntity.DONE && m.uri != null) {
                    boolean voice = m.type == MessageEntity.VOICE;
                    String c = Storage.category(m.mime, m.fileName, voice);
                    int kind = "Images".equals(c) ? MediaAdapter.IMAGE
                            : "Videos".equals(c) ? MediaAdapter.VIDEO
                            : ("Audio".equals(c) || "Voice".equals(c)) ? MediaAdapter.AUDIO
                            : "APKs".equals(c) ? MediaAdapter.APK : MediaAdapter.DOC;
                    MediaAdapter.Item fi = new MediaAdapter.Item(m.id * 100, kind,
                            voice ? "Voice message" : m.fileName,
                            Util.size(m.size) + "  -  " + Util.dayLabel(m.time), m.uri, m.mime, m.time, m.thumb);
                    fi.msgId = m.id;
                    fi.onPhone = ChatActivity.fileOnPhone(m);     // received file (or my voice note)
                    fi.isFolder = m.type == MessageEntity.FOLDER;
                    all.add(fi);
                }
            }
            render();
            if (restoreSel != null) {
                adapter.restoreSelection(restoreSel);
                restoreSel = null;
            }
        });
    }

    @Override
    protected void onSaveInstanceState(@androidx.annotation.NonNull Bundle out) {
        super.onSaveInstanceState(out);
        if (adapter != null && adapter.isSelecting()) out.putLongArray("sel_ids", adapter.selectedIds());
    }

    // ------------------------------------------------------------------ selection header

    private View toolbarView, selBar;
    private TextView tvSelCount;
    private boolean selUiShown;
    private int shownCount = -1;
    private androidx.activity.OnBackPressedCallback backCb;
    private static final android.view.animation.Interpolator EASE =
            new android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f);

    private void setupSelectionHeader() {
        toolbarView = findViewById(R.id.toolbar);
        selBar = findViewById(R.id.selBar);
        tvSelCount = findViewById(R.id.tvSelCount);
        findViewById(R.id.btnSelClose).setOnClickListener(v -> adapter.clearSelection());
        findViewById(R.id.btnSelAll).setOnClickListener(v -> adapter.selectAll());
        findViewById(R.id.btnSelShare).setOnClickListener(v -> shareSelected());
        findViewById(R.id.btnSelDelete).setOnClickListener(v -> confirmDelete(adapter.selectedItems()));
        backCb = new androidx.activity.OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                adapter.clearSelection();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backCb);
    }

    private float dpf(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void onSelectionChanged(int count, boolean selecting) {
        backCb.setEnabled(selecting);
        if (selecting && !selUiShown) {
            selUiShown = true;
            tvSelCount.setText(String.valueOf(count));
            shownCount = count;
            showSelBar();
        } else if (!selecting && selUiShown) {
            selUiShown = false;
            hideSelBar();
        } else if (selecting) {
            setCount(count);
        }
    }

    /** The selection header slides in over the normal header; its icons follow one after the other. */
    private void showSelBar() {
        selBar.animate().cancel();
        toolbarView.animate().cancel();
        selBar.setVisibility(View.VISIBLE);
        selBar.setAlpha(0f);
        selBar.setTranslationY(-dpf(10));
        selBar.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(EASE).start();
        toolbarView.animate().alpha(0f).setDuration(180).start();
        android.view.ViewGroup g = (android.view.ViewGroup) selBar;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            c.animate().cancel();
            c.setAlpha(0f);
            c.setScaleX(0.6f);
            c.setScaleY(0.6f);
            c.animate().alpha(1f).scaleX(1f).scaleY(1f).setStartDelay(40L * i).setDuration(260)
                    .setInterpolator(EASE).start();
        }
    }

    private void hideSelBar() {
        selBar.animate().cancel();
        toolbarView.animate().cancel();
        toolbarView.animate().alpha(1f).setStartDelay(60).setDuration(200).start();
        selBar.animate().alpha(0f).translationY(-dpf(8)).setDuration(190).setInterpolator(EASE)
                .withEndAction(() -> {
                    if (!selUiShown) selBar.setVisibility(View.INVISIBLE);
                }).start();
    }

    /** The number slides up / down a little when it changes. */
    private void setCount(int n) {
        if (n == shownCount) return;
        final boolean up = n > shownCount;
        shownCount = n;
        tvSelCount.animate().cancel();
        tvSelCount.animate().alpha(0f).translationY(up ? -dpf(8) : dpf(8)).setDuration(90)
                .withEndAction(() -> {
                    tvSelCount.setText(String.valueOf(shownCount));
                    tvSelCount.setTranslationY(up ? dpf(8) : -dpf(8));
                    tvSelCount.animate().alpha(1f).translationY(0f).setDuration(170).setInterpolator(EASE).start();
                }).start();
    }

    // ------------------------------------------------------------------ actions

    private void showLinkMenu(MediaAdapter.Item it, View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "Share");
        pm.setOnMenuItemClickListener(mi -> {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, it.title);
            try {
                startActivity(Intent.createChooser(i, "Share"));
            } catch (Exception e) {
                Toast.makeText(this, "Couldn't share", Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        pm.show();
    }

    private void shareSelected() {
        List<MediaAdapter.Item> list = adapter.selectedItems();
        java.util.ArrayList<Uri> uris = new java.util.ArrayList<>();
        String mime = null;
        boolean skipped = false;
        for (MediaAdapter.Item it : list) {
            if (it.isFolder || it.uri == null || !Thumbs.available(this, it.uri)) {
                skipped = true;
                continue;
            }
            uris.add(Uri.parse(it.uri));
            String m = it.mime == null ? "*/*" : it.mime;
            if (mime == null) mime = m;
            else if (!mime.equals(m)) {
                String a = mime.substring(0, Math.max(0, mime.indexOf('/')));
                String b = m.substring(0, Math.max(0, m.indexOf('/')));
                mime = a.equals(b) && !a.isEmpty() ? a + "/*" : "*/*";
            }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, skipped ? "Folders and missing files can't be shared" : "Nothing to share",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(uris.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
        i.setType(mime == null ? "*/*" : mime);
        if (uris.size() == 1) i.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        else i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        ClipData cd = ClipData.newRawUri("", uris.get(0));
        for (int k = 1; k < uris.size(); k++) cd.addItem(new ClipData.Item(uris.get(k)));
        i.setClipData(cd);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(i, "Share"));
            if (skipped) Toast.makeText(this, "Folders and missing files were skipped", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't share", Toast.LENGTH_SHORT).show();
        }
    }

    /** Received files are deleted from the phone too; files I sent only leave the app, the original stays. */
    private void confirmDelete(List<MediaAdapter.Item> list) {
        if (list.isEmpty()) return;
        int recv = 0;
        for (MediaAdapter.Item it : list) if (it.onPhone) recv++;
        int sent = list.size() - recv;
        String msg;
        if (sent == 0) msg = recv == 1 ? "It will also be deleted from this phone's storage."
                : "They will also be deleted from this phone's storage.";
        else if (recv == 0) msg = "Removed from QuickChat only. Files you sent stay on your phone.";
        else msg = recv + " received file(s) will also be deleted from this phone's storage. "
                + "Files you sent stay on your phone.";
        new MaterialAlertDialogBuilder(this)
                .setTitle(list.size() == 1 ? "Delete file?" : "Delete " + list.size() + " files?")
                .setMessage(msg)
                .setPositiveButton("Delete", (d, w) -> {
                    adapter.clearSelection();
                    deleteItems(list);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteItems(List<MediaAdapter.Item> list) {
        final Context app = getApplicationContext();
        final String device = dev;
        final List<Long> ids = new ArrayList<>();
        for (MediaAdapter.Item it : list) ids.add(it.msgId);
        AppDb.IO.execute(() -> {
            for (int i = 0; i < ids.size(); i += 400) {
                List<Long> part = ids.subList(i, Math.min(ids.size(), i + 400));
                for (MessageEntity m : db.messages().byIds(part)) {
                    if (m.thumb != null) //noinspection ResultOfMethodCallIgnored
                        new File(m.thumb).delete();
                    if (ChatActivity.fileOnPhone(m)) {         // never true for a file I sent
                        if (m.type == MessageEntity.FOLDER) Storage.deleteFolder(app, m.uri);
                        else Storage.deleteFile(app, m.uri);
                    }
                }
                db.messages().deleteIds(part);
            }
            MessageEntity last = db.messages().lastOf(device);
            if (last != null) db.chats().setLast(device, Util.preview(last), last.time, 0);
            else db.chats().setLast(device, "", System.currentTimeMillis(), 0);
        });
    }

    private void render() {
        List<MediaAdapter.Item> out = new ArrayList<>();
        for (MediaAdapter.Item i : all) {
            boolean ok;
            switch (cat) {
                case "Images":
                    ok = i.kind == MediaAdapter.IMAGE;
                    break;
                case "Videos":
                    ok = i.kind == MediaAdapter.VIDEO;
                    break;
                case "Audio":
                    ok = i.kind == MediaAdapter.AUDIO;
                    break;
                case "Links":
                    ok = i.kind == MediaAdapter.LINK;
                    break;
                case "APKs":
                    ok = i.kind == MediaAdapter.APK;
                    break;
                case "Docs":
                    ok = i.kind == MediaAdapter.DOC;
                    break;
                default:
                    ok = true;
            }
            if (ok) out.add(i);
        }
        boolean grid = "Images".equals(cat) || "Videos".equals(cat);
        adapter.setGrid(grid);
        rv.setLayoutManager(grid ? new GridLayoutManager(this, 3) : new LinearLayoutManager(this));
        adapter.submit(out);
        ((TextView) empty).setText("Nothing in this category yet.");
        empty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
    }
}

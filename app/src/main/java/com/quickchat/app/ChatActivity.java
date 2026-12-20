package com.quickchat.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.DragEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.emoji2.emojipicker.EmojiPickerView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.quickchat.app.data.AppDb;
import com.quickchat.app.data.MessageEntity;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class ChatActivity extends BaseActivity {
    public static final String EXTRA_DEVICE = "device_id";
    /** Opened from the Share screen: send the files / text that were shared as soon as the link is up. */
    public static final String EXTRA_SEND_SHARED = "send_shared";

    private String dev;
    private NearbyManager nm;
    private AppDb db;
    private TextView tvTitle, tvSubtitle, tvAvatar;
    private MessageAdapter adapter;
    private RecyclerView rv;
    private View btnScrollDown;
    private boolean scrollDownShown = false;
    private LinearLayoutManager layoutMgr;
    private EditText etMsg;
    private ImageButton btnSend, btnAttach;
    private View inputBar, recBar, headerBar, selectBar;
    private ImageButton btnEmoji, btnGallery;
    private EmojiPickerView emojiPicker;
    private TextView tvSelCount;
    private HorizontalScrollView stagedScroll;
    private LinearLayout stagedList;
    /** Files chosen (attach / gallery) that wait for the send button, so a message can go with them. */
    private final List<Staged> staged = new ArrayList<>();

    private static class Staged {
        Uri uri;
        String name, mime, cat;
        long size;
    }
    private final Set<Long> sel = new LinkedHashSet<>();
    private String contactName = "";
    private OnBackPressedCallback backCb;
    private TextView tvOffline, tvRec;
    private boolean online = false;
    private boolean sendShared = false;
    // "+" panel (Files / Folder / Camera): as tall as the keyboard
    private View attachPanel;
    private boolean attachOpen = false;
    private android.animation.ValueAnimator attachAnim;
    private int kbMin = Integer.MAX_VALUE;     // gap under the window with the keyboard closed (navigation bar)
    private int kbNow = 0;                     // keyboard height right now (0 = closed)
    private int attachH = 0;                   // height the panel is open at
    private boolean attachIconOpen = false;    // button shows the filled x
    private boolean attachWaitKb = false;      // keyboard is going down, the panel comes in its place
    private final Runnable saveKb = () -> {
        if (kbNow > 0) Prefs.setKbHeight(this, kbNow);
    };
    private int lastSize = -1;

    private static final int PAGE = 150;
    private int limit = PAGE;
    private boolean hasMore = true, loadingOlder = false, selUiOn = false;
    private long lastMsgId = -1;
    private androidx.lifecycle.LiveData<List<MessageEntity>> msgLive;

    private MediaPlayer player;
    private long playingId = -1;

    private MediaRecorder recorder;
    private File recFile;
    private long recStart;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long s = (System.currentTimeMillis() - recStart) / 1000;
            tvRec.setText(String.format("Recording  %d:%02d", s / 60, s % 60));
            handler.postDelayed(this, 500);
        }
    };

    // "+" : any file (system file picker). Nothing is sent yet - the files wait in the tray.
    private final ActivityResultLauncher<String[]> filePicker = registerForActivityResult(
            new ActivityResultContracts.OpenMultipleDocuments(), uris -> stage(uris, true));

    // "+" > Files / Folder : our File Manager (com.fm.files) first; if it is missing (or has no storage access) the system picker opens
    private boolean fmFolder;
    private final ActivityResultLauncher<Intent> fmPicker = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), r -> {
                int rc = r.getResultCode();
                Intent d = r.getData();
                if (rc == RESULT_OK && d != null) {
                    // everything collected with "Add to send" comes back at once; "Send" in the picker sends it
                    List<Uri> uris = new ArrayList<>();
                    android.content.ClipData cd = d.getClipData();
                    if (cd != null) for (int i = 0; i < cd.getItemCount(); i++) uris.add(cd.getItemAt(i).getUri());
                    List<String> folders = d.getStringArrayListExtra("folders");
                    int nFiles = uris.size(), nFolders = folders == null ? 0 : folders.size();
                    if (nFiles + nFolders == 0) return;
                    if (online) {
                        for (Uri u : uris) nm.sendFile(dev, u, false);
                        if (folders != null) for (String p : folders) nm.sendFolderPath(dev, new java.io.File(p));
                        String f = nFiles + (nFiles == 1 ? " file" : " files"), g = nFolders + (nFolders == 1 ? " folder" : " folders");
                        Toast.makeText(this, "Sending " + (nFiles > 0 && nFolders > 0 ? f + " and " + g : nFiles > 0 ? f : g),
                                Toast.LENGTH_SHORT).show();
                    } else {
                        stage(uris, true);   // not connected: the files wait in the tray
                        Toast.makeText(this, "Not connected", Toast.LENGTH_SHORT).show();
                    }
                } else if (rc != RESULT_CANCELED) {
                    systemPicker(fmFolder);   // File Manager could not open
                }
            });

    private void systemPicker(boolean folder) {
        if (folder) folderPicker.launch(null);
        else filePicker.launch(new String[]{"*/*"});
    }

    private void openPicker(boolean folder) {
        fmFolder = folder;
        Intent i = new Intent("com.fm.files.action.PICK").setPackage("com.fm.files");
        i.putExtra("com.fm.files.extra.MODE", folder ? "folders" : "files");   // Files: only files can be selected, Folder: only folders
        if (i.resolveActivity(getPackageManager()) == null) { systemPicker(folder); return; }
        try {
            fmPicker.launch(i);
        } catch (Exception e) {
            systemPicker(folder);
        }
    }

    // "+" > Folder : system folder picker. The whole folder (any size) is sent as one item.
    private final ActivityResultLauncher<Uri> folderPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(), uri -> {
                if (uri == null) return;
                keepFolderAccess(uri);
                nm.sendFolder(dev, uri);
                Toast.makeText(this, "Sending folder...", Toast.LENGTH_SHORT).show();
            });

    /**
     * The chosen folder must stay readable while it is being sent, even if the chat screen is left meanwhile.
     * Older folder grants are released first (Android limits how many an app may keep) - but not while a
     * transfer is running.
     */
    private void keepFolderAccess(Uri uri) {
        try {
            if (!Boolean.TRUE.equals(nm.sharing.getValue())) {
                for (android.content.UriPermission p : getContentResolver().getPersistedUriPermissions()) {
                    if (!p.getUri().equals(uri)) {
                        getContentResolver().releasePersistableUriPermission(p.getUri(),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                }
            }
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
            // not fatal: the grant of the picker result is still valid while the app is running
        }
    }

    // gallery icon: the system photo picker (bottom sheet from the bottom of the phone, with Google Photos)
    private final ActivityResultLauncher<PickVisualMediaRequest> mediaPicker = registerForActivityResult(
            new ActivityResultContracts.PickMultipleVisualMedia(50), uris -> stage(uris, false));

    // "+" > Camera : in-app camera. Many photos (one video) are taken there and sent with its Send button.
    private final ActivityResultLauncher<Intent> cameraLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), r -> {
                Intent d = r.getData();
                if (r.getResultCode() != RESULT_OK || d == null) return;
                List<Uri> l = new ArrayList<>();
                android.content.ClipData cd = d.getClipData();
                if (cd != null) for (int i = 0; i < cd.getItemCount(); i++) l.add(cd.getItemAt(i).getUri());
                else if (d.getData() != null) l.add(d.getData());
                if (d.getBooleanExtra(CameraActivity.EXTRA_SEND_NOW, false) && online) {
                    // "Send" in the camera: photos go out as one block, the video on its own
                    for (Uri u : l) nm.sendFile(dev, u, false);
                    Toast.makeText(this, l.size() == 1 ? "Sending 1 file" : "Sending " + l.size() + " files",
                            Toast.LENGTH_SHORT).show();
                } else {
                    stage(l, false);        // not connected: they wait in the tray
                }
            });

    private final ActivityResultLauncher<String> micPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), ok -> {
                if (ok) startRecording();
                else Toast.makeText(this, "Microphone permission is required", Toast.LENGTH_SHORT).show();
            });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_chat);
        dev = getIntent().getStringExtra(EXTRA_DEVICE);
        if (dev == null) {
            finish();
            return;
        }
        nm = NearbyManager.get();
        db = AppDb.get(this);
        setupDragAndDrop();
        if (savedInstanceState != null && savedInstanceState.getStringArrayList(ST_URIS) != null) {
            final Bundle saved = savedInstanceState;
            getWindow().getDecorView().post(() -> restoreStaged(saved));   // after all views are ready
        }
        // top bar and status bar share the same tone (chat area below is a lighter rounded sheet)
        getWindow().setStatusBarColor(Util.bgColor(this));

        setNavBarColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, 0));

        findViewById(R.id.selectBar).setBackgroundColor(Util.bgColor(this));   // selection header = same tone as the bar behind it
        tvTitle = findViewById(R.id.tvTitle);
        tvSubtitle = findViewById(R.id.tvSubtitle);
        tvAvatar = findViewById(R.id.tvAvatar);
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        // tap on the name = all shared files (like WhatsApp)
        findViewById(R.id.header).setOnClickListener(v -> openFiles());
        findViewById(R.id.btnMenu).setOnClickListener(v -> {
            PopupMenu pm = new PopupMenu(this, v);
            pm.inflate(R.menu.chat_menu);
            pm.getMenu().findItem(R.id.action_disconnect).setVisible(online);
            pm.setOnMenuItemClickListener(item -> {
                if (item.getItemId() == R.id.action_disconnect) {
                    nm.disconnect(dev);
                } else if (item.getItemId() == R.id.action_files) openFiles();
                else if (item.getItemId() == R.id.action_clear) clearChat();
                return true;
            });
            pm.show();
        });

        rv = findViewById(R.id.rv);
        LinearLayoutManager lm = new LinearLayoutManager(this);
        lm.setStackFromEnd(true);
        layoutMgr = lm;
        rv.setLayoutManager(lm);
        adapter = new MessageAdapter(new MessageAdapter.Listener() {
            @Override
            public void onClick(MessageEntity m) {
                onMessageClick(m);
            }

            @Override
            public boolean onLongClick(MessageEntity m) {
                toggleSelect(m);
                return true;
            }

            @Override
            public void onVoiceToggle(MessageEntity m) {
                toggleVoice(m);
            }

            @Override
            public void onVoiceSeek(MessageEntity m, int ms) {
                seekVoice(m, ms);
            }

            @Override
            public void onGridMore(MessageEntity m) {
                // "+N" tile: stays on this screen - opens the viewer, swipe left / right for the rest
                onMessageClick(m);
            }
        });
        rv.setAdapter(adapter);
        rv.setItemViewCacheSize(20);
        rv.getRecycledViewPool().setMaxRecycledViews(0, 20);
        adapter.setLiveProgress(nm.liveProgress);
        nm.progressTick.observe(this, t -> adapter.applyLive());
        rv.setHasFixedSize(true);
        if (rv.getItemAnimator() != null) {
            rv.getItemAnimator().setAddDuration(260);      // soft fade-in of a new message
            rv.getItemAnimator().setMoveDuration(260);
        }
        if (rv.getItemAnimator() instanceof androidx.recyclerview.widget.SimpleItemAnimator) {
            ((androidx.recyclerview.widget.SimpleItemAnimator) rv.getItemAnimator())
                    .setSupportsChangeAnimations(false);
        }
        // huge chats: only the newest messages are loaded, older ones come in when scrolling up
        rv.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView r, int dx, int dy) {
                if (dy < 0 && hasMore && !loadingOlder && lm.findFirstVisibleItemPosition() <= 8) {
                    loadingOlder = true;
                    limit += PAGE;
                    observeMessages();
                }
                updateScrollDownBtn();
            }
        });
        btnScrollDown = findViewById(R.id.btnScrollDown);
        btnScrollDown.setOnClickListener(v -> scrollToLatest());
        headerBar = findViewById(R.id.headerBar);
        selectBar = findViewById(R.id.selectBar);
        tvSelCount = findViewById(R.id.tvSelCount);
        stagedScroll = findViewById(R.id.stagedScroll);
        stagedList = findViewById(R.id.stagedList);
        btnEmoji = findViewById(R.id.btnEmoji);
        btnGallery = findViewById(R.id.btnGallery);
        emojiPicker = findViewById(R.id.emojiPicker);
        findViewById(R.id.btnSelClose).setOnClickListener(v -> clearSelection());
        findViewById(R.id.btnSelCopy).setOnClickListener(v -> copySelected());
        findViewById(R.id.btnSelDelete).setOnClickListener(v -> deleteSelected());
        findViewById(R.id.btnSelMore).setOnClickListener(this::showSelectMenu);

        backCb = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (!sel.isEmpty()) clearSelection();
                else if (attachOpen) closeAttach(true);
                else if (emojiPicker.getVisibility() == View.VISIBLE) hideEmoji();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backCb);

        etMsg = findViewById(R.id.etMsg);
        btnSend = findViewById(R.id.btnSend);
        btnAttach = findViewById(R.id.btnAttach);
        inputBar = findViewById(R.id.inputBar);
        recBar = findViewById(R.id.recBar);
        tvOffline = findViewById(R.id.tvOffline);
        tvRec = findViewById(R.id.tvRec);
        etMsg.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                updateSendIcon();
                animateGallery(s.toString().trim().isEmpty());
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        btnSend.setOnClickListener(v -> {
            String t = etMsg.getText().toString().trim();
            if (!staged.isEmpty()) {
                sendStaged(t);
            } else if (t.isEmpty()) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED) startRecording();
                else micPermission.launch(Manifest.permission.RECORD_AUDIO);
            } else if (nm.sendText(dev, t)) {
                etMsg.setText("");
                // soft "pop" of the send button
                btnSend.animate().cancel();
                btnSend.setScaleX(0.82f);
                btnSend.setScaleY(0.82f);
                btnSend.animate().scaleX(1f).scaleY(1f).setDuration(320)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(2.2f)).start();
            }
        });
        attachPanel = findViewById(R.id.attachPanel);
        android.widget.LinearLayout attachRow = findViewById(R.id.attachRow);
        addAttachOption(attachRow, R.drawable.ic_file_outline, "Files", () -> openPicker(false));
        addAttachOption(attachRow, R.drawable.ic_folder_outline, "Folder", () -> openPicker(true));
        addAttachOption(attachRow, R.drawable.ic_camera_outline, "Camera",
                () -> cameraLauncher.launch(new Intent(this, CameraActivity.class)));
        ((AttachPanelLayout) attachPanel).setListener(new AttachPanelLayout.Listener() {
            @Override
            public void onDrag(float dy) {
                onAttachDrag(dy);
            }

            @Override
            public void onRelease(float dy, float vy) {
                onAttachRelease(dy, vy);
            }
        });
        btnAttach.setOnClickListener(v -> {
            if (attachOpen) closeAttach(true);
            else openAttach();
        });
        // keep track of the keyboard height (the panel copies it)
        final View decor = getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> trackKeyboard(decor));
        btnGallery.setOnClickListener(v -> mediaPicker.launch(new PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo.INSTANCE).build()));
        btnEmoji.setOnClickListener(v -> {
            if (emojiPicker.getVisibility() == View.VISIBLE) {
                hideEmoji();
                showKeyboard();
            } else {
                closeAttach(false);
                hideKeyboard();
                emojiPicker.setVisibility(View.VISIBLE);
                updateBack();
            }
        });
        etMsg.setOnClickListener(v -> hideEmoji());   // the panel hands over to the keyboard by itself (trackKeyboard)
        emojiPicker.setOnEmojiPickedListener(item -> {
            int a = Math.max(etMsg.getSelectionStart(), 0), b = Math.max(etMsg.getSelectionEnd(), 0);
            etMsg.getText().replace(Math.min(a, b), Math.max(a, b), item.getEmoji());
        });
        findViewById(R.id.btnRecCancel).setOnClickListener(v -> stopRecording(false));
        findViewById(R.id.btnRecSend).setOnClickListener(v -> stopRecording(true));

        db.chats().observe(dev).observe(this, c -> {
            if (c != null) {
                contactName = c.name == null ? "" : c.name;
                tvTitle.setText(c.name);
                Util.styleAvatar(tvAvatar, c.name, dev);
                adapter.setContactName(contactName);
            }
        });
        PeerPhotos.changed.observe(this, t -> {
            if (contactName != null) Util.styleAvatar(tvAvatar, contactName, dev);
        });
        observeMessages();
        sendShared = getIntent().getBooleanExtra(EXTRA_SEND_SHARED, false);
        nm.connected.observe(this, set -> {
            setOnline(set.contains(dev));
            if (set.contains(dev)) sendSharedNow();
            if (set.contains(dev) && nm.activeChat != null) nm.markRead(dev);   // reconnected while the chat is open
        });
        // shows which link is really in use, so a slow transfer can be explained at a glance
        nm.linkQuality.observe(this, q -> {
            if (online) tvSubtitle.setText(linkText());
        });
    }

    /**
     * Files shared from another app (system Share button): once this phone is connected they go out
     * by themselves, one message per file - the same as sending them from the attach tray.
     */
    private void sendSharedNow() {
        if (!sendShared || !online || !ShareHolder.active()) return;
        sendShared = false;
        ShareHolder.Taken t = ShareHolder.take();
        if (t.isEmpty()) return;
        if (t.items != null && !t.items.isEmpty()) {
            for (ShareHolder.Item it : t.items) {
                if (it.folder && it.path != null) nm.sendFolderPath(dev, it.path);
                else nm.sendFile(dev, it.sendUri(), false);
            }
            Toast.makeText(this, t.items.size() == 1 ? "Sending 1 file" : "Sending " + t.items.size() + " files",
                    Toast.LENGTH_SHORT).show();
        } else if (t.text != null) {
            nm.sendText(dev, t.text);
        }
    }

    private void observeMessages() {
        if (msgLive != null) msgLive.removeObservers(this);
        msgLive = db.messages().observeLast(dev, limit);
        msgLive.observe(this, list -> {
            final int size = list.size();
            final long newest = size > 0 ? list.get(size - 1).id : -1;
            final boolean older = loadingOlder;
            hasMore = size >= limit;
            if (size == 0) adapter.setSoftBase(-1);      // empty chat: every new message glides in
            adapter.submitList(list, () -> {
                // drop selected ids that no longer exist
                if (!sel.isEmpty()) {
                    Set<Long> alive = new LinkedHashSet<>();
                    for (MessageEntity x : list) alive.add(x.id);
                    if (sel.retainAll(alive)) updateSelectionUi();
                }
                if (!older && newest != lastMsgId && size > 0) {
                    // a new message (or first load): go to the bottom. Smoothly when I am already near the
                    // bottom or the message is mine; someone reading old messages is not pulled away.
                    final boolean first = lastMsgId == -1;
                    if (first) adapter.setSoftBase(newest);
                    final int lastVisible = layoutMgr.findLastVisibleItemPosition();
                    final boolean follow = first || !list.get(size - 1).incoming || lastVisible >= size - 3;
                    if (follow) {
                        if (first) rv.scrollToPosition(size - 1);
                        else rv.smoothScrollToPosition(size - 1);
                    }
                    // previous bubble may need its grouped corners / time refreshed
                    if (size > 1) adapter.notifyItemChanged(size - 2);
                }
                lastMsgId = newest;
                loadingOlder = false;
                rv.post(this::updateScrollDownBtn);
            });
        });
    }

    /** The round "down arrow" (bottom right, above the send button) shows as soon as the chat is scrolled up a little. */
    private void updateScrollDownBtn() {
        if (btnScrollDown == null) return;
        int away = rv.computeVerticalScrollRange() - rv.computeVerticalScrollOffset() - rv.computeVerticalScrollExtent();
        boolean show = adapter.getItemCount() > 0 && away > Util.dp(this, 72);
        if (show == scrollDownShown) return;
        scrollDownShown = show;
        btnScrollDown.animate().cancel();
        if (show) {
            btnScrollDown.setVisibility(View.VISIBLE);
            btnScrollDown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start();
        } else {
            btnScrollDown.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(140)
                    .withEndAction(() -> {
                        if (!scrollDownShown) btnScrollDown.setVisibility(View.GONE);
                    }).start();
        }
    }

    private void scrollToLatest() {
        int n = adapter.getItemCount();
        if (n == 0) return;
        // far away: jump close first, then glide the last bit
        if (n - 1 - layoutMgr.findLastVisibleItemPosition() > 12) rv.scrollToPosition(Math.max(0, n - 8));
        rv.smoothScrollToPosition(n - 1);
    }

    private String linkText() {
        Integer q = nm.linkQuality.getValue();
        if (q == null || q == 0) return "Connected";
        if (q >= 3) return "Connected \u00b7 Fast (Wi-Fi Direct)";
        if (q == 2) return "Connected \u00b7 Wi-Fi";
        return "Connected \u00b7 Slow (Bluetooth)";
    }

    private void setOnline(boolean on) {
        online = on;
        // the word "Connected" disappears the instant the link is gone
        tvSubtitle.setText(linkText());
        tvSubtitle.setVisibility(on ? View.VISIBLE : View.GONE);
        tvOffline.setVisibility(on ? View.GONE : View.VISIBLE);
        applyInputState();
        if (!on) {
            hideEmoji();
            // a voice note that is being recorded cannot be sent any more
            if (recorder != null) stopRecording(false);
        }
    }

    private boolean inputAllowed() {
        return online;
    }

    private boolean galleryShown = true;
    private android.animation.ValueAnimator galleryAnim;

    /** While typing the gallery icon slides out to the right (and shrinks the gap); it slides back when the box is empty. */
    private void animateGallery(boolean show) {
        if (show == galleryShown) return;
        galleryShown = show;
        if (galleryAnim != null) galleryAnim.cancel();
        final int full = Util.dp(this, 48);
        final android.view.ViewGroup.LayoutParams lp = btnGallery.getLayoutParams();
        final float from = lp.width / (float) full;
        galleryAnim = android.animation.ValueAnimator.ofFloat(from, show ? 1f : 0f);
        galleryAnim.setDuration(220);
        galleryAnim.setInterpolator(new android.view.animation.DecelerateInterpolator());
        if (show) btnGallery.setVisibility(View.VISIBLE);
        galleryAnim.addUpdateListener(a -> {
            float f = (float) a.getAnimatedValue();
            lp.width = Math.round(full * f);
            btnGallery.setAlpha(f);
            btnGallery.setTranslationX((1f - f) * full * 0.5f);
            btnGallery.setLayoutParams(lp);
        });
        galleryAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator an) {
                if (!galleryShown) btnGallery.setVisibility(View.GONE);
            }
        });
        galleryAnim.start();
    }

    private void applyInputState() {
        boolean on = inputAllowed();
        inputBar.setAlpha(on ? 1f : 0.4f);
        etMsg.setEnabled(on);
        btnSend.setEnabled(on);
        btnAttach.setEnabled(on);
        btnGallery.setEnabled(on);
        btnEmoji.setEnabled(on);
        if (!on) {
            hideEmoji();
            closeAttach(false);
        }
    }

    private void openFiles() {
        Intent i = new Intent(this, MediaActivity.class);
        i.putExtra(EXTRA_DEVICE, dev);
        startActivity(i);
    }

    private void onMessageClick(MessageEntity m) {
        if (!sel.isEmpty()) {
            toggleSelect(m);
            return;
        }
        if (m.type != MessageEntity.TEXT && m.status == MessageEntity.IN_PROGRESS) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Cancel transfer?")
                    .setMessage(m.fileName)
                    .setPositiveButton("Cancel transfer", (d, w) -> {
                        if (m.type == MessageEntity.FOLDER) nm.cancelFolder(m.uid);
                        else nm.cancelTransfer(m.payloadId);
                    })
                    .setNegativeButton("Keep going", null)
                    .show();
        } else if (!m.incoming && m.type == MessageEntity.TEXT && m.status == MessageEntity.DONE) {
            // tap on my message: the delivery tick (sent / delivered / read) slides open under it
            adapter.toggleReceipt(m.id);
        } else if (m.type == MessageEntity.FOLDER) {
            if (m.incoming && m.uri != null) Util.openFolder(this, m.uri);
            else if (!m.incoming) Toast.makeText(this, "Folder: " + m.fileName, Toast.LENGTH_SHORT).show();
        } else if (m.type == MessageEntity.VOICE) {
            toggleVoice(m);
        } else if (m.type == MessageEntity.FILE && m.status == MessageEntity.DONE && m.uri != null) {
            // images / videos / audio open in the app; "not available" if the file was deleted
            Util.openAttachment(this, m.uri, m.mime, m.fileName, false, dev);
        }
    }

    // ---------------------------------------------------------------- files waiting to be sent

    private void updateSendIcon() {
        boolean has = !staged.isEmpty() || !etMsg.getText().toString().trim().isEmpty();
        btnSend.setImageResource(has ? R.drawable.ic_send : R.drawable.ic_voice);
        etMsg.setHint(staged.isEmpty() ? "Text message" : "Add a message");
    }

    /** Picked files go to the tray above the message box; they are sent (with the message) on Send. */
    private void stage(List<Uri> uris, boolean documents) {
        stage(uris, documents, true);
    }

    private void stage(List<Uri> uris, boolean documents, boolean focusMessage) {
        if (uris == null || uris.isEmpty()) return;
        for (Uri u : uris) {
            if (staged.size() >= 50) {
                Toast.makeText(this, "Up to 50 files at a time", Toast.LENGTH_SHORT).show();
                break;
            }
            boolean dup = false;
            for (Staged x : staged) if (x.uri.equals(u)) dup = true;
            if (dup) continue;
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            Staged st = new Staged();
            st.uri = u;
            st.name = "file";
            try (android.database.Cursor c = getContentResolver().query(u, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                    int si = c.getColumnIndex(android.provider.OpenableColumns.SIZE);
                    if (ni >= 0 && !c.isNull(ni)) st.name = c.getString(ni);
                    if (si >= 0 && !c.isNull(si)) st.size = c.getLong(si);
                }
            } catch (Exception ignored) {
            }
            st.mime = getContentResolver().getType(u);
            st.cat = Storage.category(st.mime, st.name, false);
            staged.add(st);
        }
        refreshStaged();
        if (focusMessage && !staged.isEmpty()) showKeyboard();   // type the message that goes with the files
    }

    // ---- the waiting files survive a recreation of the screen (split screen, rotation, ...)
    private static final String ST_URIS = "st_uris", ST_NAMES = "st_names", ST_MIMES = "st_mimes",
            ST_CATS = "st_cats", ST_SIZES = "st_sizes";

    @Override
    protected void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        if (staged.isEmpty()) return;
        ArrayList<String> u = new ArrayList<>(), n = new ArrayList<>(), m = new ArrayList<>(), c = new ArrayList<>();
        long[] sz = new long[staged.size()];
        for (int i = 0; i < staged.size(); i++) {
            Staged st = staged.get(i);
            u.add(st.uri.toString());
            n.add(st.name == null ? "" : st.name);
            m.add(st.mime == null ? "" : st.mime);
            c.add(st.cat == null ? "" : st.cat);
            sz[i] = st.size;
        }
        out.putStringArrayList(ST_URIS, u);
        out.putStringArrayList(ST_NAMES, n);
        out.putStringArrayList(ST_MIMES, m);
        out.putStringArrayList(ST_CATS, c);
        out.putLongArray(ST_SIZES, sz);
    }

    private void restoreStaged(Bundle b) {
        ArrayList<String> u = b.getStringArrayList(ST_URIS), n = b.getStringArrayList(ST_NAMES),
                m = b.getStringArrayList(ST_MIMES), c = b.getStringArrayList(ST_CATS);
        long[] sz = b.getLongArray(ST_SIZES);
        if (u == null || n == null || m == null || c == null || sz == null || !staged.isEmpty()) return;
        for (int i = 0; i < u.size() && i < n.size() && i < m.size() && i < c.size() && i < sz.length; i++) {
            Staged st = new Staged();
            st.uri = Uri.parse(u.get(i));
            st.name = n.get(i);
            st.mime = m.get(i).isEmpty() ? null : m.get(i);
            st.cat = c.get(i);
            st.size = sz[i];
            staged.add(st);
        }
        refreshStaged();
    }

    private void refreshStaged() {
        stagedList.removeAllViews();
        int idx = 0;
        for (Staged st : new ArrayList<>(staged)) {
            View v = getLayoutInflater().inflate(R.layout.item_staged, stagedList, false);
            bindStaged(v, st);
            v.findViewById(R.id.stRemove).setOnClickListener(x -> {
                staged.remove(st);
                refreshStaged();
            });
            if (dropFromIndex >= 0 && idx >= dropFromIndex) v.setAlpha(0f);   // shown when the dropped file lands
            stagedList.addView(v);
            idx++;
        }
        boolean has = !staged.isEmpty();
        if (has && stagedScroll.getVisibility() != View.VISIBLE) {
            expandStaged();
        } else if (!has) {
            if (stagedAnim != null) stagedAnim.cancel();
            stagedScroll.animate().cancel();
            stagedScroll.setVisibility(View.GONE);
        }
        updateSendIcon();
    }

    /** Fills one tray card (also used for the flying copy while a file is dropped). */
    private void bindStaged(View v, Staged st) {
        ImageView thumb = v.findViewById(R.id.stThumb);
        View play = v.findViewById(R.id.stPlay);
        View doc = v.findViewById(R.id.stDoc);
        boolean video = "Videos".equals(st.cat);
        if ("Images".equals(st.cat) || video) {
            thumb.setVisibility(View.VISIBLE);
            doc.setVisibility(View.GONE);
            play.setVisibility(video ? View.VISIBLE : View.GONE);
            Thumbs.load(thumb, st.uri.toString(), null, 0, video, 320);
        } else {
            thumb.setVisibility(View.GONE);
            play.setVisibility(View.GONE);
            doc.setVisibility(View.VISIBLE);
            android.graphics.drawable.GradientDrawable box = new android.graphics.drawable.GradientDrawable();
            box.setCornerRadius(Util.dp(this, 12));
            box.setColor(com.google.android.material.color.MaterialColors.getColor(v,
                    com.google.android.material.R.attr.colorSurfaceContainerHighest));
            v.findViewById(R.id.stIconBox).setBackground(box);
            ImageView stIcon = (ImageView) v.findViewById(R.id.stIcon);
            int art = FileIcons.forName(st.name, st.cat);
            stIcon.setImageResource(art);
            stIcon.setImageTintList(null);
            android.widget.FrameLayout.LayoutParams slp = (android.widget.FrameLayout.LayoutParams) stIcon.getLayoutParams();
            slp.width = slp.height = Util.dp(this, FileIcons.big(art) ? 40 : 34);
            slp.gravity = android.view.Gravity.CENTER;
            slp.topMargin = 0;
            stIcon.setLayoutParams(slp);
            v.findViewById(R.id.stExt).setVisibility(View.GONE);
            ((TextView) v.findViewById(R.id.stName)).setText(st.name);
            ((TextView) v.findViewById(R.id.stSize)).setText(Util.size(st.size));
        }
    }

    private android.animation.ValueAnimator stagedAnim;

    /** The tray opens smoothly (height + fade) instead of popping in. */
    private void expandStaged() {
        if (stagedAnim != null) stagedAnim.cancel();
        stagedScroll.animate().cancel();
        View parent = (View) stagedScroll.getParent();
        int w = parent != null && parent.getWidth() > 0 ? parent.getWidth()
                : getResources().getDisplayMetrics().widthPixels;
        stagedScroll.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int target = stagedScroll.getMeasuredHeight();
        final android.view.ViewGroup.LayoutParams lp = stagedScroll.getLayoutParams();
        if (target <= 0) {
            stagedScroll.setAlpha(1f);
            stagedScroll.setVisibility(View.VISIBLE);
            return;
        }
        lp.height = 0;
        stagedScroll.setAlpha(0f);
        stagedScroll.setVisibility(View.VISIBLE);
        stagedAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        stagedAnim.setDuration(340);
        stagedAnim.setInterpolator(OPEN_EASE);
        stagedAnim.addUpdateListener(an -> {
            float f = (float) an.getAnimatedValue();
            lp.height = Math.max(1, (int) (target * f));
            stagedScroll.setAlpha(Math.min(1f, f * 1.8f));
            stagedScroll.setLayoutParams(lp);
        });
        stagedAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                stagedScroll.setAlpha(1f);
                stagedScroll.setLayoutParams(lp);
            }
        });
        stagedAnim.start();
    }

    /** Sends the waiting files. The message travels with the first file. */
    private void sendStaged(String caption) {
        if (!online) {
            Toast.makeText(this, "Not connected", Toast.LENGTH_SHORT).show();
            return;
        }
        List<Staged> list = new ArrayList<>(staged);
        for (int i = 0; i < list.size(); i++) {
            nm.sendFile(dev, list.get(i).uri, false, i == 0 ? caption : null);
        }
        staged.clear();
        refreshStaged();
        etMsg.setText("");
    }

    // ---------------------------------------------------------------- selection mode

    private void toggleSelect(MessageEntity m) {
        // a block of pictures / videos is one bubble: it is ticked / unticked as a whole
        List<Long> block = adapter.blockIds(m.id);
        if (sel.contains(m.id)) sel.removeAll(block);
        else sel.addAll(block);
        if (!sel.isEmpty()) hideKeyboard();
        updateSelectionUi();
    }

    private void clearSelection() {
        sel.clear();
        updateSelectionUi();
    }

    private void updateSelectionUi() {
        boolean on = !sel.isEmpty();
        if (on != selUiOn) {
            selUiOn = on;
            crossfade(on ? selectBar : headerBar, on ? headerBar : selectBar);
        }
        tvSelCount.setText(String.valueOf(sel.size()));
        // copy is for text messages only: hidden when nothing selected is text
        boolean anyText = false;
        if (on) for (MessageEntity m : selectedMessages()) if (m.type == MessageEntity.TEXT) { anyText = true; break; }
        findViewById(R.id.btnSelCopy).setVisibility(anyText ? View.VISIBLE : View.GONE);
        adapter.setSelection(on, sel);
        updateBack();
    }

    /** Soft swap of the two top bars (fade + tiny slide). */
    private void crossfade(View in, View out) {
        float d = Util.dp(this, 6);
        in.animate().cancel();
        out.animate().cancel();
        in.setAlpha(0f);
        in.setTranslationY(-d);
        in.setVisibility(View.VISIBLE);
        in.animate().alpha(1f).translationY(0f).setDuration(220).setListener(null).start();
        out.animate().alpha(0f).translationY(d).setDuration(150)
                .withEndAction(() -> {
                    out.setVisibility(View.GONE);
                    out.setAlpha(1f);
                    out.setTranslationY(0f);
                }).start();
    }

    private void updateBack() {
        backCb.setEnabled(!sel.isEmpty() || attachOpen || emojiPicker.getVisibility() == View.VISIBLE);
    }

    private List<MessageEntity> selectedMessages() {
        List<MessageEntity> l = new ArrayList<>();
        for (MessageEntity m : adapter.getCurrentList()) if (sel.contains(m.id)) l.add(m);
        return l;
    }

    private void copySelected() {
        StringBuilder sb = new StringBuilder();
        for (MessageEntity m : selectedMessages()) {
            if (m.type != MessageEntity.TEXT) continue;      // files / pictures / videos are never copied
            if (sb.length() > 0) sb.append('\n');
            sb.append(m.text);
        }
        if (sb.length() == 0) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("QuickChat", sb.toString()));
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
        clearSelection();
    }

    private void deleteSelected() {
        List<MessageEntity> list = selectedMessages();
        if (list.isEmpty()) return;
        confirmDelete(list, false);
    }

    private void clearChat() {
        AppDb.IO.execute(() -> {
            List<MessageEntity> all = db.messages().allFor(dev);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (all.isEmpty()) {
                    Toast.makeText(this, "Chat is already empty", Toast.LENGTH_SHORT).show();
                    return;
                }
                confirmDelete(all, true);
            });
        });
    }

    /** A file we may remove from the phone: received files and my own voice notes. */
    static boolean fileOnPhone(MessageEntity m) {
        if (m.type == MessageEntity.FOLDER)   // a received folder can be deleted even if it stopped half way
            return m.incoming && m.status != MessageEntity.IN_PROGRESS && m.uri != null;
        return m.type != MessageEntity.TEXT && m.status == MessageEntity.DONE && m.uri != null
                && (m.incoming || m.type == MessageEntity.VOICE);
    }

    /**
     * Asks before deleting. When files are part of it, a checkbox (on the left) asks whether the
     * file should also be removed from the phone storage.
     */
    private void confirmDelete(List<MessageEntity> msgs, boolean clearAll) {
        int files = 0;
        for (MessageEntity m : msgs) if (fileOnPhone(m)) files++;
        final int fileCount = files;

        View v = getLayoutInflater().inflate(R.layout.dialog_delete, null);
        TextView info = v.findViewById(R.id.tvDeleteInfo);
        android.widget.CheckBox cb = v.findViewById(R.id.cbDeleteFile);
        info.setText(clearAll ? "All messages of this chat will be removed from this phone."
                : "Removed from this phone only.");
        if (fileCount > 0) {
            cb.setVisibility(View.VISIBLE);
            cb.setText(fileCount == 1 ? "Also delete the file from phone storage"
                    : "Also delete " + fileCount + " files from phone storage");
            cb.setChecked(false);
        }
        String title = clearAll ? "Clear chat?"
                : msgs.size() == 1 ? "Delete message?" : "Delete " + msgs.size() + " messages?";
        new MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setView(v)
                .setPositiveButton(clearAll ? "Clear" : "Delete", (d, w) -> {
                    boolean delFiles = fileCount > 0 && cb.isChecked();
                    clearSelection();
                    deleteMessages(msgs, clearAll, delFiles);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteMessages(List<MessageEntity> msgs, boolean clearAll, boolean delFiles) {
        final Context app = getApplicationContext();
        AppDb.IO.execute(() -> {
            List<Long> ids = new ArrayList<>(msgs.size());
            for (MessageEntity m : msgs) {
                ids.add(m.id);
                if (m.status == MessageEntity.IN_PROGRESS && m.type == MessageEntity.FOLDER) nm.cancelFolder(m.uid);
                else if (m.status == MessageEntity.IN_PROGRESS && m.payloadId != 0) nm.cancelTransfer(m.payloadId);
                if (m.thumb != null) //noinspection ResultOfMethodCallIgnored
                    new File(m.thumb).delete();
                if (delFiles && fileOnPhone(m)) {
                    if (m.type == MessageEntity.FOLDER) Storage.deleteFolder(app, m.uri);
                    else Storage.deleteFile(app, m.uri);
                }
            }
            if (clearAll) {
                db.messages().deleteFor(dev);
            } else {
                // SQLite allows a limited number of ids per query - delete in chunks
                for (int i = 0; i < ids.size(); i += 400) {
                    db.messages().deleteIds(ids.subList(i, Math.min(ids.size(), i + 400)));
                }
            }
            MessageEntity last = db.messages().lastOf(dev);
            if (last != null) db.chats().setLast(dev, Util.preview(last), last.time, 0);
            else db.chats().setLast(dev, "", System.currentTimeMillis(), 0);
        });
    }

    private void showSelectMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.inflate(R.menu.select_menu);
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.action_select_all) {
                for (MessageEntity m : adapter.getCurrentList()) sel.add(m.id);
                updateSelectionUi();
            }
            return true;
        });
        pm.show();
    }

    // ---------------------------------------------------------------- keyboard / emoji

    private void hideKeyboard() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(etMsg.getWindowToken(), 0);
    }

    private void showKeyboard() {
        etMsg.requestFocus();
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(etMsg, InputMethodManager.SHOW_IMPLICIT);
    }

    // ---------------------------------------------------------------- "+" panel

    private static final android.view.animation.Interpolator OPEN_EASE =
            new android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f);     // smooth, no bounce
    private static final android.view.animation.Interpolator CLOSE_EASE =
            new android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f);

    private void addAttachOption(android.widget.LinearLayout row, int icon, String label, Runnable action) {
        View o = getLayoutInflater().inflate(R.layout.item_attach_option, row, false);
        ((ImageView) o.findViewById(R.id.optIcon)).setImageResource(icon);
        ((TextView) o.findViewById(R.id.optLabel)).setText(label);
        o.setOnClickListener(v -> {
            closeAttach(true);
            action.run();
        });
        row.addView(o);
    }

    /** Measures the keyboard from the visible part of the window (works with every keyboard). */
    private void trackKeyboard(View decor) {
        android.graphics.Rect r = new android.graphics.Rect();
        decor.getWindowVisibleDisplayFrame(r);
        int gap = Math.max(0, decor.getHeight() - r.bottom);
        if (gap < kbMin) kbMin = gap;
        int kb = gap - kbMin;
        boolean wasOpen = kbNow > 0;
        kbNow = kb > Util.dp(this, 100) ? kb : 0;
        // saved once it has settled (the keyboard slides in over a few frames)
        handler.removeCallbacks(saveKb);
        if (kbNow > 0) handler.postDelayed(saveKb, 400);

        if (kbNow > 0 && !wasOpen && attachOpen) {
            // keyboard came up while the panel is open: the panel leaves in the same frame (the keyboard
            // covers its place), so the chat does not jump
            closeAttach(false);
            skipThisFrame(decor);
        } else if (kbNow == 0 && attachWaitKb) {
            // keyboard is gone: the panel takes its place in the same frame
            showAttachNow();
            skipThisFrame(decor);
        }
    }

    /** The frame that was just laid out is not drawn: the next one already has the panel change in it. */
    private void skipThisFrame(View decor) {
        decor.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                decor.getViewTreeObserver().removeOnPreDrawListener(this);
                return false;
            }
        });
    }

    /** Height of the panel: the keyboard's height (last one seen when no keyboard is open). */
    private int attachHeight() {
        int h = kbNow > 0 ? kbNow : Prefs.kbHeight(this);
        if (h <= 0) h = Util.dp(this, 290);
        return Math.max(Util.dp(this, 200), Math.min(h, Util.dp(this, 460)));
    }

    /** + <-> filled x: the old icon turns away and fades, the new one turns in. */
    private void setAttachIcon(boolean open) {
        if (open == attachIconOpen) return;
        attachIconOpen = open;
        btnAttach.animate().cancel();
        btnAttach.animate().rotation(open ? 90f : -90f).alpha(0f).setDuration(110)
                .setInterpolator(new android.view.animation.AccelerateInterpolator())
                .withEndAction(() -> {
                    btnAttach.setImageResource(open ? R.drawable.ic_cancel_filled : R.drawable.ic_add);
                    btnAttach.setImageTintList(android.content.res.ColorStateList.valueOf(MaterialColors.getColor(btnAttach,
                            open ? com.google.android.material.R.attr.colorOnSurface
                                    : com.google.android.material.R.attr.colorOnSurfaceVariant)));
                    btnAttach.setRotation(open ? -90f : 90f);
                    btnAttach.animate().rotation(0f).alpha(1f).setDuration(220).setInterpolator(OPEN_EASE).start();
                }).start();
    }

    private void cancelAttachAnim() {
        if (attachAnim != null) {
            attachAnim.removeAllListeners();
            attachAnim.cancel();
            attachAnim = null;
        }
    }

    private void openAttach() {
        if (attachOpen || !online) return;
        attachOpen = true;
        if (emojiPicker.getVisibility() == View.VISIBLE) emojiPicker.setVisibility(View.GONE);
        attachH = attachHeight();
        setAttachIcon(true);
        cancelAttachAnim();
        if (kbNow > 0) {
            // keyboard goes down first, the panel appears in its place when it is gone (no jump)
            attachWaitKb = true;
            hideKeyboard();
            handler.postDelayed(() -> {
                if (attachWaitKb) showAttachNow();    // safety: keyboard did not report
            }, 600);
        } else {
            final android.view.ViewGroup.LayoutParams lp = attachPanel.getLayoutParams();
            lp.height = 0;
            attachPanel.setLayoutParams(lp);
            attachPanel.setVisibility(View.VISIBLE);
            animateAttachTo(attachH, 380, OPEN_EASE);
        }
        updateBack();
    }

    private void showAttachNow() {
        attachWaitKb = false;
        if (!attachOpen) return;
        android.view.ViewGroup.LayoutParams lp = attachPanel.getLayoutParams();
        lp.height = attachH;
        attachPanel.setLayoutParams(lp);
        attachPanel.setVisibility(View.VISIBLE);
    }

    /** Height of the panel glides to [to]; at 0 the panel is hidden. */
    private void animateAttachTo(int to, long ms, android.view.animation.Interpolator ease) {
        cancelAttachAnim();
        final android.view.ViewGroup.LayoutParams lp = attachPanel.getLayoutParams();
        attachAnim = android.animation.ValueAnimator.ofInt(attachPanel.getHeight(), to);
        attachAnim.setDuration(ms);
        attachAnim.setInterpolator(ease);
        attachAnim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            attachPanel.setLayoutParams(lp);
        });
        attachAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(android.animation.Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                if (cancelled) return;
                attachAnim = null;
                if (to == 0) attachPanel.setVisibility(View.GONE);
            }
        });
        attachAnim.start();
    }

    private void closeAttach(boolean animate) {
        if (!attachOpen && attachPanel.getVisibility() != View.VISIBLE) return;
        attachOpen = false;
        attachWaitKb = false;
        setAttachIcon(false);
        cancelAttachAnim();
        if (!animate || attachPanel.getHeight() == 0) {
            android.view.ViewGroup.LayoutParams lp = attachPanel.getLayoutParams();
            lp.height = 0;
            attachPanel.setLayoutParams(lp);
            attachPanel.setVisibility(View.GONE);
        } else {
            animateAttachTo(0, 280, CLOSE_EASE);
        }
        updateBack();
    }

    /** Swipe down on the panel: it follows the finger; far / fast enough = it closes, else it springs back smoothly. */
    private void onAttachDrag(float dy) {
        if (!attachOpen) return;
        cancelAttachAnim();
        android.view.ViewGroup.LayoutParams lp = attachPanel.getLayoutParams();
        lp.height = Math.max(0, attachH - (int) dy);
        attachPanel.setLayoutParams(lp);
    }

    private void onAttachRelease(float dy, float vy) {
        if (!attachOpen) return;
        // any clear swipe down closes it: it carries on from where the finger left it, as fast as the swipe was
        if (dy > Util.dp(this, 40) || vy > 700f) {
            attachOpen = false;
            attachWaitKb = false;
            setAttachIcon(false);
            int left = attachPanel.getHeight();
            long ms = (long) Math.max(140, Math.min(260, left * 1000f / Math.max(vy, 1800f)));
            animateAttachTo(0, ms, new android.view.animation.DecelerateInterpolator(1.3f));
            updateBack();
        } else {
            animateAttachTo(attachH, 220, OPEN_EASE);
        }
    }

    private void hideEmoji() {
        if (emojiPicker.getVisibility() == View.VISIBLE) {
            emojiPicker.setVisibility(View.GONE);
            updateBack();
        }
    }

    // ---------------------------------------------------------------- voice playback

    /** Play / pause. Pausing keeps the position, tapping again carries on from there. */
    private void toggleVoice(MessageEntity m) {
        if (m.status != MessageEntity.DONE || m.uri == null) return;
        if (player != null && playingId == m.id) {
            try {
                if (player.isPlaying()) {
                    player.pause();
                    handler.removeCallbacks(voiceTick);
                } else {
                    player.start();
                    handler.post(voiceTick);
                }
            } catch (Exception e) {
                stopPlayback();
                return;
            }
            pushVoice(-1);
            return;
        }
        startVoice(m, 0);
    }

    /** The progress bar was dragged / tapped. */
    private void seekVoice(MessageEntity m, int ms) {
        if (player != null && playingId == m.id) {
            try {
                player.seekTo(ms);
            } catch (Exception ignored) {
            }
            pushVoice(ms);
        } else {
            startVoice(m, ms);
        }
    }

    private void startVoice(MessageEntity m, int fromMs) {
        stopPlayback();
        if (!Thumbs.available(this, m.uri)) {
            Toast.makeText(this, "Voice message not available", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            player.setDataSource(this, Uri.parse(m.uri));
            player.prepare();
            if (fromMs > 0) player.seekTo(fromMs);
            player.start();
            playingId = m.id;
            player.setOnCompletionListener(mp -> stopPlayback());
            pushVoice(fromMs > 0 ? fromMs : -1);
            handler.removeCallbacks(voiceTick);
            handler.post(voiceTick);
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't play the voice message", Toast.LENGTH_SHORT).show();
            stopPlayback();
        }
    }

    /** Sends the player's state to the bubble (position -1 = ask the player). */
    private void pushVoice(int posOverride) {
        if (player == null || playingId < 0) return;
        try {
            int dur = player.getDuration();
            int pos = posOverride >= 0 ? posOverride : player.getCurrentPosition();
            adapter.setVoiceState(playingId, player.isPlaying(), Math.min(pos, dur), dur);
        } catch (Exception ignored) {
        }
    }

    private final Runnable voiceTick = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            try {
                if (player.isPlaying()) {
                    pushVoice(-1);
                    handler.postDelayed(this, 80);
                }
            } catch (Exception ignored) {
            }
        }
    };

    private void stopPlayback() {
        handler.removeCallbacks(voiceTick);
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
        playingId = -1;
        if (adapter != null) adapter.setVoiceState(-1, false, 0, 0);
    }

    // ---------------------------------------------------------------- voice recording

    private void startRecording() {
        if (!online) return;
        try {
            File dir = new File(getFilesDir(), "voice");
            dir.mkdirs();
            recFile = new File(dir, "voice_" + System.currentTimeMillis() + ".m4a");
            recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(64000);
            recorder.setAudioSamplingRate(44100);
            recorder.setOutputFile(recFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            recStart = System.currentTimeMillis();
            inputBar.setVisibility(View.GONE);
            recBar.setVisibility(View.VISIBLE);
            handler.post(tick);
        } catch (Exception e) {
            Toast.makeText(this, "Couldn't start recording", Toast.LENGTH_SHORT).show();
            releaseRecorder();
        }
    }

    private void stopRecording(boolean send) {
        handler.removeCallbacks(tick);
        boolean ok = send && online && (System.currentTimeMillis() - recStart) > 700;
        try {
            if (recorder != null) recorder.stop();
        } catch (RuntimeException e) {
            ok = false;
        }
        releaseRecorder();
        inputBar.setVisibility(View.VISIBLE);
        recBar.setVisibility(View.GONE);
        if (recFile != null) {
            if (ok) nm.sendFile(dev, Uri.fromFile(recFile), true);
            else recFile.delete();
        }
        recFile = null;
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try {
                recorder.release();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        getWindow().setStatusBarColor(Util.bgColor(this));
        if (dev == null) return;
        nm.activeChat = dev;
        nm.ensureFastLink(dev);          // Wi-Fi Direct starts the moment the chat opens
        nm.cancelNotification(dev);
        AppDb.IO.execute(() -> db.chats().clearUnread(dev));
        nm.markRead(dev);      // the other phone's ticks turn "read"
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (player != null) {
            try {
                if (player.isPlaying()) player.pause();
            } catch (Exception ignored) {
            }
            handler.removeCallbacks(voiceTick);
            pushVoice(-1);
        }
        if (nm != null) nm.activeChat = null;
        if (dev != null) AppDb.IO.execute(() -> db.chats().clearUnread(dev));
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(tick);
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (Exception ignored) {
            }
            releaseRecorder();
            if (recFile != null) recFile.delete();
        }
        stopPlayback();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- drag & drop

    private View dropOverlay, dropScrim, dropCard, dropIconBg;
    private ImageView ivDropIcon;
    private TextView tvDropTitle, tvDropSub;
    private boolean dropShown, dropActive;
    private android.animation.ObjectAnimator dropFloat;
    private android.animation.ValueAnimator dropTint;
    private int dropFromIndex = -1;      // >= 0 while freshly dropped cards wait for their flying copy

    private static final android.view.animation.Interpolator FLY_EASE =
            new android.view.animation.PathInterpolator(0.3f, 0f, 0f, 1f);

    private float dpf(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private int themeColor(View v, int attr) {
        return MaterialColors.getColor(v, attr);
    }

    private void setupDragAndDrop() {
        dropOverlay = findViewById(R.id.dropOverlay);
        dropScrim = findViewById(R.id.dropScrim);
        dropCard = findViewById(R.id.dropCard);
        dropIconBg = findViewById(R.id.dropIconBg);
        ivDropIcon = findViewById(R.id.ivDropIcon);
        tvDropTitle = findViewById(R.id.tvDropTitle);
        tvDropSub = findViewById(R.id.tvDropSub);

        View root = findViewById(R.id.chatRoot);
        if (root == null || dropOverlay == null || dropCard == null) return;

        root.setOnDragListener((v, event) -> {
            switch (event.getAction()) {
                case DragEvent.ACTION_DRAG_STARTED:
                    if (event.getClipDescription() == null) return false;
                    showDropOverlay();
                    return true;

                case DragEvent.ACTION_DRAG_ENTERED:
                case DragEvent.ACTION_DRAG_LOCATION:
                    trackDrag(event.getX(), event.getY());
                    return true;

                case DragEvent.ACTION_DRAG_EXITED:
                    setDropActive(false);
                    dropIconBg.animate().translationX(0f).translationY(0f).setDuration(200)
                            .setInterpolator(CLOSE_EASE).start();
                    return true;

                case DragEvent.ACTION_DROP: {
                    if (!online) {
                        hideDropOverlay(false);
                        Toast.makeText(this, "Not connected - can't add files now", Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    float fx = event.getX(), fy = event.getY();
                    ClipData clipData = event.getClipData();
                    List<Uri> uris = new ArrayList<>();       // files (dropped folders are ignored)
                    if (clipData != null && clipData.getItemCount() > 0) {
                        try {
                            requestDragAndDropPermissions(event);
                        } catch (Exception ignored) {
                        }
                        for (int i = 0; i < clipData.getItemCount(); i++) {
                            Uri uri = clipData.getItemAt(i).getUri();
                            if (uri == null) continue;
                            if (!isDirUri(uri)) uris.add(uri);
                        }
                    }
                    hideDropOverlay(!uris.isEmpty());
                    if (!uris.isEmpty()) {
                        int before = staged.size();
                        dropFromIndex = before;
                        stage(uris, true, false);
                        dropFromIndex = -1;
                        int added = staged.size() - before;
                        if (added > 0) flyIn(before, added, fx, fy);
                    }
                    return true;
                }

                case DragEvent.ACTION_DRAG_ENDED:
                    hideDropOverlay(false);
                    return true;
            }
            return false;
        });
    }

    /** A dropped item that is a folder (document-provider directory): folders are not accepted by drag and drop. */
    private boolean isDirUri(Uri u) {
        try {
            String dir = android.provider.DocumentsContract.Document.MIME_TYPE_DIR;
            if (android.provider.DocumentsContract.isTreeUri(u)
                    && !android.provider.DocumentsContract.isDocumentUri(this, u)) return true;
            if (android.provider.DocumentsContract.isDocumentUri(this, u)) {
                try (android.database.Cursor c = getContentResolver().query(u,
                        new String[]{android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
                    if (c != null && c.moveToFirst() && !c.isNull(0)) return dir.equals(c.getString(0));
                }
            }
            return dir.equals(getContentResolver().getType(u));
        } catch (Exception e) {
            return false;
        }
    }

    private void showDropOverlay() {
        if (dropShown) return;
        dropShown = true;
        dropOverlay.animate().cancel();
        dropScrim.animate().cancel();
        dropCard.animate().cancel();
        dropOverlay.setVisibility(View.VISIBLE);

        // reset to the idle look
        dropActive = false;
        tvDropTitle.setText(online ? "Drop files here" : "Not connected");
        tvDropSub.setText(online ? "Add to chat" : "Can't add files right now");
        dropIconBg.setAlpha(online ? 1f : 0.45f);
        if (dropTint != null) dropTint.cancel();
        tintDropIcon(0f);
        dropIconBg.animate().cancel();
        dropIconBg.setTranslationX(0f);
        dropIconBg.setTranslationY(0f);

        dropScrim.animate().alpha(0.88f).setDuration(260).setInterpolator(CLOSE_EASE).start();

        dropCard.setAlpha(0f);
        dropCard.setScaleX(0.9f);
        dropCard.setScaleY(0.9f);
        dropCard.setTranslationY(dpf(44));
        dropCard.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(380).setInterpolator(OPEN_EASE).start();

        // the file icon floats gently while waiting for the drop
        if (dropFloat != null) dropFloat.cancel();
        ivDropIcon.setTranslationY(0f);
        dropFloat = android.animation.ObjectAnimator.ofFloat(ivDropIcon, View.TRANSLATION_Y, 0f, -dpf(4));
        dropFloat.setDuration(900);
        dropFloat.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        dropFloat.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        dropFloat.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        dropFloat.start();
    }

    private void hideDropOverlay(boolean dropped) {
        if (!dropShown) return;
        dropShown = false;
        if (dropFloat != null) dropFloat.cancel();
        dropCard.animate().cancel();
        dropScrim.animate().cancel();
        dropCard.animate().alpha(0f).scaleX(dropped ? 0.82f : 0.94f).scaleY(dropped ? 0.82f : 0.94f)
                .translationY(dropped ? 0f : dpf(24))
                .setDuration(dropped ? 200 : 220).setInterpolator(CLOSE_EASE).start();
        dropScrim.animate().alpha(0f).setDuration(dropped ? 340 : 240).setInterpolator(CLOSE_EASE)
                .withEndAction(() -> {
                    if (!dropShown) dropOverlay.setVisibility(View.GONE);
                }).start();
    }

    /** Finger position: lights the card up when it is over it and pulls the icon a little toward the finger. */
    private void trackDrag(float x, float y) {
        if (!dropShown) return;
        float cx = dropOverlay.getWidth() / 2f, cy = dropOverlay.getHeight() / 2f;
        boolean inside = Math.abs(x - cx) <= dropCard.getWidth() / 2f + dpf(28)
                && Math.abs(y - cy) <= dropCard.getHeight() / 2f + dpf(28);
        setDropActive(inside);
        float max = dpf(8);
        float tx = Math.max(-max, Math.min(max, (x - cx) * 0.06f));
        float ty = Math.max(-max, Math.min(max, (y - cy) * 0.06f));
        dropIconBg.setTranslationX(dropIconBg.getTranslationX() + (tx - dropIconBg.getTranslationX()) * 0.3f);
        dropIconBg.setTranslationY(dropIconBg.getTranslationY() + (ty - dropIconBg.getTranslationY()) * 0.3f);
    }

    private void setDropActive(boolean on) {
        if (!online) return;                       // nothing to light up: dropping is not possible now
        if (dropActive == on) return;
        dropActive = on;
        tvDropTitle.setText(on ? "Release to add" : "Drop files here");
        dropCard.animate().scaleX(on ? 1.05f : 1f).scaleY(on ? 1.05f : 1f)
                .setDuration(240).setInterpolator(OPEN_EASE).start();
        if (dropTint != null) dropTint.cancel();
        final float from = dropTintFraction;
        dropTint = android.animation.ValueAnimator.ofFloat(from, on ? 1f : 0f);
        dropTint.setDuration(200);
        dropTint.addUpdateListener(an -> tintDropIcon((float) an.getAnimatedValue()));
        dropTint.start();
    }

    private float dropTintFraction;

    /** 0 = idle (primary container), 1 = active (solid primary). */
    private void tintDropIcon(float f) {
        dropTintFraction = f;
        android.animation.ArgbEvaluator ev = new android.animation.ArgbEvaluator();
        int bg = (int) ev.evaluate(f, themeColor(dropIconBg, com.google.android.material.R.attr.colorPrimaryContainer),
                themeColor(dropIconBg, com.google.android.material.R.attr.colorPrimary));
        int ic = (int) ev.evaluate(f, themeColor(dropIconBg, com.google.android.material.R.attr.colorOnPrimaryContainer),
                themeColor(dropIconBg, com.google.android.material.R.attr.colorOnPrimary));
        android.graphics.drawable.Drawable d = dropIconBg.getBackground();
        if (d != null) {
            d = d.mutate();
            if (d instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) d).setColor(bg);
            }
            dropIconBg.setBackground(d);
        }
        androidx.core.widget.ImageViewCompat.setImageTintList(ivDropIcon,
                android.content.res.ColorStateList.valueOf(ic));
    }

    // ---- the dropped file(s) fly from the finger into the tray and attach

    private void flyIn(final int from, final int count, final float fx, final float fy) {
        final android.view.ViewTreeObserver vto = stagedList.getViewTreeObserver();
        vto.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                android.view.ViewTreeObserver o = stagedList.getViewTreeObserver();
                if (o.isAlive()) o.removeOnPreDrawListener(this);
                startFly(from, count, fx, fy);
                return true;
            }
        });
        // safety net: whatever happens, the new cards never stay hidden
        stagedList.postDelayed(() -> revealStaged(from), 1600);
    }

    private void revealStaged(int from) {
        for (int i = from; i < stagedList.getChildCount(); i++) {
            View c = stagedList.getChildAt(i);
            if (c.getAlpha() < 1f && c.getAnimation() == null) c.animate().alpha(1f).setDuration(180).start();
        }
    }

    private void startFly(int from, int count, float fx, float fy) {
        android.view.ViewGroup root = findViewById(R.id.chatRoot);
        int n = Math.min(count, 4);
        int launched = 0;
        for (int k = 0; k < n; k++) {
            View target = stagedList.getChildAt(from + k);
            if (target == null || from + k >= staged.size()) continue;
            flyOne(root, target, staged.get(from + k), k, k == n - 1, from + n, fx, fy);
            launched++;
        }
        if (launched == 0) {
            revealStaged(from);
            showKeyboard();
        }
    }

    private void flyOne(final android.view.ViewGroup root, final View target, Staged st, int order,
                        final boolean last, final int restFrom, float fx, float fy) {
        final View ghost = getLayoutInflater().inflate(R.layout.item_staged, root, false);
        bindStaged(ghost, st);
        ghost.findViewById(R.id.stRemove).setVisibility(View.INVISIBLE);
        if (ghost instanceof android.view.ViewGroup) ((android.view.ViewGroup) ghost).setClipChildren(false);
        View card = ghost.findViewById(R.id.stCard);
        if (card instanceof com.google.android.material.card.MaterialCardView) {
            ((com.google.android.material.card.MaterialCardView) card).setCardElevation(dpf(10));
        }
        int w = target.getWidth(), h = target.getHeight();
        if (w <= 0 || h <= 0) {
            ghost.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            w = ghost.getMeasuredWidth();
            h = ghost.getMeasuredHeight();
        }
        final int gw = w, gh = h;
        ghost.setLayoutParams(new android.widget.FrameLayout.LayoutParams(gw, gh));
        ghost.setAlpha(0f);
        root.addView(ghost);

        final float sx = fx - gw / 2f, sy = fy - gh / 2f;
        final float arc = dpf(34);
        final int[] rl = new int[2], tl = new int[2], sl = new int[2];

        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(560);
        a.setStartDelay(order * 70L);
        a.setInterpolator(FLY_EASE);
        a.addUpdateListener(an -> {
            float p = (float) an.getAnimatedValue();
            if (target.getParent() == null) {       // the card was removed while flying
                an.cancel();
                return;
            }
            root.getLocationInWindow(rl);
            target.getLocationInWindow(tl);
            stagedScroll.getLocationInWindow(sl);
            float minX = sl[0] - rl[0];
            float maxX = Math.max(minX, minX + stagedScroll.getWidth() - gw);
            float tx = Math.max(minX, Math.min(maxX, tl[0] - rl[0]));   // live: the tray is still opening
            float ty = tl[1] - rl[1];
            ghost.setTranslationX(sx + (tx - sx) * p);
            ghost.setTranslationY(sy + (ty - sy) * p - (float) Math.sin(Math.PI * p) * arc);
            float sc = 1.1f + (1f - 1.1f) * p;
            ghost.setScaleX(sc);
            ghost.setScaleY(sc);
            ghost.setRotation(-7f * (1f - p));
            float in = Math.min(1f, p * 6f);
            float out = p > 0.82f ? 1f - (p - 0.82f) / 0.18f : 1f;
            ghost.setAlpha(Math.max(0f, in * out));
            target.setAlpha(p > 0.82f ? Math.min(1f, (p - 0.82f) / 0.18f) : 0f);
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                target.setAlpha(1f);
                root.removeView(ghost);
                if (last) {
                    revealStaged(restFrom);
                    showKeyboard();
                }
            }
        });
        a.start();
    }
}

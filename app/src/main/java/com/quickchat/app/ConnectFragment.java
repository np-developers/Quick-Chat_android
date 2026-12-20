package com.quickchat.app;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.DefaultItemAnimator;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.gms.common.api.ResolvableApiException;
import com.google.android.gms.location.LocationRequest;
import com.google.android.gms.location.LocationServices;
import com.google.android.gms.location.LocationSettingsRequest;
import com.google.android.gms.location.Priority;
import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Quick Share style connect screen.
 * One button ("Turn on Bluetooth"). Tapping it switches Bluetooth on with the small system dialog
 * (no Settings screen), asks for Location the same way if needed, and then the finding-devices
 * animation starts in the same card. Wi-Fi / hotspot / Wi-Fi Direct are switched on by Nearby
 * Connections itself (Google Play services) exactly like Quick Share - Android does not allow a
 * normal app to toggle them directly.
 */
public class ConnectFragment extends Fragment {
    private NearbyManager nm;
    private TextView tvMyName, tvVisible, tvStatus;
    private AvatarView tvAvatar, btnProfile;
    private View radar, scanGroup, btnQrShow, btnQrScan;
    private MaterialButton btnTurnOn, btnRescan;
    private MaterialSwitch swVisible;
    private PeerAdapter adapter;
    private boolean askedWifi = false;
    // ---- smooth UI state
    /** names from the Chats tab; the list is first shown after they are known, so a name never flips afterwards. */
    private boolean namesLoaded = false;
    private Map<String, String> nameMap = new HashMap<>();
    private Boolean lastReady = null;      // null = nothing drawn yet (first draw is not animated)
    private Boolean radarOn = null;
    /** After the tab is shown again the search restarts: for a moment the list / radar keep what was on screen. */
    private long holdUntil = 0;
    private List<Peer> shownPeers = null;
    private final Runnable afterHold = new Runnable() {
        @Override
        public void run() {
            holdUntil = 0;
            if (!isAdded()) return;
            pushList();
            render();
        }
    };
    private MaterialCardView cardNearby;
    private ValueAnimator cardAnim;
    // ---- share (files sent to QuickChat from another app's Share button): "Selected files" card on top
    private View cardShare, shareListWrap;
    private android.widget.LinearLayout shareList;
    private TextView tvShareSub, tvShareTitle, tvNearbyLabel;
    private View imgShareChevron;
    private boolean shareShown = false;
    private boolean shareExpanded = false;
    private int shareGen = -1;                 // which share the card is showing
    private boolean sharing = false;
    private ValueAnimator shareAnim;
    private final Runnable autoCollapse = () -> setShareExpanded(false, true);
    private String statusShown = null;
    private final Runnable statusSwap = new Runnable() {
        @Override
        public void run() {
            if (tvStatus == null) return;
            tvStatus.setText(statusShown);
            tvStatus.animate().alpha(1f).setDuration(180).start();
        }
    };
    /** true while the user's "Turn on ..." tap is being carried out (permissions -> Bluetooth -> location -> Wi-Fi -> scan). */
    private boolean userFlow = false;
    /** true once devices were found and the search was stopped - only Re-scan searches again. */
    private boolean scanDone = false;
    private boolean pausePending = false;
    /** true while the camera scanner is open: the search for the other phone keeps running meanwhile. */
    private boolean qrScanning = false;
    private final Runnable pauseTask = () -> {
        pausePending = false;
        if (!isAdded() || qrScanning) return;
        List<Peer> l = nm.peers.getValue();
        if (l != null && !l.isEmpty()) {
            scanDone = true;
            nm.pauseDiscovery();
            render();
        }
    };

    /** Bluetooth / Location switched on or off (from the quick settings, our dialog, anywhere). */
    private final BroadcastReceiver radioReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!isAdded() || isHidden()) return;
            if (isReady()) {
                if (userFlow) {
                    proceed();      // Bluetooth / location just came on: carry on (Wi-Fi step, then scan)
                } else if (!Boolean.TRUE.equals(nm.discovering.getValue())
                        && !Boolean.TRUE.equals(nm.starting.getValue())) {
                    startScan();
                }
            } else {
                cancelPause();
                scanDone = false;
                nm.stopDiscovery();
            }
            render();
        }
    };

    private final ActivityResultLauncher<String[]> permLauncher = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), r -> onPermissionResult());

    // "Don't allow" must NOT ask again straight away: only continue when the user said yes
    private final ActivityResultLauncher<Intent> btLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), r -> {
                if (!isAdded()) return;
                if (r.getResultCode() == Activity.RESULT_OK) {
                    // Bluetooth may need a moment to switch on - the radio receiver continues the flow then
                    if (isReady() || !PermissionHelper.bluetoothOff(requireContext())) proceed();
                } else {
                    userFlow = false;
                    render();
                }
            });

    private final ActivityResultLauncher<IntentSenderRequest> locationLauncher = registerForActivityResult(
            new ActivityResultContracts.StartIntentSenderForResult(), r -> {
                if (!isAdded()) return;
                if (r.getResultCode() == Activity.RESULT_OK) {
                    if (!PermissionHelper.locationOff(requireContext())) proceed();
                } else {
                    userFlow = false;
                    render();
                }
            });

    private final ActivityResultLauncher<Intent> wifiLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), r -> {
                if (isAdded()) startScan();
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle b) {
        return inflater.inflate(R.layout.fragment_connect, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        nm = NearbyManager.get();
        tvMyName = v.findViewById(R.id.tvMyName);
        tvVisible = v.findViewById(R.id.tvVisible);
        tvAvatar = v.findViewById(R.id.tvAvatar);
        btnProfile = v.findViewById(R.id.btnProfile);
        tvStatus = v.findViewById(R.id.tvStatus);
        radar = v.findViewById(R.id.radar);
        scanGroup = v.findViewById(R.id.scanGroup);
        btnTurnOn = v.findViewById(R.id.btnTurnOn);
        btnRescan = v.findViewById(R.id.btnRescan);
        swVisible = v.findViewById(R.id.swVisible);
        // cards get a soft tint of the theme colour (like Quick Share) instead of plain white
        int card = Util.cardColor(requireContext());
        ((MaterialCardView) v.findViewById(R.id.cardMe)).setCardBackgroundColor(card);
        if (Prefs.navStyle(requireContext()) == Prefs.NAV_CAPSULE) {
            // the capsule floats over the screen: leave room so the last item is not hidden behind it
            v.findViewById(R.id.scroll).setPadding(0, 0, 0, Util.dp(requireContext(), 84));
        }
        cardNearby = v.findViewById(R.id.cardNearby);
        cardNearby.setCardBackgroundColor(card);
        RecyclerView rv = v.findViewById(R.id.rvPeers);
        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        // rows fade in / out and glide to their new place; a changed row is rebound in place (no cross-fade pop)
        DefaultItemAnimator anim = new DefaultItemAnimator();
        anim.setSupportsChangeAnimations(false);
        anim.setAddDuration(280);
        anim.setRemoveDuration(200);
        anim.setMoveDuration(280);
        rv.setItemAnimator(anim);

        btnQrShow = v.findViewById(R.id.btnQrShow);
        btnQrScan = v.findViewById(R.id.btnQrScan);
        btnQrShow.setOnClickListener(x -> showQr());
        btnQrScan.setOnClickListener(x -> scanQr());
        // connected by scanning: open the chat straight away
        nm.qrOutgoing.observe(getViewLifecycleOwner(), dev -> {
            if (dev == null) return;
            nm.qrOutgoing.setValue(null);
            if (ShareHolder.active()) {
                sendSharedTo(dev);
                return;
            }
            Intent i = new Intent(requireContext(), ChatActivity.class);
            i.putExtra(ChatActivity.EXTRA_DEVICE, dev);
            startActivity(i);
        });
        btnProfile.setOnClickListener(x ->
                startActivity(new Intent(requireContext(), SettingsActivity.class)));

        v.findViewById(R.id.cardMe).setOnClickListener(x ->
                Util.prompt(requireContext(), "Show my device as", Prefs.myName(requireContext()), s -> {
                    Prefs.setMyName(requireContext(), s);
                    nm.restartAdvertising();
                    refreshName();
                }));

        swVisible.setChecked(Prefs.visible(requireContext()));
        swVisible.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setVisible(requireContext(), checked);
            refreshName();
            if (!PermissionHelper.hasEssential(requireContext())) return;
            if (checked) nm.startAdvertising();
            else nm.stopAdvertising();
        });

        btnTurnOn.setOnClickListener(x -> {
            askedWifi = false;
            userFlow = true;
            proceed();
        });
        btnRescan.setOnClickListener(x -> {
            askedWifi = false;
            scanDone = false;
            cancelPause();
            if (!isReady()) {
                userFlow = true;
                proceed();
                return;
            }
            nm.rescan();
            render();
        });

        adapter = new PeerAdapter((p, connected) -> {
            if (ShareHolder.active()) {
                // Share screen: a connected phone gets the files right away, any other one is connected
                // first - the chat then sends them by itself as soon as the link is up
                if (connected) {
                    sendSharedTo(p.deviceId);
                } else {
                    ShareHolder.setTarget(p.deviceId);
                    nm.requestConnection(p);
                }
            } else if (connected) {
                Intent i = new Intent(requireContext(), ChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_DEVICE, p.deviceId);
                startActivity(i);
            } else {
                nm.requestConnection(p);
            }
        });
        rv.setAdapter(adapter);

        // One list, one source: nm.peers holds the connected phones (-> "Connected") and the found ones
        // (-> "Others"). Scanning keeps running while this tab is open: a phone that refreshes / comes back
        // shows up again by itself, nobody has to tap Re-scan on the other phone.
        nm.peers.observe(getViewLifecycleOwner(), list -> {
            pushList();
            render();
        });
        // a device renamed in the Chats tab shows the same name here, live
        com.quickchat.app.data.AppDb.get(requireContext()).chats().all().observe(getViewLifecycleOwner(), chats -> {
            Map<String, String> m = new HashMap<>();
            if (chats != null) {
                for (com.quickchat.app.data.ChatEntity c : chats) {
                    if (c.name != null && !c.name.trim().isEmpty()) m.put(c.deviceId, c.name);
                }
            }
            nameMap = m;
            namesLoaded = true;
            pushList();
        });
        PeerPhotos.changed.observe(getViewLifecycleOwner(), t -> adapter.refreshPhotos());
        setupShare(v);
        nm.discovering.observe(getViewLifecycleOwner(), d -> render());
        nm.starting.observe(getViewLifecycleOwner(), d -> render());
        nm.error.observe(getViewLifecycleOwner(), e -> render());
        refreshName();
        render();
    }


    // ------------------------------------------------------------------ share

    private static final int SHARE_ROWS = 3;      // more files than this: "+N others"

    private void setupShare(View v) {
        cardShare = v.findViewById(R.id.cardShare);
        shareListWrap = v.findViewById(R.id.shareListWrap);
        shareList = v.findViewById(R.id.shareList);
        tvShareSub = v.findViewById(R.id.tvShareSub);
        tvShareTitle = v.findViewById(R.id.tvShareTitle);
        tvNearbyLabel = v.findViewById(R.id.tvNearbyLabel);
        imgShareChevron = v.findViewById(R.id.imgShareChevron);
        ((MaterialCardView) cardShare).setCardBackgroundColor(Util.cardColor(requireContext()));

        View.OnClickListener toggle = x -> {
            cardShare.removeCallbacks(autoCollapse);      // the user decides now: no automatic hide
            setShareExpanded(!shareExpanded, true);
        };
        v.findViewById(R.id.shareHeader).setOnClickListener(toggle);
        v.findViewById(R.id.btnShareToggle).setOnClickListener(toggle);
        // Clear files: the card goes away, the app stays open
        v.findViewById(R.id.btnClearFiles).setOnClickListener(x -> ShareHolder.clear(requireContext()));

        ShareHolder.changed.observe(getViewLifecycleOwner(), n -> onShareChanged());
        // name / photo changed in the Files app: redraw at once
        Prefs.profileChanged.observe(getViewLifecycleOwner(), n -> { if (isAdded()) refreshName(); });

        // the phone the user tapped is connected now: open its chat, which sends everything
        nm.connected.observe(getViewLifecycleOwner(), set -> {
            String t = ShareHolder.target();
            if (t != null && set != null && set.contains(t)) sendSharedTo(t);
        });
        onShareChanged();
    }

    /** A share arrived, changed or was cleared: the card appears, refreshes or folds away. */
    private void onShareChanged() {
        if (!isAdded() || cardShare == null) return;
        if (!ShareHolder.active()) {
            sharing = false;
            shareGen = -1;
            hideShareCard();
            return;
        }
        boolean fresh = ShareHolder.generation() != shareGen;
        shareGen = ShareHolder.generation();
        bindShare();
        if (fresh || !shareShown) showShareCard();
    }

    private void showShareCard() {
        shareShown = true;
        tvNearbyLabel.setText("Send to nearby devices");
        cardShare.animate().cancel();
        if (cardShare.getVisibility() != View.VISIBLE) {
            cardShare.setAlpha(0f);
            cardShare.setVisibility(View.VISIBLE);
        }
        cardShare.animate().alpha(1f).setDuration(260).setListener(null).start();
        // the list is open when the card appears, then folds away by itself (like Quick Share)
        cardShare.removeCallbacks(autoCollapse);
        shareExpanded = false;
        setShareExpanded(true, false);
        cardShare.postDelayed(autoCollapse, 1600);
    }

    private void hideShareCard() {
        if (!shareShown) return;
        shareShown = false;
        cardShare.removeCallbacks(autoCollapse);
        tvNearbyLabel.setText("Nearby devices");
        cardShare.animate().cancel();
        cardShare.animate().alpha(0f).setDuration(200).setListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator a) {
                if (!shareShown) cardShare.setVisibility(View.GONE);
            }
        }).start();
    }

    private void sendSharedTo(String deviceId) {
        if (sharing || !isAdded() || !ShareHolder.active()) return;
        sharing = true;
        Intent i = new Intent(requireContext(), ChatActivity.class);
        i.putExtra(ChatActivity.EXTRA_DEVICE, deviceId);
        i.putExtra(ChatActivity.EXTRA_SEND_SHARED, true);
        // the read grant of the shared files travels along (used while the private copy is not ready)
        java.util.List<ShareHolder.Item> items = new java.util.ArrayList<>();
        for (ShareHolder.Item x : ShareHolder.items()) if (x.path == null) items.add(x);   // real paths need no grant (and a file:// uri may not leave the app)
        if (!items.isEmpty()) {
            android.content.ClipData cd = android.content.ClipData.newRawUri("files", items.get(0).original);
            for (int k = 1; k < items.size(); k++) {
                cd.addItem(new android.content.ClipData.Item(items.get(k).original));
            }
            i.setClipData(cd);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        startActivity(i);
    }

    /** Summary line + up to 3 rows (+ "+N others" that opens the full list). Nothing scrolls inside the card. */
    private void bindShare() {
        if (shareList == null) return;
        java.util.List<ShareHolder.Item> items = ShareHolder.items();
        String text = ShareHolder.text();
        LayoutInflater li = LayoutInflater.from(requireContext());
        shareList.removeAllViews();
        if (items.isEmpty()) {
            tvShareTitle.setText("Selected text");
            tvShareSub.setText("Text");
            if (text != null) shareList.addView(ShareRows.text(li, shareList, text));
        } else {
            tvShareTitle.setText("Selected files");
            String cat = items.get(0).cat;
            boolean same = true;
            int folders = 0;
            for (ShareHolder.Item it : items) {
                if (!it.cat.equals(cat)) same = false;
                if (it.folder) folders++;
            }
            int n = items.size();
            String kind = folders == n ? (n == 1 ? "folder" : "folders")
                    : folders > 0 ? (n == 1 ? "item" : "items")
                    : !same ? (n == 1 ? "file" : "files")
                    : "Images".equals(cat) ? (n == 1 ? "image" : "images")
                    : "Videos".equals(cat) ? (n == 1 ? "video" : "videos")
                    : "Audio".equals(cat) ? (n == 1 ? "audio file" : "audio files")
                    : "APKs".equals(cat) ? (n == 1 ? "app" : "apps")
                    : (n == 1 ? "file" : "files");
            tvShareSub.setText(n + " " + kind);
            // 4 files would show "+1 other" in the place of one more row - show the 4th file instead
            int shown = n <= SHARE_ROWS + 1 ? n : SHARE_ROWS;
            for (int k = 0; k < shown; k++) shareList.addView(ShareRows.file(li, shareList, items.get(k)));
            if (n > shown) {
                View more = ShareRows.more(li, shareList, n - shown);
                more.setOnClickListener(x -> startActivity(new Intent(requireContext(), ShareFilesActivity.class)));
                shareList.addView(more);
            }
        }
        // an open list follows the new number of rows
        if (shareExpanded && shareAnim == null) {
            shareListWrap.post(() -> {
                if (!isAdded() || shareAnim != null || !shareExpanded) return;
                ViewGroup.LayoutParams lp = shareListWrap.getLayoutParams();
                lp.height = shareTargetHeight();
                shareListWrap.setLayoutParams(lp);
            });
        }
    }

    /** Full height of the rows - the card shows them all (at most 4 rows), it never scrolls. */
    private int shareTargetHeight() {
        int w = Math.max(cardShare.getWidth(), requireContext().getResources().getDisplayMetrics().widthPixels
                - Util.dp(requireContext(), 32)) - Util.dp(requireContext(), 24);
        shareList.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        return shareList.getMeasuredHeight() + Util.dp(requireContext(), 4);
    }

    /** Opens / folds the file list: the card grows and shrinks smoothly while the rows fade. */
    private void setShareExpanded(boolean open, boolean animate) {
        if (shareListWrap == null || !isAdded()) return;
        if (open == shareExpanded && animate) return;
        shareExpanded = open;
        if (shareAnim != null) {
            shareAnim.removeAllListeners();
            shareAnim.cancel();
            shareAnim = null;
        }
        final ViewGroup.LayoutParams lp = shareListWrap.getLayoutParams();
        final int from = shareListWrap.getVisibility() == View.VISIBLE ? shareListWrap.getHeight() : 0;
        final int to = open ? shareTargetHeight() : 0;
        if (open) shareListWrap.setVisibility(View.VISIBLE);
        if (!animate || cardShare.getWidth() == 0) {
            lp.height = to;
            shareListWrap.setLayoutParams(lp);
            shareListWrap.setAlpha(open ? 1f : 0f);
            shareListWrap.setVisibility(open ? View.VISIBLE : View.GONE);
            imgShareChevron.setRotation(open ? 180f : 0f);
            return;
        }
        imgShareChevron.animate().rotation(open ? 180f : 0f).setDuration(320)
                .setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f)).start();
        shareListWrap.animate().cancel();
        shareListWrap.animate().alpha(open ? 1f : 0f).setDuration(open ? 300 : 200)
                .setStartDelay(open ? 60 : 0).start();
        shareAnim = ValueAnimator.ofInt(from, to);
        shareAnim.setDuration(380);
        shareAnim.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        shareAnim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            shareListWrap.setLayoutParams(lp);
        });
        shareAnim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (cancelled) return;
                if (!open) shareListWrap.setVisibility(View.GONE);
                shareAnim = null;
            }
        });
        shareAnim.start();
    }

    // ------------------------------------------------------------------ smooth helpers

    private boolean holding() {
        return SystemClock.uptimeMillis() < holdUntil;
    }

    /** Tab shown again: the restart clears the found list for a moment - keep the old rows so the card does not jump. */
    private void startHold() {
        holdUntil = SystemClock.uptimeMillis() + 2000;
        if (tvStatus != null) {
            tvStatus.removeCallbacks(afterHold);
            tvStatus.postDelayed(afterHold, 2050);
        }
    }

    private void pushList() {
        if (adapter == null || !namesLoaded) return;
        List<Peer> now = nm.peers.getValue();
        if (holding() && shownPeers != null && now != null && now.size() < shownPeers.size()) {
            return;     // transient shrink caused by the restart; applied when the hold ends
        }
        shownPeers = now;
        adapter.submit(now, nameMap);
    }

    /** Fades [v] in / out. A view that is not needed any more is set GONE only after it has faded out. */
    private void fade(View v, boolean show) {
        v.animate().setListener(null).cancel();
        if (show) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setAlpha(0f);
                v.setVisibility(View.VISIBLE);
            }
            v.animate().alpha(1f).setDuration(240).start();
        } else if (v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(180).setListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator a) {
                    v.setVisibility(View.GONE);
                }
            }).start();
        }
    }


    /**
     * Re-scan / search stopped: the card grows or shrinks smoothly (height animation) while the radar
     * fades in / out, instead of the card jumping to its new size.
     */
    private void resizeCard(boolean showRadar) {
        if (cardNearby == null || cardNearby.getWidth() == 0 || cardNearby.getHeight() == 0) {
            fade(radar, showRadar);
            return;
        }
        if (cardAnim != null) {
            cardAnim.removeAllListeners();
            cardAnim.cancel();
            cardAnim = null;
        }
        final int from = cardNearby.getHeight();
        radar.animate().setListener(null).cancel();
        // target height: measure the card with the radar in its final state
        final int oldVis = radar.getVisibility();
        radar.setVisibility(showRadar ? View.VISIBLE : View.GONE);
        cardNearby.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        cardNearby.measure(View.MeasureSpec.makeMeasureSpec(cardNearby.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int to = cardNearby.getMeasuredHeight();
        // the radar stays in the layout during the animation; it is removed at the end when hiding
        radar.setVisibility(View.VISIBLE);
        if (showRadar && oldVis != View.VISIBLE) radar.setAlpha(0f);
        radar.animate().alpha(showRadar ? 1f : 0f).setDuration(showRadar ? 320 : 200)
                .setStartDelay(showRadar ? 120 : 0).start();
        if (from == to) {
            if (!showRadar) radar.setVisibility(View.GONE);
            return;
        }
        final ViewGroup.LayoutParams lp = cardNearby.getLayoutParams();
        lp.height = from;
        cardNearby.setLayoutParams(lp);
        cardAnim = ValueAnimator.ofInt(from, to);
        cardAnim.setDuration(380);
        cardAnim.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));   // soft "emphasized decelerate"
        cardAnim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            cardNearby.setLayoutParams(lp);
        });
        cardAnim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (cancelled) return;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                cardNearby.setLayoutParams(lp);
                if (!showRadar) radar.setVisibility(View.GONE);
                cardAnim = null;
            }
        });
        cardAnim.start();
    }

    /** [v] was just made visible (GONE -> VISIBLE): fade it in instead of popping. */
    private void appear(View v) {
        v.animate().setListener(null).cancel();
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(250).start();
    }

    /** Status line: the old text fades out, the new one fades in (only when the text really changes). */
    private void setStatus(String t) {
        if (t.equals(statusShown)) return;
        boolean first = statusShown == null;
        statusShown = t;
        tvStatus.removeCallbacks(statusSwap);
        if (first) {
            tvStatus.setText(t);
            return;
        }
        tvStatus.animate().alpha(0f).setDuration(120).start();
        tvStatus.postDelayed(statusSwap, 120);
    }

    /** The QR buttons look and behave disabled until Bluetooth / location / permissions are all on. */
    private void setQrEnabled(boolean on) {
        float a = on ? 1f : 0.38f;
        for (View b : new View[]{btnQrShow, btnQrScan}) {
            b.setEnabled(on);
            if (b.getAlpha() != a) b.animate().alpha(a).setDuration(200).start();
        }
    }

    // ------------------------------------------------------------------ state

    private boolean isReady() {
        Context c = getContext();
        return c != null && PermissionHelper.hasEssential(c)
                && PermissionHelper.radioProblem(c) == PermissionHelper.OK;
    }

    /**
     * One tap does everything, like Quick Share: permissions (only if they were never granted)
     * -> Bluetooth -> location -> Wi-Fi -> start searching. Every step is skipped when it is
     * already done, and a "No" from the user stops the flow instead of asking again.
     */
    private void proceed() {
        if (!isAdded()) return;
        Context c = requireContext();
        if (!PermissionHelper.hasEssential(c)) {
            permLauncher.launch(PermissionHelper.toRequest());
            return;
        }
        if (PermissionHelper.bluetoothOff(c)) {
            try {
                btLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            } catch (Exception e) {
                userFlow = false;
                startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            }
            return;
        }
        if (PermissionHelper.locationOff(c)) {
            requestLocation();
            return;
        }
        if (userFlow && PermissionHelper.wifiOff(c) && !askedWifi) {
            userFlow = false;
            askedWifi = true;
            // Android only lets the system (not apps) flip Wi-Fi silently: this is the small one-tap panel
            try {
                wifiLauncher.launch(new Intent(Build.VERSION.SDK_INT >= 30
                        ? Settings.Panel.ACTION_WIFI : Settings.Panel.ACTION_INTERNET_CONNECTIVITY));
                return;
            } catch (Exception ignored) {
            }
        }
        userFlow = false;
        startScan();
    }

    /** Result of the runtime permission dialog (shown only when a permission is missing). */
    private void onPermissionResult() {
        if (!isAdded()) return;
        Context c = requireContext();
        if (PermissionHelper.hasEssential(c)) {
            proceed();
            return;
        }
        userFlow = false;
        boolean blocked = false;   // denied with "don't ask again"
        for (String p : PermissionHelper.essential()) {
            if (ContextCompat.checkSelfPermission(c, p) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && !shouldShowRequestPermissionRationale(p)) {
                blocked = true;
                break;
            }
        }
        if (blocked) {
            new MaterialAlertDialogBuilder(c)
                    .setTitle("Permission needed")
                    .setMessage("QuickChat needs the Nearby devices and Location permissions to find phones around you. "
                            + "Turn them on in App settings.")
                    .setPositiveButton("Open settings", (d, w) -> startActivity(
                            new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.fromParts("package", c.getPackageName(), null))))
                    .setNegativeButton("Not now", null)
                    .show();
        } else {
            Toast.makeText(c, "These permissions are needed to find nearby devices", Toast.LENGTH_SHORT).show();
        }
        render();
    }

    /** Google's "turn on device location" dialog - switches it on without leaving the app. */
    private void requestLocation() {
        LocationRequest req = new LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 10000L).build();
        LocationSettingsRequest lsr = new LocationSettingsRequest.Builder()
                .addLocationRequest(req).setAlwaysShow(true).build();
        LocationServices.getSettingsClient(requireActivity()).checkLocationSettings(lsr)
                .addOnSuccessListener(r -> {
                    if (!isAdded()) return;
                    if (!PermissionHelper.locationOff(requireContext())) proceed();
                    else render();
                })
                .addOnFailureListener(e -> {
                    if (!isAdded()) return;
                    if (e instanceof ResolvableApiException) {
                        try {
                            locationLauncher.launch(new IntentSenderRequest.Builder(
                                    ((ResolvableApiException) e).getResolution()).build());
                            return;
                        } catch (Exception ignored) {
                        }
                    }
                    userFlow = false;
                    startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                });
    }

    private void cancelPause() {
        pausePending = false;
        if (radar != null) radar.removeCallbacks(pauseTask);
    }

    private void startScan() {
        if (!isAdded() || isHidden() || !isReady()) {
            render();
            return;
        }
        // advertise first, scan a moment later - some phones fail when both start together
        if (Prefs.visible(requireContext())) nm.startAdvertising();
        radar.postDelayed(() -> {
            if (isAdded() && !isHidden() && isReady()) nm.startDiscovery();
        }, 400);
        render();
    }

    // ------------------------------------------------------------------ QR

    /** Bluetooth / permissions must be on so the other phone can find us: same one-tap flow as "Turn on Bluetooth". */
    private void showQr() {
        if (!isAdded()) return;
        if (!isReady()) {
            userFlow = true;
            proceed();
            Toast.makeText(requireContext(), "Turn on Bluetooth and location, then tap the QR button again",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (nm.hotspotBlocked()) return;
        QrSheet.show(requireActivity());
    }

    private void scanQr() {
        if (!isAdded()) return;
        // Start looking for the other phone BEFORE the camera opens - by the time the code is read it is
        // usually found already, so the connection starts at once instead of after a fresh search.
        if (nm.hotspotBlocked()) return;
        qrScanning = true;
        scanDone = false;
        cancelPause();
        if (isReady()) startScan();
        com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions o =
                new com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                        .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                        .enableAutoZoom().build();
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(requireContext(), o).startScan()
                .addOnSuccessListener(b -> {
                    qrScanning = false;
                    onQrScanned(b.getRawValue());
                })
                .addOnCanceledListener(() -> qrScanning = false)
                .addOnFailureListener(e -> {
                    qrScanning = false;
                    if (isAdded()) Toast.makeText(requireContext(),
                            "QR scanner isn't available right now. Check your internet and try again.",
                            Toast.LENGTH_LONG).show();
                });
    }

    private void onQrScanned(String raw) {
        if (!isAdded()) return;
        Context c = requireContext();
        String prefix = "quickchat://c/";
        String[] parts = raw != null && raw.startsWith(prefix) ? raw.substring(prefix.length()).split("/") : null;
        if (parts == null || parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            Toast.makeText(c, "This isn't a QuickChat QR code", Toast.LENGTH_SHORT).show();
            return;
        }
        if (parts[0].equals(Prefs.deviceId(c))) {
            Toast.makeText(c, "That's your own QR code", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(c, "Connecting...", Toast.LENGTH_SHORT).show();
        nm.connectByQr(parts[0], parts[1]);
        scanDone = false;
        if (isReady()) {
            startScan();       // search for the phone showing the QR (the connection is made as soon as it is found)
        } else {
            userFlow = true;
            proceed();
        }
    }

    private void refreshName() {
        if (tvMyName == null || !isAdded()) return;
        String n = Prefs.myName(requireContext());
        tvMyName.setText(n);
        tvAvatar.refresh();
        btnProfile.refresh();
        tvVisible.setText(Prefs.visible(requireContext()) ? "Visible to nearby devices" : "Hidden");
    }

    private void render() {
        if (tvStatus == null || !isAdded() || isHidden()) return;   // hidden tab: redrawn when it is shown again
        Context c = requireContext();
        boolean perm = PermissionHelper.hasEssential(c);
        int problem = perm ? PermissionHelper.radioProblem(c) : PermissionHelper.BT_OFF;
        boolean ready = perm && problem == PermissionHelper.OK;

        // QR show / scan: disabled (dimmed) until Bluetooth etc. is on
        setQrEnabled(ready);

        // "Turn on Bluetooth" button <-> scanning card: the new side fades in (no sudden pop)
        boolean animateSwitch = lastReady != null && lastReady != ready;
        lastReady = ready;
        btnTurnOn.setText(perm && problem == PermissionHelper.LOCATION_OFF
                ? "Turn on location" : "Turn on Bluetooth");
        btnTurnOn.setVisibility(ready ? View.GONE : View.VISIBLE);
        scanGroup.setVisibility(ready ? View.VISIBLE : View.GONE);
        btnRescan.setVisibility(ready ? View.VISIBLE : View.GONE);
        if (animateSwitch) {
            appear(ready ? scanGroup : btnTurnOn);
            if (ready) appear(btnRescan);
        }
        if (!ready) return;

        boolean d = Boolean.TRUE.equals(nm.discovering.getValue());
        boolean st = Boolean.TRUE.equals(nm.starting.getValue());
        String err = nm.error.getValue();
        List<Peer> peers = shownPeers != null ? shownPeers : nm.peers.getValue();
        boolean hasConn = false, hasOthers = false;
        if (peers != null) {
            for (Peer p : peers) {
                if (p.connected) hasConn = true;
                else hasOthers = true;
            }
        }
        boolean scanning = d || st;
        if (holding() && radarOn != null) scanning = radarOn;    // restart in progress: radar stays as it was

        // searching animation: same size all the time (no jump when the first phone shows up), fades in / out
        if (radarOn == null) {
            radar.setVisibility(scanning ? View.VISIBLE : View.GONE);
            radarOn = scanning;
        } else if (radarOn != scanning) {
            radarOn = scanning;
            resizeCard(scanning);
        }

        String text;
        if (err != null) {
            text = err + "\nTap Re-scan to try again.";
            // Wi-Fi is off and the search failed: open the small Wi-Fi panel once (no full Settings screen)
            if (PermissionHelper.wifiOff(c) && !askedWifi) {
                askedWifi = true;
                try {
                    startActivity(new Intent(Build.VERSION.SDK_INT >= 30
                            ? Settings.Panel.ACTION_WIFI : Settings.Panel.ACTION_INTERNET_CONNECTIVITY));
                } catch (Exception ignored) {
                }
            }
        } else if (hasOthers) {
            text = "Tap a device to connect";
        } else if (scanning) {
            text = "Looking for nearby devices...\nOpen QuickChat on the other phone";
        } else if (hasConn) {
            // connected: the search is off on purpose (the link gets the radio); Re-scan finds more phones
            text = "Search is stopped\nTap Re-scan to find other devices";
        } else {
            text = "Search is stopped\nTap Re-scan to search again";
        }
        setStatus(text);
    }

    private void applyBar(boolean own) {
        Activity a = getActivity();
        if (a == null) return;
        // Connect and Chats share the same top-bar tone: the status bar is never a different colour
        a.getWindow().setStatusBarColor(Util.bgColor(a));
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onStart() {
        super.onStart();
        refreshName();
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        f.addAction(LocationManager.MODE_CHANGED_ACTION);
        ContextCompat.registerReceiver(requireContext(), radioReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED);
        if (!isHidden()) {
            applyBar(true);
            if (isReady()) startScan();   // already on: search right away
            else render();                // otherwise wait for the user to tap "Turn on Bluetooth"
        }
    }

    @Override
    public void onStop() {
        super.onStop();
        try {
            requireContext().unregisterReceiver(radioReceiver);
        } catch (Exception ignored) {
        }
        if (qrScanning) return;   // the camera screen covers the app: keep searching for the QR phone
        cancelPause();
        scanDone = false;
        nm.stopDiscovery();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        applyBar(!hidden);
        if (hidden) {
            cancelPause();
            nm.pauseDiscovery();      // keep the devices already found
        } else if (isReady()) {
            startHold();
            nm.restartDiscovery();    // fresh list: phones that refreshed meanwhile appear again
            startScan();
        } else {
            render();
        }
    }

    @Override
    public void onDestroyView() {
        if (cardShare != null) cardShare.removeCallbacks(autoCollapse);
        if (shareAnim != null) {
            shareAnim.removeAllListeners();
            shareAnim.cancel();
            shareAnim = null;
        }
        if (tvStatus != null) tvStatus.removeCallbacks(afterHold);
        if (cardAnim != null) {
            cardAnim.removeAllListeners();
            cardAnim.cancel();
            cardAnim = null;
        }
        super.onDestroyView();
    }
}

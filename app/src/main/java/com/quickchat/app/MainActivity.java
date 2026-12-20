package com.quickchat.app;

import android.os.Bundle;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class MainActivity extends BaseActivity {
    private androidx.appcompat.app.AlertDialog storageDialog, overlayDialog;
    private BottomNavigationView nav;
    private TabSwipeLayout swipe;
    private CapsuleNavView capsuleNav;
    private int tab = 0;                 // 0 = Connect, 1 = Chats
    private int navStyleShown;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        // status bar has the same tone as the top bar of the Connect / Chats tabs (no separate strip)
        getWindow().setStatusBarColor(Util.bgColor(this));

        navStyleShown = Prefs.navStyle(this);
        final boolean capsule = navStyleShown == Prefs.NAV_CAPSULE;
        // classic bar continues under the gesture area; the capsule floats on the same tone as the screens
        setNavBarColor(capsule ? Util.bgColor(this)
                : com.google.android.material.color.MaterialColors.getColor(this,
                        com.google.android.material.R.attr.colorSurfaceContainer, 0));

        FragmentManager fm = getSupportFragmentManager();
        if (savedInstanceState == null) {
            // added AND hidden in one step: the Chats tab is never visible (not even for a frame) on top of Connect
            ChatsFragment chatsFragment = new ChatsFragment();
            fm.beginTransaction()
                    .add(R.id.container, new ConnectFragment(), "connect")
                    .add(R.id.container, chatsFragment, "chats")
                    .hide(chatsFragment)
                    .commitNow();
        }

        askStorageAccess();

        nav = findViewById(R.id.nav);
        capsuleNav = findViewById(R.id.capsuleNav);
        swipe = findViewById(R.id.swipe);
        nav.setVisibility(capsule ? android.view.View.GONE : android.view.View.VISIBLE);
        capsuleNav.setVisibility(capsule ? android.view.View.VISIBLE : android.view.View.GONE);
        swipe.setSwipeEnabled(capsule);
        swipe.setHost(new TabSwipeLayout.Host() {
            @Override
            public android.view.View tabView(int index) {
                Fragment f = getSupportFragmentManager().findFragmentByTag(index == 0 ? "connect" : "chats");
                return f == null ? null : f.getView();
            }

            @Override
            public int current() {
                return tab;
            }

            @Override
            public void commit(int index) {
                showTab(index, true);
            }

            @Override
            public void indicate(int index) {
                capsuleNav.select(index, true);
            }

            @Override
            public boolean allowSwipe(float rawX, float rawY) {
                // Chats tab: a horizontal swipe on a chat row deletes the chat, it does not change the tab
                if (tab != 1) return true;
                Fragment f = getSupportFragmentManager().findFragmentByTag("chats");
                return !(f instanceof ChatsFragment && ((ChatsFragment) f).isOverRow(rawX, rawY));
            }
        });

        // which tab is open right now (also after the screen was recreated, e.g. nav style changed)
        Fragment chatsFrag = fm.findFragmentByTag("chats");
        tab = chatsFrag != null && !chatsFrag.isHidden() ? 1 : 0;

        // ---- classic bar
        nav.setSelectedItemId(tab == 0 ? R.id.nav_connect : R.id.nav_chats);
        nav.setOnItemSelectedListener(item -> {
            showTab(item.getItemId() == R.id.nav_connect ? 0 : 1, false);
            return true;
        });

        // ---- capsule: the open tab shows icon + name, the other only its icon
        capsuleNav.addItem(R.drawable.ic_connect, "Connect");
        capsuleNav.addItem(R.drawable.ic_chat, "Chats");
        capsuleNav.select(tab, false);
        capsuleNav.setListener(index -> swipe.goTo(index));   // glides sideways like a page swipe

        if (savedInstanceState == null) handleShare(getIntent(), false);

        // Back on the Chats tab -> Connect tab. Only on the Connect tab does Back leave the app.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                Fragment cf = getSupportFragmentManager().findFragmentByTag("chats");
                if (tab != 0 && cf instanceof ChatsFragment && ((ChatsFragment) cf).consumeBack()) {
                    return;     // selection mode / search closed - stay on the Chats tab
                }
                if (tab != 0) {
                    selectTab(0);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    /** Share button of another app: the files wait in ShareHolder, the Connect tab shows them. */
    private void handleShare(android.content.Intent in, boolean newIntent) {
        if (in == null) return;
        String a = in.getAction();
        boolean paths = ShareHolder.ACTION_SEND_PATHS.equals(a);
        if (!paths && !android.content.Intent.ACTION_SEND.equals(a) && !android.content.Intent.ACTION_SEND_MULTIPLE.equals(a)) return;
        // app brought back from the recent apps list: the old share intent is not a new share
        if ((in.getFlags() & android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        if (paths ? !ShareHolder.fromPaths(this, in.getStringArrayExtra(ShareHolder.EXTRA_PATHS)) : !ShareHolder.fromIntent(this, in)) {
            android.widget.Toast.makeText(this, "Nothing to share", android.widget.Toast.LENGTH_SHORT).show();
        }
        setIntent(new android.content.Intent(this, MainActivity.class));   // handled: never read again
        if (newIntent && tab != 0 && nav != null) selectTab(0);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent, true);
    }

    /** Switches the visible fragment (both navigation styles call this). */
    private void showTab(int index, boolean now) {
        if (tab == index) return;
        FragmentManager fm = getSupportFragmentManager();
        Fragment connect = fm.findFragmentByTag("connect");
        Fragment chats = fm.findFragmentByTag("chats");
        if (connect == null || chats == null) return;
        tab = index;
        boolean toConnect = index == 0;
        androidx.fragment.app.FragmentTransaction tx = fm.beginTransaction()
                .show(toConnect ? connect : chats)
                .hide(toConnect ? chats : connect);
        if (now && !fm.isStateSaved()) tx.commitNow();
        else tx.commit();
    }

    /** Selects a tab from code (Back, "Start chat"): moves the active navigation too. */
    private void selectTab(int index) {
        if (navStyleShown == Prefs.NAV_CAPSULE) {
            capsuleNav.select(index, true);
            swipe.goTo(index);
        } else {
            nav.setSelectedItemId(index == 0 ? R.id.nav_connect : R.id.nav_chats);   // listener calls showTab
        }
    }

    /** "Start chat" button of the Chats tab. */
    public void showConnect() {
        selectTab(0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        getWindow().setStatusBarColor(Util.bgColor(this));
        // navigation style was changed in Settings: rebuild with the new look
        if (navStyleShown != Prefs.navStyle(this)) {
            recreate();
            return;
        }
        askOverlayAccess();
    }

    /**
     * One-time request: "Display over other apps" lets the connection request sheet open by itself
     * (over any app / lock screen) even when QuickChat is only in the recent apps, like Quick Share.
     * Without it the request still arrives as a heads-up notification with Accept / Decline.
     */
    private void askOverlayAccess() {
        if (android.provider.Settings.canDrawOverlays(this) || Prefs.askedOverlay(this)) return;
        if (storageDialog != null && storageDialog.isShowing()) return;
        if (overlayDialog != null && overlayDialog.isShowing()) return;
        Prefs.setAskedOverlay(this);
        overlayDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("Connection requests")
                .setMessage("Allow \"Display over other apps\" so a request from a nearby phone pops up "
                        + "from the bottom, over any app, even when QuickChat is only in recent apps.\n\n"
                        + "If you don't allow it, the request comes as a notification with Accept / Decline.")
                .setPositiveButton("Allow", (d, w) -> {
                    try {
                        startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                android.net.Uri.fromParts("package", getPackageName(), null)));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    /** One-time request so received files can go to the real QuickChat folder in internal storage. */
    private void askStorageAccess() {
        if (Storage.hasAllFilesAccess() || Prefs.askedStorage(this)
                || android.os.Build.VERSION.SDK_INT < 30) return;
        Prefs.setAskedStorage(this);
        storageDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("QuickChat folder")
                .setMessage("Received files will be saved in the QuickChat folder in your internal storage. "
                        + "To allow this, turn on \"Allow access to manage all files\" on the next screen.\n\n"
                        + "If you don't allow it, files will be saved in a folder named QuickChat inside "
                        + "Pictures / Movies / Music / Download.")
                .setPositiveButton("Allow", (d, w) -> {
                    try {
                        startActivity(Storage.allFilesIntent(this));
                    } catch (Exception e) {
                        startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }
}

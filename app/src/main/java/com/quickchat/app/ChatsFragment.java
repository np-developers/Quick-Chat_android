package com.quickchat.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageButton;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.text.Editable;
import android.text.TextWatcher;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.BaseTransientBottomBar;
import com.google.android.material.snackbar.Snackbar;
import com.quickchat.app.data.AppDb;
import com.quickchat.app.data.ChatEntity;

public class ChatsFragment extends Fragment {
    private List<ChatEntity> allChats = new ArrayList<>();
    private String query = "";
    private ChatListAdapter listAdapter;
    private View empty;
    private TextView emptyText;
    private AppDb db;

    // ---- selection mode (long press)
    private final Set<String> selected = new LinkedHashSet<>();
    private boolean selecting = false;
    private View selectBar;
    private TextView tvSelCount;
    private ImageButton btnSelPin, btnSelRename;
    private OnBackPressedCallback backCb;
    private View searchBarView;

    // ---- swipe / delete with undo: the chats are only hidden until the "Undo" bar goes away
    private final Set<String> pendingDelete = new LinkedHashSet<>();
    /** chats in pendingDelete whose received files are deleted from the phone too (the user chose so) */
    private final Set<String> pendingFiles = new LinkedHashSet<>();
    private Snackbar undoBar;
    private RecyclerView rvChats;
    private ItemTouchHelper swipeHelper;
    private boolean rowDragged;     // the current touch moved sideways (swipe): do not treat its end as a tap
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable undoTimeout = this::finishUndoBar;
    private static final long UNDO_MS = 4500;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle b) {
        return inflater.inflate(R.layout.fragment_chats, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        db = AppDb.get(requireContext());
        empty = v.findViewById(R.id.tvEmpty);
        emptyText = (TextView) empty;
        RecyclerView rv = v.findViewById(R.id.rvChats);
        rvChats = rv;
        rv.setLayoutManager(new LinearLayoutManager(requireContext()));
        if (Prefs.navStyle(requireContext()) == Prefs.NAV_CAPSULE) {
            rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(), rv.getPaddingRight(), Util.dp(requireContext(), 84));
        }

        ChatListAdapter adapter = new ChatListAdapter(new ChatListAdapter.Listener() {
            @Override
            public void onClick(ChatEntity c) {
                if (rowDragged) return;      // a swipe (right or left) that ended on the row is not a tap
                if (selecting) {
                    toggle(c);
                    return;
                }
                Intent i = new Intent(requireContext(), ChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_DEVICE, c.deviceId);
                startActivity(i);
            }

            @Override
            public void onLongClick(ChatEntity c) {
                if (rowDragged) return;
                if (!selecting) startSelection();
                toggle(c);
            }
        });
        rv.setAdapter(adapter);
        // no cross-fade on row changes: it made the tick / highlight flash and look cut
        if (rv.getItemAnimator() instanceof androidx.recyclerview.widget.SimpleItemAnimator) {
            ((androidx.recyclerview.widget.SimpleItemAnimator) rv.getItemAnimator()).setSupportsChangeAnimations(false);
        }
        listAdapter = adapter;
        final int touchSlop = android.view.ViewConfiguration.get(requireContext()).getScaledTouchSlop();
        rv.addOnItemTouchListener(new RecyclerView.SimpleOnItemTouchListener() {
            private float dx0, dy0;

            @Override
            public boolean onInterceptTouchEvent(@NonNull RecyclerView r, @NonNull android.view.MotionEvent e) {
                switch (e.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        dx0 = e.getX();
                        dy0 = e.getY();
                        rowDragged = false;
                        break;
                    case android.view.MotionEvent.ACTION_MOVE:
                        if (Math.abs(e.getX() - dx0) > touchSlop
                                && Math.abs(e.getX() - dx0) > Math.abs(e.getY() - dy0)) rowDragged = true;
                        break;
                    default:
                        break;
                }
                return false;
            }
        });
        swipeHelper = new ItemTouchHelper(new SwipeToDelete());
        swipeHelper.attachToRecyclerView(rv);

        db.chats().all().observe(getViewLifecycleOwner(), list -> {
            allChats = list == null ? new ArrayList<>() : list;
            if (selecting) {
                // chats that disappeared (deleted) leave the selection
                Set<String> ids = new HashSet<>();
                for (ChatEntity c : allChats) ids.add(c.deviceId);
                selected.retainAll(ids);
            }
            applyFilter();
            if (selecting) {
                if (selected.isEmpty()) clearSelection();
                else updateSelectionUi();
            }
        });

        // ---- search
        View topBar = v.findViewById(R.id.topBar);
        View searchBar = v.findViewById(R.id.searchBar);
        searchBarView = searchBar;
        searchBar.setBackgroundColor(Util.bgColor(requireContext()));   // overlays: same tone as the screen behind them
        v.findViewById(R.id.selectBar).setBackgroundColor(Util.bgColor(requireContext()));
        EditText et = v.findViewById(R.id.etSearch);
        v.findViewById(R.id.btnSearch).setOnClickListener(x -> {
            topBar.setVisibility(View.GONE);
            searchBar.setVisibility(View.VISIBLE);
            backCb.setEnabled(true);
            et.requestFocus();
            InputMethodManager imm = requireContext().getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT);
        });
        v.findViewById(R.id.btnSearchBack).setOnClickListener(x -> {
            et.setText("");
            searchBar.setVisibility(View.GONE);
            topBar.setVisibility(View.VISIBLE);
            backCb.setEnabled(selecting);
            InputMethodManager imm = requireContext().getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(et.getWindowToken(), 0);
        });
        v.findViewById(R.id.btnSearchClear).setOnClickListener(x -> et.setText(""));
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence a, int b, int c, int d) {
            }

            @Override
            public void onTextChanged(CharSequence a, int b, int c, int d) {
                query = a.toString().trim().toLowerCase(Locale.ROOT);
                applyFilter();
            }

            @Override
            public void afterTextChanged(Editable e) {
            }
        });
        NearbyManager.get().connected.observe(getViewLifecycleOwner(), adapter::setConnected);
        PeerPhotos.changed.observe(getViewLifecycleOwner(), t -> adapter.notifyDataSetChanged());

        // ---- selection bar
        selectBar = v.findViewById(R.id.selectBar);
        tvSelCount = v.findViewById(R.id.tvSelCount);
        btnSelPin = v.findViewById(R.id.btnSelPin);
        btnSelRename = v.findViewById(R.id.btnSelRename);
        v.findViewById(R.id.btnSelClose).setOnClickListener(x -> clearSelection());
        btnSelPin.setOnClickListener(x -> pinSelected());
        btnSelRename.setOnClickListener(x -> renameSelected());
        v.findViewById(R.id.btnSelDelete).setOnClickListener(x -> deleteSelected());
        v.findViewById(R.id.btnSelMore).setOnClickListener(x -> showMore(x));

        backCb = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (selecting) clearSelection();
                else if (searchBarView != null && searchBarView.getVisibility() == View.VISIBLE) {
                    View b = getView() == null ? null : getView().findViewById(R.id.btnSearchBack);
                    if (b != null) b.performClick();
                    else setEnabled(false);
                } else setEnabled(false);
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), backCb);
    }

    /** Back pressed: closes selection mode (or the search) and returns true when it did. */
    public boolean consumeBack() {
        if (selecting) {
            clearSelection();
            return true;
        }
        if (searchBarView != null && searchBarView.getVisibility() == View.VISIBLE && getView() != null) {
            View b = getView().findViewById(R.id.btnSearchBack);
            if (b != null) {
                b.performClick();
                return true;
            }
        }
        return false;
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (hidden && selecting) clearSelection();
    }

    private void applyFilter() {
        if (listAdapter == null) return;
        List<ChatEntity> out = new ArrayList<>();
        int shownAll = 0;
        for (ChatEntity c : allChats) {
            if (pendingDelete.contains(c.deviceId)) continue;      // deleted, waiting for "Undo" to time out
            shownAll++;
            if (query.isEmpty()
                    || (c.name != null && c.name.toLowerCase(Locale.ROOT).contains(query))
                    || (c.lastMessage != null && c.lastMessage.toLowerCase(Locale.ROOT).contains(query))) {
                out.add(c);
            }
        }
        listAdapter.submitList(out);
        empty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
        emptyText.setText(shownAll == 0 ? "No chats yet.\nConnect to a nearby device from the Connect tab."
                : "No chats found");
    }

    // ------------------------------------------------------------------ selection mode

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void startSelection() {
        selecting = true;
        backCb.setEnabled(true);
        selectBar.animate().cancel();
        selectBar.setVisibility(View.VISIBLE);
        selectBar.setAlpha(0f);
        selectBar.setTranslationY(-dp(10));
        selectBar.animate().alpha(1f).translationY(0f).setDuration(220)
                .setInterpolator(new DecelerateInterpolator(1.6f)).start();
    }

    private void toggle(ChatEntity c) {
        if (!selected.remove(c.deviceId)) selected.add(c.deviceId);
        listAdapter.setSelected(selected);
        if (selected.isEmpty()) clearSelection();
        else updateSelectionUi();
    }

    private void clearSelection() {
        if (!selecting) return;
        selecting = false;
        selected.clear();
        backCb.setEnabled(searchBarView != null && searchBarView.getVisibility() == View.VISIBLE);
        if (listAdapter != null) listAdapter.setSelected(selected);
        selectBar.animate().cancel();
        selectBar.animate().alpha(0f).translationY(-dp(10)).setDuration(180)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> {
                    if (!selecting) selectBar.setVisibility(View.GONE);
                }).start();
    }

    private void updateSelectionUi() {
        int n = selected.size();
        tvSelCount.setText(String.valueOf(n));
        int pinned = 0;
        for (ChatEntity c : allChats) if (selected.contains(c.deviceId) && c.pinned) pinned++;
        boolean allPinned = n > 0 && pinned == n;
        boolean nonePinned = pinned == 0;
        // mixed selection (some pinned, some not): no pin button, like Google Messages
        btnSelPin.setVisibility(allPinned || nonePinned ? View.VISIBLE : View.GONE);
        btnSelPin.setImageResource(allPinned ? R.drawable.ic_unpin : R.drawable.ic_pin);
        btnSelPin.setContentDescription(allPinned ? "Unpin" : "Pin");
        // rename only makes sense for a single chat
        btnSelRename.setVisibility(n == 1 ? View.VISIBLE : View.GONE);
    }

    private boolean allSelectedPinned() {
        int n = 0;
        for (ChatEntity c : allChats) if (selected.contains(c.deviceId)) {
            n++;
            if (!c.pinned) return false;
        }
        return n > 0;
    }

    private void pinSelected() {
        final boolean pin = !allSelectedPinned();
        final List<String> ids = new ArrayList<>(selected);
        AppDb.IO.execute(() -> db.chats().setPinned(ids, pin));
        clearSelection();
    }

    private void renameSelected() {
        if (selected.size() != 1) return;
        final String id = selected.iterator().next();
        String cur = "";
        for (ChatEntity c : allChats) if (c.deviceId.equals(id)) cur = c.name;
        Util.prompt(requireContext(), "Rename", cur, s -> {
            AppDb.IO.execute(() -> db.chats().rename(id, s));
            clearSelection();
        });
    }

    private void deleteSelected() {
        final List<String> ids = new ArrayList<>(selected);
        if (ids.isEmpty()) return;
        clearSelection();
        askDelete(ids, null);
    }

    // ------------------------------------------------------------------ delete with undo

    /** Hides the chats at once; they are really removed when the "Undo" bar times out (or the screen is left). */
    private void softDelete(List<String> ids, boolean deleteFiles) {
        if (ids.isEmpty() || !isAdded() || getView() == null) return;
        pendingDelete.addAll(ids);
        if (deleteFiles) pendingFiles.addAll(ids);
        applyFilter();
        showUndoBar();
    }

    private View snackAnchor() {
        if (getActivity() == null) return null;
        View cap = getActivity().findViewById(R.id.capsuleNav);
        if (cap != null && cap.getVisibility() == View.VISIBLE) return cap;
        View nav = getActivity().findViewById(R.id.nav);
        return nav != null && nav.getVisibility() == View.VISIBLE ? nav : null;
    }

    private void showUndoBar() {
        final String text = pendingDelete.size() + " deleted";
        uiHandler.removeCallbacks(undoTimeout);
        if (undoBar == null || !undoBar.isShownOrQueued()) {
            View root = getActivity() == null ? null : getActivity().findViewById(android.R.id.content);
            if (root == null) {
                commitPending();
                return;
            }
            final Snackbar sb = Snackbar.make(root, text, Snackbar.LENGTH_INDEFINITE);
            View anchor = snackAnchor();
            if (anchor != null) sb.setAnchorView(anchor);
            sb.setAction("Undo", x -> undoDelete());
            sb.addCallback(new BaseTransientBottomBar.BaseCallback<Snackbar>() {
                @Override
                public void onDismissed(Snackbar bar, int event) {
                    if (undoBar == bar) undoBar = null;
                    commitPending();          // nothing to do when "Undo" already cleared the list
                }
            });
            undoBar = sb;
            sb.show();
        } else {
            undoBar.setText(text);            // more chats deleted while the bar is still there: the count grows
        }
        uiHandler.postDelayed(undoTimeout, UNDO_MS);
    }

    private void undoDelete() {
        uiHandler.removeCallbacks(undoTimeout);
        pendingDelete.clear();
        pendingFiles.clear();
        applyFilter();
    }

    private void finishUndoBar() {
        if (undoBar != null) undoBar.dismiss();      // its callback commits
        else commitPending();
    }

    /** The chats that stayed hidden are removed from the database now. */
    private void commitPending() {
        if (pendingDelete.isEmpty()) return;
        final List<String> ids = new ArrayList<>(pendingDelete);
        final Set<String> withFiles = new HashSet<>(pendingFiles);
        pendingDelete.clear();
        pendingFiles.clear();
        final android.content.Context app = requireContextOrNull();
        AppDb.IO.execute(() -> {
            for (String id : ids) {
                if (app != null) {
                    // the answer of the "files" question: received files go too, or stay in the phone storage
                    for (com.quickchat.app.data.MessageEntity m : db.messages().allFor(id)) {
                        if (m.thumb != null) //noinspection ResultOfMethodCallIgnored
                            new java.io.File(m.thumb).delete();
                        if (withFiles.contains(id) && ChatActivity.fileOnPhone(m)) {
                            if (m.type == com.quickchat.app.data.MessageEntity.FOLDER) Storage.deleteFolder(app, m.uri);
                            else Storage.deleteFile(app, m.uri);
                        }
                    }
                }
                db.messages().deleteFor(id);
                db.chats().delete(id);
            }
        });
    }

    /**
     * After a cancelled swipe the helper still holds the slid-out row (and keeps painting its red area).
     * Detaching and attaching it again makes it let go of the row: translation, red area and card are reset.
     */
    private void resetSwipeState() {
        if (swipeHelper == null || rvChats == null) return;
        swipeHelper.attachToRecyclerView(null);
        swipeHelper.attachToRecyclerView(rvChats);
        rvChats.invalidate();
    }

    private android.content.Context requireContextOrNull() {
        android.content.Context c = getContext();
        return c == null ? null : c.getApplicationContext();
    }

    /**
     * Every delete asks about the received files of the chat(s): keep them in the phone storage or delete
     * them too. {@code onCancel} runs when the person backs out (the swiped row then comes back).
     */
    private void askDelete(final List<String> ids, final Runnable onCancel) {
        final android.content.Context app = requireContextOrNull();
        if (app == null) {
            if (onCancel != null) onCancel.run();
            return;
        }
        AppDb.IO.execute(() -> {
            int files = 0;
            for (String id : ids) {
                for (com.quickchat.app.data.MessageEntity m : db.messages().allFor(id)) {
                    if (ChatActivity.fileOnPhone(m)) files++;
                }
            }
            final int n = files;
            uiHandler.post(() -> {
                if (!isAdded() || getView() == null || getActivity() == null) {
                    if (onCancel != null) onCancel.run();
                    return;
                }
                if (n == 0) {                       // nothing received in this chat: nothing to ask
                    softDelete(ids, false);
                    return;
                }
                final boolean[] answered = {false};
                String what = ids.size() == 1 ? "this chat" : "these chats";
                String msg = n == 1 ? "There is 1 file from " + what + " saved on your phone."
                        : "There are " + n + " files from " + what + " saved on your phone.";
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle(ids.size() == 1 ? "Delete chat?" : "Delete " + ids.size() + " chats?")
                        .setMessage(msg + "\nKeep the files or delete them too?")
                        .setPositiveButton("Delete files too", (d, w) -> {
                            answered[0] = true;
                            softDelete(ids, true);
                        })
                        .setNegativeButton("Keep files", (d, w) -> {
                            answered[0] = true;
                            softDelete(ids, false);
                        })
                        .setNeutralButton("Cancel", null)
                        .setOnDismissListener(d -> {
                            if (!answered[0] && onCancel != null) onCancel.run();
                        })
                        .show();
            });
        });
    }

    @Override
    public void onStop() {
        super.onStop();
        // leaving the app: no half-deleted state is kept
        uiHandler.removeCallbacks(undoTimeout);
        if (undoBar != null) undoBar.dismiss();
        commitPending();
    }

    @Override
    public void onDestroyView() {
        uiHandler.removeCallbacks(undoTimeout);
        if (undoBar != null) undoBar.dismiss();
        commitPending();
        rvChats = null;
        swipeHelper = null;
        super.onDestroyView();
    }

    /** true when the point (screen coordinates) is on a chat row: the tab swipe then leaves the gesture to the row. */
    public boolean isOverRow(float rawX, float rawY) {
        RecyclerView rv = rvChats;
        if (rv == null || !rv.isShown()) return false;
        int[] loc = new int[2];
        rv.getLocationOnScreen(loc);
        View child = rv.findChildViewUnder(rawX - loc[0], rawY - loc[1]);
        return child != null;
    }

    /**
     * Swipe a chat from right to left. Everything follows the finger: the card turns light grey with
     * 5dp corners (no touch ripple), a red area grows behind it and the bin slides in while its lid opens in
     * step with the swipe distance. Past the threshold the lid is fully open; on release the person is asked
     * about the received files, then the chat goes with an "Undo" bar.
     */
    private final class SwipeToDelete extends ItemTouchHelper.SimpleCallback {
        private static final float THRESHOLD = 0.4f;
        private BinDrawable bin;
        private final android.graphics.Paint redPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF tmp = new android.graphics.RectF();
        private android.graphics.drawable.GradientDrawable cardBg;
        private android.graphics.drawable.Drawable origBg;
        private boolean passed = false;
        private RecyclerView.ViewHolder active;

        SwipeToDelete() {
            super(0, ItemTouchHelper.LEFT);
        }

        @Override
        public int getSwipeDirs(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
            return selecting ? 0 : super.getSwipeDirs(rv, vh);
        }

        @Override
        public boolean onMove(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh,
                              @NonNull RecyclerView.ViewHolder target) {
            return false;
        }

        @Override
        public float getSwipeThreshold(@NonNull RecyclerView.ViewHolder vh) {
            return THRESHOLD;
        }

        @Override
        public void onSwiped(@NonNull RecyclerView.ViewHolder vh, int direction) {
            int pos = vh.getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION || listAdapter == null) return;
            List<ChatEntity> cur = listAdapter.getCurrentList();
            if (pos >= cur.size()) return;
            final String id = cur.get(pos).deviceId;
            List<String> ids = new ArrayList<>();
            ids.add(id);
            // the row stays slid out until the person answers; "Cancel" brings it back
            askDelete(ids, () -> {
                if (listAdapter == null) return;
                resetSwipeState();
                List<ChatEntity> now = listAdapter.getCurrentList();
                for (int i = 0; i < now.size(); i++) {
                    if (now.get(i).deviceId.equals(id)) {
                        listAdapter.notifyItemChanged(i);
                        break;
                    }
                }
            });
        }

        @Override
        public void clearView(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh) {
            super.clearView(rv, vh);
            restoreCard(vh);
            if (active == vh) active = null;
            passed = false;
            if (bin != null) bin.setOpen(0f);
        }

        private void restoreCard(RecyclerView.ViewHolder vh) {
            if (vh instanceof ChatListAdapter.VH) {
                View card = ((ChatListAdapter.VH) vh).card;
                if (origBg != null) {
                    card.setBackground(origBg);
                    origBg.jumpToCurrentState();
                } else {
                    card.setBackgroundResource(R.drawable.bg_row_ripple);
                }
                card.setPressed(false);
            }
            origBg = null;
        }

        @Override
        public void onChildDraw(@NonNull android.graphics.Canvas c, @NonNull RecyclerView rv,
                                @NonNull RecyclerView.ViewHolder vh, float dX, float dY,
                                int actionState, boolean isCurrentlyActive) {
            if (actionState == ItemTouchHelper.ACTION_STATE_SWIPE && dX != 0f
                    && vh instanceof ChatListAdapter.VH) {
                final android.content.Context ctx = rv.getContext();
                final View row = vh.itemView;
                final View card = ((ChatListAdapter.VH) vh).card;
                final float corner = Util.dp(ctx, 5);
                if (bin == null) {
                    int onError = MaterialColors.getColor(rv, com.google.android.material.R.attr.colorOnError, 0xFFFFFFFF);
                    bin = new BinDrawable(onError);
                    bin.setCallback(null);
                    redPaint.setColor(MaterialColors.getColor(rv, com.google.android.material.R.attr.colorError, 0xFFB3261E));
                }
                if (active != vh) {
                    active = vh;
                    passed = false;
                    bin.setOpen(0f);
                    // swiping: no touch ripple, the whole card gets a soft grey fill with 5dp corners
                    origBg = card.getBackground();
                    cardBg = new android.graphics.drawable.GradientDrawable();
                    cardBg.setCornerRadius(corner);
                    cardBg.setColor(MaterialColors.getColor(rv,
                            com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFE0E0E0));
                    card.setPressed(false);
                    card.setBackground(cardBg);
                }
                final float absX = Math.abs(dX);
                // grey comes in with the first few dp and goes away again when the row is let go
                cardBg.setAlpha(Math.round(255 * Math.min(1f, absX / Util.dp(ctx, 28))));

                // red area behind the card, same 5dp corners
                float left = dX > 0 ? row.getLeft() : row.getRight() + dX;
                float right = dX > 0 ? row.getLeft() + dX : row.getRight();
                tmp.set(left, row.getTop(), right, row.getBottom());
                c.drawRoundRect(tmp, corner, corner, redPaint);

                // lid opens in step with the finger: 0 at the start of the swipe, fully open at the threshold
                float p = Math.min(1f, absX / (row.getWidth() * THRESHOLD));
                bin.setOpen(p * p * (3f - 2f * p));
                boolean nowPassed = p >= 1f;
                if (nowPassed != passed) {
                    passed = nowPassed;
                    if (isCurrentlyActive) rv.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                }

                // the bin slides in with the swipe (centred in the red area until it reaches its place),
                // grows from 55% to 100% and fades in from the very first dp
                int size = Util.dp(ctx, 26);
                int margin = Util.dp(ctx, 28);
                float rest = margin + size / 2f;
                float dist = Math.min(rest, absX / 2f);
                float cx = dX > 0 ? row.getLeft() + dist : row.getRight() - dist;
                float cy = (row.getTop() + row.getBottom()) / 2f;
                float grow = 0.55f + 0.45f * Math.min(1f, absX / (rest * 2f));
                float half = size * grow / 2f;
                float vis = Math.min(1f, absX / Util.dp(ctx, 36));
                bin.setAlpha(Math.round(255 * vis));
                bin.setBounds(Math.round(cx - half), Math.round(cy - half), Math.round(cx + half), Math.round(cy + half));
                bin.draw(c);
            }
            super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive);
        }
    }

    private void showMore(View anchor) {
        final List<ChatEntity> visible = listAdapter.getCurrentList();
        final boolean all = !visible.isEmpty() && selected.size() >= visible.size();
        PopupMenu pm = new PopupMenu(requireContext(), anchor);
        pm.getMenu().add(0, 1, 0, all ? "Deselect all" : "Select all");
        pm.setOnMenuItemClickListener(item -> {
            if (all) {
                clearSelection();
            } else {
                for (ChatEntity c : visible) selected.add(c.deviceId);
                listAdapter.setSelected(selected);
                updateSelectionUi();
            }
            return true;
        });
        pm.show();
    }
}

package com.quickchat.app;

import android.animation.ValueAnimator;
import android.graphics.drawable.GradientDrawable;
import android.text.StaticLayout;
import android.text.TextUtils;
import android.text.util.Linkify;
import android.view.animation.DecelerateInterpolator;
import android.widget.SeekBar;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import com.google.android.material.imageview.ShapeableImageView;
import com.google.android.material.shape.MaterialShapeDrawable;
import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.quickchat.app.data.AppDb;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.shape.ShapeAppearanceModel;
import com.quickchat.app.data.MessageEntity;

import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Google Messages style bubbles: grouped corners, day headers, selection circles. */
public class MessageAdapter extends ListAdapter<MessageEntity, MessageAdapter.VH> {
    public interface Listener {
        void onClick(MessageEntity m);

        boolean onLongClick(MessageEntity m);

        /** play / pause of a voice message */
        void onVoiceToggle(MessageEntity m);

        /** the progress bar of a voice message was dragged to [ms] */
        void onVoiceSeek(MessageEntity m, int ms);
        /** the "+N" tile of a picture block was tapped */
        void onGridMore(MessageEntity m);
    }

    private static final Object PAYLOAD_SEL_MODE = new Object();   // selection mode on / off (animated)
    private static final Object PAYLOAD_SEL_TICK = new Object();   // one message ticked / unticked
    private static final Object PAYLOAD_EXPAND = new Object();     // "View more" / "View less" tapped
    private static final Object PAYLOAD_RECEIPT = new Object();    // tick under my message opened / closed / changed
    private static final int RECEIPT_H_DP = 24;
    private long receiptId = -1;                                    // message whose tick is open (-1 = none)
    private static final int COLLAPSED_LINES = 10;
    private static final int COLLAPSE_CHARS = 1500;   // never lay out more than this while collapsed
    private static final int LINK_MAX_CHARS = 4000;   // Linkify on giant texts freezes the UI
    private static final long GROUP_GAP = 5 * 60 * 1000L;
    private static final long DAY_GAP = 30 * 60 * 1000L;
    /** Pictures / videos of the same side that are at most this far apart form one block (WhatsApp style). */
    private static final long GRID_GAP = 10 * 60 * 1000L;
    private static final Object PAYLOAD_LAYOUT = new Object();     // neighbours changed: corners / grid must be redone

    /** Pictures / videos that arrived together: the first message shows the block, the others are hidden. */
    static final class Cluster {
        final long headId;
        final List<MessageEntity> msgs;
        final String sig;

        Cluster(List<MessageEntity> msgs) {
            this.headId = msgs.get(0).id;
            this.msgs = msgs;
            StringBuilder sb = new StringBuilder("H");
            for (MessageEntity x : msgs) sb.append(x.id).append(',');
            this.sig = sb.toString();
        }
    }

    private Map<Long, Cluster> clusterOf = new HashMap<>();
    /** What every message looked like the last time (cluster role + joined corners): changes are re-bound. */
    private Map<Long, String> layoutSig = new HashMap<>();

    private final Listener listener;
    private static final Object PAYLOAD_VOICE = new Object();      // voice progress / play state only

    // voice player state (one message at a time); the activity owns the MediaPlayer
    private long voiceId = -1;
    private boolean voicePlaying = false;
    private int voicePos = 0, voiceDur = 0;
    private final Map<Long, Integer> durCache = new ConcurrentHashMap<>();
    private final java.util.Set<Long> durLoading = java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<Long, int[]> dimById = new HashMap<>();
    private boolean selecting = false;
    private Set<Long> selected = new HashSet<>();
    private Set<Long> changedIds = new HashSet<>();   // ticked / unticked by the last change (only these pop)
    private String contactName = "";
    private final Set<Long> expanded = new HashSet<>();
    private RecyclerView attached;
    /** Live transfer progress (message id -> percent), owned by NearbyManager. No DB write / list reload per tick. */
    private Map<Long, Integer> live = java.util.Collections.emptyMap();
    private long flashId = -1;   // message to highlight once it is on screen

    public MessageAdapter(Listener l) {
        super(new DiffUtil.ItemCallback<MessageEntity>() {
            @Override
            public boolean areItemsTheSame(@NonNull MessageEntity a, @NonNull MessageEntity b) {
                return a.id == b.id;
            }

            @Override
            public boolean areContentsTheSame(@NonNull MessageEntity a, @NonNull MessageEntity b) {
                return a.progress == b.progress && a.status == b.status
                        && Objects.equals(a.uri, b.uri) && Objects.equals(a.text, b.text)
                        && Objects.equals(a.thumb, b.thumb) && a.receipt == b.receipt;
            }

            @Nullable
            @Override
            public Object getChangePayload(@NonNull MessageEntity a, @NonNull MessageEntity b) {
                // only the tick changed (sent -> delivered -> read): no need to rebuild the whole bubble
                boolean onlyReceipt = a.progress == b.progress && a.status == b.status
                        && Objects.equals(a.uri, b.uri) && Objects.equals(a.text, b.text)
                        && Objects.equals(a.thumb, b.thumb);
                return onlyReceipt ? PAYLOAD_RECEIPT : null;
            }
        });
        this.listener = l;
        setHasStableIds(true);
    }

    @Override
    public long getItemId(int position) {
        return getItem(position).id;
    }

    @Override
    public void onAttachedToRecyclerView(@NonNull RecyclerView rv) {
        super.onAttachedToRecyclerView(rv);
        attached = rv;
    }

    @Override
    public void onDetachedFromRecyclerView(@NonNull RecyclerView rv) {
        super.onDetachedFromRecyclerView(rv);
        if (attached == rv) attached = null;
    }

    public void setLiveProgress(Map<Long, Integer> m) {
        live = m == null ? java.util.Collections.emptyMap() : m;
    }

    /**
     * Called a few times a second while files move: updates only the visible rows that are showing a ring
     * (no re-bind, no diff, no database).
     */
    public void applyLive() {
        RecyclerView rv = attached;
        if (rv == null) return;
        for (int i = 0, n = rv.getChildCount(); i < n; i++) {
            RecyclerView.ViewHolder vh = rv.getChildViewHolder(rv.getChildAt(i));
            if (!(vh instanceof VH)) continue;
            VH h = (VH) vh;
            if (!h.moving) continue;
            Integer p = live.get(h.boundId);
            if (p == null) continue;
            paintProgress(h, h.boundId, h.boundSize, p, h.boundOut);
        }
    }

    private void paintProgress(VH h, long id, long size, int pct, boolean out) {
        if (pct == h.shownPct) return;
        h.shownPct = pct;
        h.pct.setText(pct + "%");
        h.ring.setProgressCompat(pct, true);
        long done = size * pct / 100;
        String sp = liveSpeed(id, done);
        h.speed.setText(Util.size(done) + " of " + Util.size(size) + (sp == null ? "" : "  \u2022  " + sp));
    }

    private void notifyById(long id) {
        if (id < 0) return;
        List<MessageEntity> l = getCurrentList();
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i).id == id) {
                notifyItemChanged(i);
                return;
            }
        }
    }

    /** Soft highlight of one message . */
    public void flash(long id) {
        List<MessageEntity> l = getCurrentList();
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i).id != id) continue;
            RecyclerView.ViewHolder vh = attached == null ? null : attached.findViewHolderForAdapterPosition(i);
            if (vh instanceof VH) {
                runFlash((VH) vh);
            } else {
                flashId = id;   // not on screen yet: highlighted when it gets bound
            }
            return;
        }
    }

    private void runFlash(VH h) {
        if (h.flashAnim != null) h.flashAnim.cancel();
        final int base = MaterialColors.getColor(h.row, com.google.android.material.R.attr.colorPrimary);
        final GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(Util.dp(h.itemView.getContext(), 14));
        g.setColor(ColorUtils.setAlphaComponent(base, 0));
        h.row.setBackground(g);
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(1800);
        a.addUpdateListener(v -> {
            float t = (float) v.getAnimatedValue();
            // quick fade in, hold, slow fade out
            float k = t < 0.12f ? t / 0.12f : t < 0.55f ? 1f : 1f - (t - 0.55f) / 0.45f;
            g.setColor(ColorUtils.setAlphaComponent(base, (int) (72 * Math.max(0f, k))));
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator an) {
                if (h.flashAnim == a) {
                    h.flashAnim = null;
                    h.row.setBackground(null);
                }
            }
        });
        h.flashAnim = a;
        a.start();
    }

    /**
     * Voice player state. Progress ticks only touch the one visible row (no re-bind of the list).
     * @param id -1 = nothing is active (all voice rows show their total time)
     */
    public void setVoiceState(long id, boolean playing, int pos, int dur) {
        long old = voiceId;
        boolean stateChanged = old != id || voicePlaying != playing;
        voiceId = id;
        voicePlaying = playing;
        voicePos = pos;
        voiceDur = dur;
        if (id >= 0 && dur > 0) durCache.put(id, dur);
        if (old != id) refreshVoice(old);
        refreshVoice(id);
        if (!stateChanged) return;
    }

    private void refreshVoice(long id) {
        if (id < 0 || attached == null) return;
        RecyclerView.ViewHolder vh = attached.findViewHolderForItemId(id);
        if (vh instanceof VH && ((VH) vh).voiceRow.getVisibility() == View.VISIBLE) bindVoiceState((VH) vh);
    }

    public void setContactName(String n) {
        if (n == null) n = "";
        if (n.equals(contactName)) return;
        contactName = n;
        notifyDataSetChanged();
    }

    /** Selection mode on/off + which messages are ticked. */
    public void setSelection(boolean on, Set<Long> ids) {
        boolean modeChanged = on != selecting;
        selecting = on;
        Set<Long> ch = new HashSet<>();
        for (Long id : ids) if (!selected.contains(id)) ch.add(id);
        for (Long id : selected) if (!ids.contains(id)) ch.add(id);
        changedIds = ch;
        selected = new HashSet<>(ids);
        if (attached == null) {
            notifyDataSetChanged();
            return;
        }
        // every row is flagged (cheap: RecyclerView only touches the views it holds - on screen AND
        // the cached ones just scrolled off), so no row keeps a stale circle. Rows that are not
        // held get their state when they are bound.
        Object payload = modeChanged ? PAYLOAD_SEL_MODE : PAYLOAD_SEL_TICK;
        notifyItemRangeChanged(0, getItemCount(), payload);
    }

    @Override
    public void onViewAttachedToWindow(@NonNull VH h) {
        super.onViewAttachedToWindow(h);
        // safety net: whatever the row remembers, it now shows the real selection state
        int pos = h.getBindingAdapterPosition();
        if (pos != RecyclerView.NO_POSITION && h.selAnim == null) {
            MessageEntity m = getItem(pos);
            boolean shouldShow = selecting;
            boolean showing = h.sel.getVisibility() == View.VISIBLE;
            if (shouldShow != showing || h.wrap.getPaddingLeft() != (selecting ? Util.dp(h.itemView.getContext(), 44) : 0)) {
                bindSelection(h, m, false, false);
            }
        }
    }

    @Override
    public void onViewRecycled(@NonNull VH h) {
        super.onViewRecycled(h);
        if (h.selAnim != null) {
            h.selAnim.cancel();
            h.selAnim = null;
        }
        h.sel.animate().cancel();
    }

    private static boolean sameDay(long a, long b) {
        Calendar x = Calendar.getInstance(), y = Calendar.getInstance();
        x.setTimeInMillis(a);
        y.setTimeInMillis(b);
        return x.get(Calendar.YEAR) == y.get(Calendar.YEAR)
                && x.get(Calendar.DAY_OF_YEAR) == y.get(Calendar.DAY_OF_YEAR);
    }

    // ------------------------------------------------------------------ picture blocks + bubble corners

    private static boolean gridMedia(MessageEntity m) {
        if (m.type != MessageEntity.FILE || m.status != MessageEntity.DONE || m.uri == null) return false;
        String cat = Storage.category(m.mime, m.fileName, false);
        return "Images".equals(cat) || "Videos".equals(cat);
    }

    /** b can be added to a block that already ends with a (same side, close in time, no caption on b). */
    private static boolean gridJoin(MessageEntity a, MessageEntity b) {
        return gridMedia(a) && gridMedia(b) && a.incoming == b.incoming
                && b.time - a.time <= GRID_GAP && b.time - a.time >= -GRID_GAP && sameDay(a.time, b.time)
                && (b.text == null || b.text.trim().isEmpty());
    }

    private void buildClusters(List<MessageEntity> list) {
        Map<Long, Cluster> map = new HashMap<>();
        int i = 0, n = list.size();
        while (i < n) {
            MessageEntity head = list.get(i);
            if (!gridMedia(head)) {
                i++;
                continue;
            }
            int j = i + 1;
            while (j < n && gridJoin(list.get(j - 1), list.get(j))) j++;
            if (j - i >= 2) {
                Cluster c = new Cluster(new java.util.ArrayList<>(list.subList(i, j)));
                for (int k = i; k < j; k++) map.put(list.get(k).id, c);
            }
            i = j;
        }
        clusterOf = map;
    }

    /** {joinedWithPrevious, joinedWithNext} of the bubble at [pos]; a picture block counts as one bubble. */
    private boolean[] neighbours(List<MessageEntity> list, int pos) {
        MessageEntity m = list.get(pos);
        Cluster cl = clusterOf.get(m.id);
        int last = cl != null && cl.headId == m.id ? Math.min(list.size() - 1, pos + cl.msgs.size() - 1) : pos;
        MessageEntity prev = pos > 0 ? list.get(pos - 1) : null;
        MessageEntity next = last + 1 < list.size() ? list.get(last + 1) : null;
        return new boolean[]{joined(prev, m), joined(list.get(last), next)};
    }

    @Override
    public void onCurrentListChanged(@NonNull List<MessageEntity> prev, @NonNull List<MessageEntity> cur) {
        super.onCurrentListChanged(prev, cur);
        buildClusters(cur);
        // every bubble whose neighbours changed (new message below it, a block that grew, ...) is drawn again,
        // so the corners always match the bubbles next to it - also when many messages arrive at once
        Map<Long, String> now = new HashMap<>();
        for (int i = 0; i < cur.size(); i++) {
            MessageEntity m = cur.get(i);
            Cluster cl = clusterOf.get(m.id);
            String s;
            if (cl != null && cl.headId != m.id) {
                s = "M" + cl.headId;
            } else {
                boolean[] nb = neighbours(cur, i);
                s = (cl != null ? cl.sig : "S") + (nb[0] ? '1' : '0') + (nb[1] ? '1' : '0');
            }
            now.put(m.id, s);
            String old = layoutSig.get(m.id);
            if (old != null && !old.equals(s)) notifyItemChanged(i, PAYLOAD_LAYOUT);
        }
        layoutSig = now;
    }

    /** All message ids that are drawn together with [id] (a picture block), or just [id]. */
    public List<Long> blockIds(long id) {
        Cluster cl = clusterOf.get(id);
        List<Long> l = new java.util.ArrayList<>();
        if (cl == null) {
            l.add(id);
        } else {
            for (MessageEntity x : cl.msgs) l.add(x.id);
        }
        return l;
    }

    private static boolean joined(MessageEntity a, MessageEntity b) {
        return a != null && b != null && a.incoming == b.incoming
                && Math.abs(b.time - a.time) < GROUP_GAP && sameDay(a.time, b.time);
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new VH(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_msg, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position, @NonNull List<Object> payloads) {
        if (!payloads.isEmpty()) {
            if (payloads.contains(PAYLOAD_LAYOUT)) {
                super.onBindViewHolder(h, position, payloads);     // full bind with the new neighbours
                return;
            }
            if (payloads.contains(PAYLOAD_RECEIPT)) {
                bindReceipt(h, getItem(position), true);
                return;
            }
            if (payloads.contains(PAYLOAD_SEL_MODE)) {
                bindSelection(h, getItem(position), true, true);
                return;
            }
            if (payloads.contains(PAYLOAD_VOICE)) {
                h.boundId = getItem(position).id;
                bindVoiceState(h);
                return;
            }
            if (payloads.contains(PAYLOAD_SEL_TICK)) {
                bindSelection(h, getItem(position), true, false);
                return;
            }
        }
        super.onBindViewHolder(h, position, payloads);
    }

    /**
     * @param animate     false = jump straight to the final state (normal bind)
     * @param modeChanged true when selection mode just switched on / off (slide + fade the circle)
     */
    private void bindSelection(VH h, MessageEntity m, boolean animate, boolean modeChanged) {
        final int full = Util.dp(h.itemView.getContext(), 44);
        if (h.selAnim != null) {
            h.selAnim.cancel();
            h.selAnim = null;
        }
        boolean isSel = selected.contains(m.id);
        h.sel.setImageResource(isSel ? R.drawable.ic_sel_on : R.drawable.ic_sel_off);

        h.sel.animate().cancel();
        if (!animate) {
            h.sel.setVisibility(selecting ? View.VISIBLE : View.GONE);
            h.sel.setAlpha(1f);
            h.sel.setScaleX(1f);
            h.sel.setScaleY(1f);
            h.wrap.setPadding(selecting ? full : 0, 0, 0, 0);
        } else if (modeChanged) {
            final boolean on = selecting;
            h.sel.setVisibility(View.VISIBLE);
            ValueAnimator a = ValueAnimator.ofFloat(on ? 0f : 1f, on ? 1f : 0f);
            a.setDuration(220);
            a.setInterpolator(new DecelerateInterpolator());
            a.addUpdateListener(v -> {
                float f = (float) v.getAnimatedValue();
                h.wrap.setPadding((int) (full * f), 0, 0, 0);
                h.sel.setAlpha(f);
                h.sel.setScaleX(0.6f + 0.4f * f);
                h.sel.setScaleY(0.6f + 0.4f * f);
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator an) {
                    if (h.selAnim == a) {
                        h.selAnim = null;
                        // final state always follows the CURRENT mode, never the one this animation started with
                        h.sel.setVisibility(selecting ? View.VISIBLE : View.GONE);
                        h.wrap.setPadding(selecting ? full : 0, 0, 0, 0);
                    }
                }
            });
            h.selAnim = a;
            a.start();
        } else {
            // tick / untick: small pop
            h.sel.setVisibility(selecting ? View.VISIBLE : View.GONE);
            h.wrap.setPadding(selecting ? full : 0, 0, 0, 0);
            h.sel.setAlpha(1f);
            if (changedIds.contains(m.id)) {
                h.sel.setScaleX(0.75f);
                h.sel.setScaleY(0.75f);
                h.sel.animate().scaleX(1f).scaleY(1f).setDuration(160)
                        .setInterpolator(new DecelerateInterpolator()).start();
            } else {
                h.sel.setScaleX(1f);
                h.sel.setScaleY(1f);
            }
        }

        if (selecting) {
            h.row.setOnClickListener(v -> listener.onClick(m));
        } else {
            h.row.setOnClickListener(null);
            h.row.setClickable(false);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        MessageEntity m = getItem(position);
        MessageEntity prev = position > 0 ? getItem(position - 1) : null;
        boolean out = !m.incoming;
        softEnter(h, m, out);
        // ---- picture block: only its first message is drawn, the other rows of the block are hidden
        final Cluster cl = clusterOf.get(m.id);
        final boolean gridHead = cl != null && cl.headId == m.id;
        ViewGroup.LayoutParams ilp = h.itemView.getLayoutParams();
        if (cl != null && !gridHead) {
            h.boundId = m.id;
            h.moving = false;
            h.itemView.setVisibility(View.GONE);
            if (ilp != null && ilp.height != 0) {
                ilp.height = 0;
                h.itemView.setLayoutParams(ilp);
            }
            return;
        }
        if (h.itemView.getVisibility() != View.VISIBLE) h.itemView.setVisibility(View.VISIBLE);
        if (ilp != null && ilp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            ilp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            h.itemView.setLayoutParams(ilp);
        }
        h.grid.setVisibility(View.GONE);
        if (h.flashAnim != null) {
            h.flashAnim.cancel();
            h.flashAnim = null;
        }
        h.row.setBackground(null);
        boolean[] nb = neighbours(getCurrentList(), position);
        boolean joinPrev = nb[0];
        boolean joinNext = nb[1];

        // ---- "Saturday 20 Jun - 9:00 pm" separator
        if (prev == null || !sameDay(prev.time, m.time) || m.time - prev.time > DAY_GAP) {
            h.day.setVisibility(View.VISIBLE);
            h.day.setText(Util.dayLabel(m.time));
        } else {
            h.day.setVisibility(View.GONE);
        }

        // ---- side + colors
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.card.getLayoutParams();
        lp.gravity = out ? Gravity.END : Gravity.START;
        h.card.setLayoutParams(lp);

        int bg = MaterialColors.getColor(h.card, out
                ? com.google.android.material.R.attr.colorPrimaryContainer
                : com.google.android.material.R.attr.colorSurfaceContainerHigh);
        // message text is plain black or white (whichever reads better on the bubble), never theme tinted
        int fg = ColorUtils.calculateContrast(android.graphics.Color.BLACK, bg)
                >= ColorUtils.calculateContrast(android.graphics.Color.WHITE, bg)
                ? android.graphics.Color.BLACK : android.graphics.Color.WHITE;
        h.card.setCardBackgroundColor(bg);
        h.card.setStrokeWidth(0);
        h.text.setTextColor(fg);
        h.text.setLinkTextColor(fg);
        h.name.setTextColor(fg);
        h.size.setTextColor(ColorUtils.setAlphaComponent(fg, 200));

        // ---- grouped corners
        float big = Util.dp(h.itemView.getContext(), 20), small = Util.dp(h.itemView.getContext(), 6);
        float top = joinPrev ? small : big, bottom = joinNext ? small : big;
        ShapeAppearanceModel.Builder sb = ShapeAppearanceModel.builder()
                .setAllCorners(com.google.android.material.shape.CornerFamily.ROUNDED, big);
        if (out) {
            sb.setTopRightCornerSize(top).setBottomRightCornerSize(bottom);
        } else {
            sb.setTopLeftCornerSize(top).setBottomLeftCornerSize(bottom);
        }
        h.card.setShapeAppearanceModel(sb.build());
        ((ViewGroup.MarginLayoutParams) h.card.getLayoutParams()).topMargin =
                Util.dp(h.itemView.getContext(), joinPrev ? 1 : 4);

        int maxW = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * 0.75f);
        h.text.setMaxWidth(maxW);
        h.name.setMaxWidth(maxW - Util.dp(h.itemView.getContext(), 90));

        // ---- content
        h.boundId = m.id;
        h.moving = false;
        h.thumbWrap.setVisibility(View.GONE);
        h.voiceRow.setVisibility(View.GONE);
        boolean cardTransparent = false;
        if (m.type == MessageEntity.TEXT) {
            h.text.setVisibility(View.VISIBLE);
            h.fileRow.setVisibility(View.GONE);
            bindText(h, m, maxW, fg);
        } else {
            boolean voice = m.type == MessageEntity.VOICE;
            String cat = Storage.category(m.mime, m.fileName, voice);
            boolean video = "Videos".equals(cat);
            boolean cap = !voice && m.text != null && !m.text.trim().isEmpty();
            // preview stays even when the original file was deleted (saved copy in m.thumb)
            boolean media = m.status == MessageEntity.DONE && m.uri != null
                    && ("Images".equals(cat) || video);
            if (gridHead) {
                h.fileRow.setVisibility(View.GONE);
                h.thumbWrap.setVisibility(View.GONE);
                bindGrid(h, cl);
                // pictures only: no bubble around them, the block has the rounded corners itself
                cardTransparent = !cap;
            } else if (media) {
                h.fileRow.setVisibility(View.GONE);
                h.thumbWrap.setVisibility(View.VISIBLE);
                h.play.setVisibility(video ? View.VISIBLE : View.GONE);
                bindMedia(h, m, maxW, big, top, bottom, out, cap);
                final long mid = m.id;
                Thumbs.load(h.thumb, m.uri, m.thumb, m.id, video, 720, b -> onMediaLoaded(h, mid, b));
                // picture / video only: no bubble around it, the picture itself has the bubble's corners
                cardTransparent = !cap;
            } else if (voice && m.status == MessageEntity.DONE && m.uri != null) {
                h.fileRow.setVisibility(View.GONE);
                h.voiceRow.setVisibility(View.VISIBLE);
                bindVoiceRow(h, m, out, fg);
            } else {
                bindFileCard(h, m, cat, voice, out, fg, maxW);
            }
            // message written together with the file (caption)
            if (cap) {
                h.text.setVisibility(View.VISIBLE);
                bindText(h, m, maxW, fg);
            } else {
                h.text.setVisibility(View.GONE);
                h.more.setVisibility(View.GONE);
            }
        }
        if (cardTransparent) {
            h.card.setCardBackgroundColor(android.graphics.Color.TRANSPARENT);
            // thin outline round the picture / video block (follows the rounded corners)
            h.card.setStrokeColor(MaterialColors.getColor(h.card,
                    com.google.android.material.R.attr.colorOutline, 0x66808080));
            h.card.setStrokeWidth(Math.max(2, Util.dp(h.itemView.getContext(), 2)));
            // the card clips its content: give it four equal corners too
            h.card.setShapeAppearanceModel(ShapeAppearanceModel.builder()
                    .setAllCorners(com.google.android.material.shape.CornerFamily.ROUNDED, big).build());
        }

        // ---- small status line: only "Not sent" (the delivery tick opens when my message is tapped)
        String meta = null;
        if (m.status == MessageEntity.FAILED) meta = "Not sent";
        if (meta != null) {
            h.meta.setVisibility(View.VISIBLE);
            h.meta.setGravity(out ? Gravity.END : Gravity.START);
            h.meta.setText(meta);
        } else {
            h.meta.setVisibility(View.GONE);
        }

        h.card.setOnClickListener(v -> listener.onClick(m));
        h.card.setOnLongClickListener(v -> listener.onLongClick(m));
        bindReceipt(h, m, false);
        bindSelection(h, m, false, false);
        if (m.id == flashId) {
            flashId = -1;
            runFlash(h);
        }
    }


    // ------------------------------------------------------------------ soft entrance of a new message

    /** Messages with an id up to this one never animate (the list that was already there when the chat opened). */
    private long softMaxId = Long.MAX_VALUE;

    /** Called once the first list is on screen: only messages newer than [newestId] glide in. */
    public void setSoftBase(long newestId) {
        if (softMaxId == Long.MAX_VALUE) softMaxId = newestId;
    }

    /**
     * A new message eases in: it rises a little from below while it scales up and fades in
     * (mine grows from the bottom-right corner, theirs from the bottom-left). Old messages that are just bound
     * again (scrolling, status change) are shown at once.
     */
    private void softEnter(VH h, MessageEntity m, boolean out) {
        final View v = h.row;
        if (h.softAnim != null) {
            h.softAnim.cancel();
            h.softAnim = null;
        }
        v.setTranslationY(0f);
        v.setScaleX(1f);
        v.setScaleY(1f);
        if (m.id <= softMaxId) return;
        softMaxId = m.id;
        final float rise = Util.dp(v.getContext(), out ? 26 : 14);
        final float from = out ? 0.88f : 0.95f;
        ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        a.setDuration(out ? 360 : 280);
        a.setInterpolator(new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f));
        a.addUpdateListener(an -> {
            float t = (float) an.getAnimatedValue();
            v.setPivotX(out ? v.getWidth() : 0f);
            v.setPivotY(v.getHeight());
            v.setTranslationY(rise * (1f - t));
            float sc = from + (1f - from) * t;
            v.setScaleX(sc);
            v.setScaleY(sc);
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator an) {
                v.setTranslationY(0f);
                v.setScaleX(1f);
                v.setScaleY(1f);
            }
        });
        h.softAnim = a;
        v.setTranslationY(rise);
        v.setScaleX(from);
        v.setScaleY(from);
        a.start();
    }

    // ------------------------------------------------------------------ delivery / read tick

    /** Tap on my message: the tick slides open under it (tap again, or tap another message, to close). */
    public void toggleReceipt(long id) {
        long old = receiptId;
        receiptId = old == id ? -1 : id;
        notifyReceipt(old);
        notifyReceipt(receiptId);
    }

    public void hideReceipt() {
        if (receiptId < 0) return;
        long old = receiptId;
        receiptId = -1;
        notifyReceipt(old);
    }

    private void notifyReceipt(long id) {
        if (id < 0) return;
        List<MessageEntity> l = getCurrentList();
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i).id == id) {
                notifyItemChanged(i, PAYLOAD_RECEIPT);
                return;
            }
        }
    }

    private static int receiptIcon(int level) {
        return level >= 2 ? R.drawable.ic_receipt_read
                : level == 1 ? R.drawable.ic_receipt_delivered : R.drawable.ic_receipt_sent;
    }

    /**
     * Opens / closes / refreshes the tick row under a message of mine.
     * animate = false: jump to the final state (normal bind, recycled rows). true: slide + fade, and when the
     * state changes while it is open (delivered -> read) the icon swaps with a small pop.
     */
    private void bindReceipt(VH h, MessageEntity m, boolean animate) {
        boolean show = !m.incoming && m.id == receiptId && m.status == MessageEntity.DONE;
        ViewGroup.LayoutParams lp = h.receiptBox.getLayoutParams();
        int full = Util.dp(h.itemView.getContext(), RECEIPT_H_DP);

        if (!show) {
            if (h.receiptBound == -1 && h.receiptBox.getVisibility() == View.GONE) return;
            h.receiptBound = -1;
            h.receiptLevel = -1;
            if (animate && h.receiptBox.getVisibility() == View.VISIBLE && lp.height > 0) {
                animateReceipt(h, lp.height, 0);
            } else {
                stopReceiptAnim(h);
                lp.height = 0;
                h.receiptBox.setLayoutParams(lp);
                h.receiptBox.setVisibility(View.GONE);
            }
            return;
        }

        if (h.receiptBound == m.id) {
            // already open for this message: only the state may have changed
            if (h.receiptLevel != m.receipt) {
                h.receiptLevel = m.receipt;
                h.receiptIcon.setImageResource(receiptIcon(m.receipt));
                if (animate) {
                    h.receiptIcon.setScaleX(0.7f);
                    h.receiptIcon.setScaleY(0.7f);
                    h.receiptIcon.animate().scaleX(1f).scaleY(1f).setDuration(200)
                            .setInterpolator(new DecelerateInterpolator()).start();
                }
            }
            if (h.receiptAnim == null && lp.height != full) {
                lp.height = full;
                h.receiptBox.setLayoutParams(lp);
            }
            return;
        }

        h.receiptBound = m.id;
        h.receiptLevel = m.receipt;
        h.receiptIcon.animate().cancel();
        h.receiptIcon.setScaleX(1f);
        h.receiptIcon.setScaleY(1f);
        h.receiptIcon.setImageResource(receiptIcon(m.receipt));
        h.receiptBox.setVisibility(View.VISIBLE);
        if (animate) {
            animateReceipt(h, lp.height, full);
        } else {
            stopReceiptAnim(h);
            lp.height = full;
            h.receiptBox.setLayoutParams(lp);
            h.receiptIcon.setAlpha(1f);
        }
    }

    private void stopReceiptAnim(VH h) {
        if (h.receiptAnim != null) {
            ValueAnimator a = h.receiptAnim;
            h.receiptAnim = null;      // cleared first, so the end callback of the cancelled one does nothing
            a.cancel();
        }
    }

    /** Height + fade of the tick row. With the list anchored to the bottom the bubbles above glide up smoothly. */
    private void animateReceipt(VH h, int from, int to) {
        stopReceiptAnim(h);
        final ViewGroup.LayoutParams lp = h.receiptBox.getLayoutParams();
        final int full = Util.dp(h.itemView.getContext(), RECEIPT_H_DP);
        final boolean opening = to > from;
        final boolean last = h.getBindingAdapterPosition() == getItemCount() - 1;
        ValueAnimator a = ValueAnimator.ofInt(from, to);
        a.setDuration(opening ? 260 : 200);
        a.setInterpolator(new android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f));
        a.addUpdateListener(an -> {
            int v = (int) an.getAnimatedValue();
            lp.height = v;
            h.receiptBox.setLayoutParams(lp);
            h.receiptIcon.setAlpha(Math.min(1f, v / (float) full));
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (h.receiptAnim != animation) return;
                h.receiptAnim = null;
                if (to == 0) {
                    h.receiptBox.setVisibility(View.GONE);
                } else if (last && attached != null && attached.canScrollVertically(1)) {
                    // the tick opened under the very last message: keep it fully on screen
                    attached.smoothScrollToPosition(Math.max(0, getItemCount() - 1));
                }
            }
        });
        h.receiptAnim = a;
        a.start();
    }

    // ------------------------------------------------------------------ pictures / videos

    /** Block of 2..4 tiles (+N on the 4th when there are more). */
    private void bindGrid(VH h, Cluster cl) {
        android.content.Context c = h.itemView.getContext();
        int maxW = (int) (c.getResources().getDisplayMetrics().widthPixels * 0.75f);
        h.grid.setGridWidth(Math.min(maxW, Util.dp(c, 280)));
        h.grid.setVisibility(View.VISIBLE);
        h.grid.setLineColor(MaterialColors.getColor(h.grid,
                com.google.android.material.R.attr.colorOutline, 0x66808080));
        final MessageEntity head = cl.msgs.get(0);
        int total = cl.msgs.size();
        int shown = Math.min(total, MediaGridView.MAX_TILES);
        h.grid.setCount(shown, total - shown);
        for (int i = 0; i < shown; i++) {
            final MessageEntity t = cl.msgs.get(i);
            boolean video = "Videos".equals(Storage.category(t.mime, t.fileName, false));
            final android.widget.ImageView iv = h.grid.tile(i);
            Thumbs.load(iv, t.uri, t.thumb, t.id, video, 480);
            h.grid.setPlay(i, video);
            final boolean moreTile = i == MediaGridView.MAX_TILES - 1 && total > shown;
            iv.setOnClickListener(v -> {
                if (moreTile && !selecting) listener.onGridMore(t);
                else listener.onClick(t);
            });
            iv.setOnLongClickListener(v -> listener.onLongClick(head));
        }
    }

    /** Original proportions (never cropped). Picture only = all four corners equally round. */
    private void bindMedia(VH h, MessageEntity m, int maxW, float big, float top, float bottom,
                           boolean out, boolean hasCaption) {
        h.mediaMaxW = maxW;
        int[] wh = mediaDims(m);
        applyMediaSize(h, wh != null ? (float) wh[0] / wh[1] : 4f / 3f);

        boolean solo = !hasCaption;
        float tl, tr, br, bl;
        if (solo) {
            tl = tr = br = bl = big;
        } else {
            float tp = top, bt = hasCaption ? 0f : bottom;
            float topBig = big, botBig = hasCaption ? 0f : big;
            if (out) {
                tl = topBig; bl = botBig; tr = tp; br = bt;
            } else {
                tr = topBig; br = botBig; tl = tp; bl = bt;
            }
        }
        ShapeAppearanceModel sm = ShapeAppearanceModel.builder()
                .setAllCorners(com.google.android.material.shape.CornerFamily.ROUNDED, 0f)
                .setTopLeftCornerSize(tl).setTopRightCornerSize(tr)
                .setBottomRightCornerSize(br).setBottomLeftCornerSize(bl).build();
        h.thumb.setShapeAppearanceModel(sm);
        MaterialShapeDrawable ph = new MaterialShapeDrawable(sm);
        ph.setFillColor(android.content.res.ColorStateList.valueOf(MaterialColors.getColor(h.card,
                com.google.android.material.R.attr.colorSurfaceContainerHighest)));
        h.thumb.setBackground(ph);
    }

    private void applyMediaSize(VH h, float ratio) {
        android.content.Context c = h.itemView.getContext();
        int maxH = Util.dp(c, 380), minW = Util.dp(c, 110);
        int w = h.mediaMaxW, hh = Math.round(w / ratio);
        if (hh > maxH) {
            hh = maxH;
            w = Math.max(minW, Math.round(hh * ratio));
        }
        ViewGroup.LayoutParams lp = h.thumb.getLayoutParams();
        if (lp.width != w || lp.height != hh) {
            lp.width = w;
            lp.height = hh;
            h.thumb.setLayoutParams(lp);
        }
        h.mediaRatio = ratio;
    }

    /** The real picture is on screen: remember its proportions and fit the frame to it. */
    private void onMediaLoaded(VH h, long msgId, Bitmap b) {
        if (b == null || b.getHeight() <= 0 || h.boundId != msgId) return;
        dimById.put(msgId, new int[]{b.getWidth(), b.getHeight()});
        float r = (float) b.getWidth() / b.getHeight();
        if (Math.abs(r - h.mediaRatio) > 0.01f) applyMediaSize(h, r);
    }

    /** Width / height of the picture: from the loaded picture, else from the saved preview file. */
    private int[] mediaDims(MessageEntity m) {
        int[] d = dimById.get(m.id);
        if (d != null) return d;
        String key = m.thumb;
        if (key == null) return null;
        try {
            if (!new File(key).exists()) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(key, o);
            if (o.outWidth > 0 && o.outHeight > 0) {
                d = new int[]{o.outWidth, o.outHeight};
                dimById.put(m.id, d);
                return d;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ voice message

    private static String mmss(int ms) {
        int s = Math.max(0, ms) / 1000;
        return (s / 60) + ":" + (s % 60 < 10 ? "0" : "") + (s % 60);
    }

    private void bindVoiceRow(VH h, MessageEntity m, boolean out, int fg) {
        int primary = MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorPrimary);
        int onPrimary = MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorOnPrimary);
        GradientDrawable btn = new GradientDrawable();
        btn.setShape(GradientDrawable.OVAL);
        btn.setColor(primary);
        h.voiceBtn.setBackground(btn);
        h.voiceBtn.setImageTintList(android.content.res.ColorStateList.valueOf(onPrimary));

        h.seek.setThumbTintList(android.content.res.ColorStateList.valueOf(primary));
        h.seek.setProgressTintList(android.content.res.ColorStateList.valueOf(primary));
        h.seek.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(
                ColorUtils.setAlphaComponent(fg, 70)));
        h.voiceTime.setTextColor(ColorUtils.setAlphaComponent(fg, 210));
        h.seek.setEnabled(!selecting);

        h.voiceBtn.setOnClickListener(v -> {
            if (selecting) listener.onClick(m);
            else listener.onVoiceToggle(m);
        });
        h.voiceBtn.setOnLongClickListener(v -> listener.onLongClick(m));
        h.seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (!fromUser) return;
                int dur = voiceId == m.id ? voiceDur : durOf(m);
                h.voiceTime.setText(mmss(dur * p / 1000) + " / " + mmss(dur));
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                h.seeking = true;
                if (sb.getParent() != null) sb.getParent().requestDisallowInterceptTouchEvent(true);
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                h.seeking = false;
                int dur = voiceId == m.id ? voiceDur : durOf(m);
                if (dur > 0) listener.onVoiceSeek(m, dur * sb.getProgress() / 1000);
            }
        });
        h.seeking = false;
        bindVoiceState(h);
        if (!durCache.containsKey(m.id)) loadDuration(m);
    }

    /** Play / pause icon, bar position and time of a voice row. Cheap: called on every progress tick. */
    private void bindVoiceState(VH h) {
        long id = h.boundId;
        boolean active = id == voiceId;
        boolean playing = active && voicePlaying;
        h.voiceBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        int dur = active && voiceDur > 0 ? voiceDur : (durCache.containsKey(id) ? durCache.get(id) : 0);
        if (!h.seeking) {
            h.seek.setProgress(active && dur > 0 ? (int) (voicePos * 1000L / dur) : 0);
            h.voiceTime.setText(active ? mmss(voicePos) + " / " + mmss(dur) : mmss(dur));
        }
    }

    private int durOf(MessageEntity m) {
        Integer d = durCache.get(m.id);
        return d == null ? 0 : d;
    }

    /** Total length of a voice message that is not playing yet (read in the background). */
    private void loadDuration(MessageEntity m) {
        if (m.uri == null || !durLoading.add(m.id) || attached == null) return;
        final android.content.Context c = attached.getContext().getApplicationContext();
        final long id = m.id;
        final String uri = m.uri;
        AppDb.THUMB.execute(() -> {
            int d = 0;
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(c, Uri.parse(uri));
                String v = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (v != null) d = Integer.parseInt(v);
            } catch (Throwable ignored) {
            } finally {
                try {
                    r.release();
                } catch (Throwable ignored) {
                }
            }
            final int dur = d;
            RecyclerView rv = attached;
            if (rv == null) return;
            rv.post(() -> {
                durLoading.remove(id);
                if (dur > 0) {
                    durCache.put(id, dur);
                    refreshVoice(id);
                }
            });
        });
    }

    // per message: [last sample time, bytes at that time, smoothed bytes/s]  (live MB/s under a moving file)
    private final java.util.HashMap<Long, double[]> speedSamples = new java.util.HashMap<>();

    private String liveSpeed(long id, long doneBytes) {
        long now = android.os.SystemClock.elapsedRealtime();
        double[] sp = speedSamples.get(id);
        if (sp == null) {
            speedSamples.put(id, new double[]{now, doneBytes, 0});
            return null;
        }
        double dt = (now - sp[0]) / 1000.0;
        if (dt >= 0.8) {
            double inst = Math.max(0, (doneBytes - sp[1]) / dt);
            sp[2] = sp[2] <= 0 ? inst : sp[2] * 0.6 + inst * 0.4;     // smoothed, no jumping numbers
            sp[0] = now;
            sp[1] = doneBytes;
        }
        if (sp[2] <= 0) return null;
        double mb = sp[2] / (1024.0 * 1024.0);
        return String.format(java.util.Locale.US, mb >= 10 ? "%.0f MB/s" : "%.1f MB/s", mb);
    }

    /**
     * Files (documents, zip, apk, audio, and pictures / videos that are still transferring).
     * Clean layout inside the bubble (no second frame): coloured rounded tile with the type icon and extension,
     * bold name, one info line. While moving the tile shows a progress ring with an X (tap = cancel) and the
     * live speed. A failed file gets a red info line.
     */
    private void bindFileCard(VH h, MessageEntity m, String cat, boolean voice, boolean out, int fg, int maxW) {
        android.content.Context c = h.itemView.getContext();
        h.fileRow.setVisibility(View.VISIBLE);
        h.fileRow.setBackground(null);
        h.name.setMaxWidth(maxW - Util.dp(c, 120));
        h.name.setText(voice ? "Voice message" : m.fileName);
        int errorColor = MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorError);

        GradientDrawable box = new GradientDrawable();
        box.setCornerRadius(Util.dp(c, 16));
        String ext = Util.ext(m.fileName);
        boolean moving = m.status == MessageEntity.IN_PROGRESS;
        boolean failed = m.status == MessageEntity.FAILED;
        final boolean folder = m.type == MessageEntity.FOLDER;
        FrameLayout.LayoutParams ip = (FrameLayout.LayoutParams) h.icon.getLayoutParams();
        if (voice) {
            box.setColor(MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorSecondaryContainer));
            h.icon.setImageResource(R.drawable.ic_play);
            h.icon.setImageTintList(android.content.res.ColorStateList.valueOf(MaterialColors.getColor(h.card,
                    com.google.android.material.R.attr.colorOnSecondaryContainer)));
            h.ext.setVisibility(View.GONE);
            ip.width = ip.height = Util.dp(c, 26);
            ip.gravity = Gravity.CENTER;
            ip.topMargin = 0;
        } else {
            // same artwork as the File Manager; the tile behind it follows the theme (dynamic colour)
            box.setColor(failed
                    ? MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorErrorContainer)
                    : ColorUtils.setAlphaComponent(MaterialColors.getColor(h.card,
                            com.google.android.material.R.attr.colorSurfaceContainerHighest), 190));
            int art = folder ? FileIcons.folder() : FileIcons.forName(m.fileName, cat);
            h.icon.setImageResource(art);
            h.icon.setImageTintList(null);
            ip.width = ip.height = Util.dp(c, FileIcons.big(art) ? 44 : 38);
            ip.gravity = Gravity.CENTER;
            ip.topMargin = 0;
            h.ext.setVisibility(View.GONE);
        }
        h.fileIconBox.setBackground(box);

        h.moving = moving;
        h.boundSize = m.size;
        h.boundOut = out;
        if (moving) {
            // one ring on the tile, percentage inside it
            h.ext.setVisibility(View.GONE);
            h.icon.setVisibility(View.GONE);
            h.pct.setVisibility(View.VISIBLE);
            h.ring.setVisibility(View.VISIBLE);
            int ringCol = MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorPrimary);
            h.ring.setIndicatorColor(ringCol);
            h.ring.setTrackColor(ColorUtils.setAlphaComponent(ringCol, 60));
            h.pct.setTextColor(MaterialColors.getColor(h.card, com.google.android.material.R.attr.colorOnSurface));
            h.size.setTextColor(ColorUtils.setAlphaComponent(fg, 200));
            h.size.setText(folder ? (out ? "Sending folder" : "Receiving folder") : (out ? "Sending" : "Receiving"));
            h.speed.setVisibility(View.VISIBLE);
            h.speed.setTextColor(ColorUtils.setAlphaComponent(fg, 170));
            Integer lp = live.get(m.id);
            int pct = Math.max(m.progress, lp == null ? 0 : lp);
            h.shownPct = -1;
            paintProgress(h, m.id, m.size, pct, out);
        } else {
            speedSamples.remove(m.id);
            h.ring.setVisibility(View.GONE);
            h.pct.setVisibility(View.GONE);
            h.icon.setVisibility(View.VISIBLE);
            h.speed.setVisibility(View.GONE);
            String kind = voice ? "" : folder
                    ? m.fileCount + (m.fileCount == 1 ? " file" : " files") + "  \u2022  "
                    : ext + "  \u2022  ";
            if (failed) {
                h.size.setTextColor(errorColor);
                h.size.setText(kind + Util.size(m.size) + "  \u2022  Failed");
            } else {
                h.size.setTextColor(ColorUtils.setAlphaComponent(fg, 200));
                h.size.setText(kind + Util.size(m.size));
            }
        }
        h.icon.setLayoutParams(ip);
    }

    /**
     * Long messages: 10 lines + "View more". Once opened, "View less" at the end of the message
     * closes it again. The text is cut before layout so giant messages stay smooth.
     */
    private void bindText(VH h, MessageEntity m, int maxW, int fg) {
        String full = m.text == null ? "" : m.text;
        boolean longText = full.length() > COLLAPSE_CHARS;
        if (!longText && (full.indexOf('\n') >= 0 || full.length() > 200)) {
            int w = maxW - Util.dp(h.itemView.getContext(), 28);
            StaticLayout sl = StaticLayout.Builder.obtain(full, 0, full.length(), h.text.getPaint(), w).build();
            longText = sl.getLineCount() > COLLAPSED_LINES;
        }
        boolean open = longText && expanded.contains(m.id);
        boolean truncated = longText && !open;
        String shown = truncated && full.length() > COLLAPSE_CHARS ? full.substring(0, COLLAPSE_CHARS) : full;

        h.text.setAutoLinkMask(full.length() <= LINK_MAX_CHARS ? Linkify.WEB_URLS : 0);
        h.text.setMaxLines(truncated ? COLLAPSED_LINES : Integer.MAX_VALUE);
        h.text.setEllipsize(truncated ? TextUtils.TruncateAt.END : null);
        h.text.setText(shown);

        h.more.setVisibility(longText ? View.VISIBLE : View.GONE);
        h.more.setText(open ? "View less" : "View more");
        h.more.setTextColor(fg);
        h.more.setOnClickListener(v -> {
            if (selecting) {
                listener.onClick(m);
                return;
            }
            toggleExpand(h, m);
        });
        h.more.setOnLongClickListener(v -> listener.onLongClick(m));
    }

    /** Opens / closes a long message without moving the screen: the message keeps its top edge. */
    private void toggleExpand(VH h, MessageEntity m) {
        int pos = h.getBindingAdapterPosition();
        if (pos == RecyclerView.NO_POSITION || attached == null) return;
        boolean open = !expanded.contains(m.id);
        if (open) expanded.add(m.id);
        else expanded.remove(m.id);
        RecyclerView.LayoutManager lmgr = attached.getLayoutManager();
        int top = h.itemView.getTop() - attached.getPaddingTop();
        notifyItemChanged(pos, PAYLOAD_EXPAND);
        if (lmgr instanceof LinearLayoutManager) {
            // opening: keep the message exactly where it is. closing: if its start had scrolled
            // out of view, bring the start back so the message does not vanish above the screen
            int offset = open ? top : Math.max(top, Util.dp(attached.getContext(), 4));
            ((LinearLayoutManager) lmgr).scrollToPositionWithOffset(pos, offset);
        }
    }

    public static int iconFor(String cat) {
        switch (cat) {
            case "Images":
                return R.drawable.ic_image;
            case "Videos":
                return R.drawable.ic_video;
            case "Audio":
                return R.drawable.ic_audio;
            case "APKs":
                return R.drawable.ic_apk;
            default:
                return R.drawable.ic_file;
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        final MaterialCardView card;
        final TextView text, name, size, meta, day, more, ext;
        final MediaGridView grid;
        ValueAnimator selAnim, flashAnim, softAnim;
        final View fileRow, fileIconBox, thumbWrap, row, wrap;
        final ImageView icon, play, sel, voiceBtn;
        final ShapeableImageView thumb;
        final SeekBar seek;
        final TextView voiceTime;
        final View voiceRow;
        long boundId = -1;
        final View receiptBox;
        final ImageView receiptIcon;
        ValueAnimator receiptAnim;
        long receiptBound = -1;
        int receiptLevel = -1;
        int mediaMaxW;
        float mediaRatio = 4f / 3f;
        boolean seeking = false;
        final TextView pct;
        boolean moving, boundOut;
        long boundSize;
        int shownPct = -1;
        final com.google.android.material.progressindicator.CircularProgressIndicator ring;
        final TextView speed;

        VH(@NonNull View v) {
            super(v);
            card = v.findViewById(R.id.card);
            text = v.findViewById(R.id.tvText);
            grid = v.findViewById(R.id.grid);
            more = v.findViewById(R.id.tvMore);
            fileRow = v.findViewById(R.id.fileRow);
            fileIconBox = v.findViewById(R.id.fileIconBox);
            ext = v.findViewById(R.id.tvExt);
            icon = v.findViewById(R.id.ivFile);
            thumbWrap = v.findViewById(R.id.thumbWrap);
            thumb = v.findViewById(R.id.ivThumb);
            play = v.findViewById(R.id.ivPlay);
            name = v.findViewById(R.id.tvName);
            size = v.findViewById(R.id.tvSize);
            pct = v.findViewById(R.id.tvPct);
            ring = v.findViewById(R.id.ring);
            speed = v.findViewById(R.id.tvSpeed);
            meta = v.findViewById(R.id.tvMeta);
            receiptBox = v.findViewById(R.id.receiptBox);
            receiptIcon = v.findViewById(R.id.ivReceipt);
            day = v.findViewById(R.id.tvDay);
            row = v.findViewById(R.id.row);
            wrap = v.findViewById(R.id.wrap);
            sel = v.findViewById(R.id.ivSel);
            voiceRow = v.findViewById(R.id.voiceRow);
            voiceBtn = v.findViewById(R.id.ivVoiceBtn);
            seek = v.findViewById(R.id.seekVoice);
            voiceTime = v.findViewById(R.id.tvVoiceTime);
        }
    }
}

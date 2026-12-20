package com.quickchat.app;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public class MediaAdapter extends RecyclerView.Adapter<MediaAdapter.VH> {
    public static final int IMAGE = 0, VIDEO = 1, AUDIO = 2, LINK = 3, APK = 4, DOC = 5;
    private static final Object SEL = new Object();
    private static final Interpolator EASE = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);

    public static class Item {
        final long id;
        final int kind;
        final String title, sub, uri, mime, thumb;
        final long time;
        /** id of the chat message behind this entry; true if its file is stored on this phone by QuickChat (received). */
        long msgId;
        boolean onPhone, isFolder;

        Item(long id, int kind, String title, String sub, String uri, String mime, long time, String thumb) {
            this.thumb = thumb;
            this.id = id;
            this.kind = kind;
            this.title = title;
            this.sub = sub;
            this.uri = uri;
            this.mime = mime;
            this.time = time;
        }
    }

    public interface Click {
        void onClick(Item i);
    }

    public interface LongClick {
        void onLongClick(Item i, View anchor);
    }

    public interface SelectionListener {
        void onSelectionChanged(int count, boolean selecting);
    }

    private final Click click;
    private LongClick longClick;
    private SelectionListener selListener;
    private final List<Item> items = new ArrayList<>();
    private final Set<Long> sel = new LinkedHashSet<>();
    private boolean selecting;
    private boolean grid;

    public MediaAdapter(Click c) {
        click = c;
    }

    public void setLongClick(LongClick l) {
        longClick = l;
    }

    public void setSelectionListener(SelectionListener l) {
        selListener = l;
    }

    public void setGrid(boolean g) {
        grid = g;
    }

    public void submit(List<Item> l) {
        items.clear();
        items.addAll(l);
        if (selecting) {                       // entries that are gone leave the selection
            Set<Long> ids = new LinkedHashSet<>();
            for (Item i : items) ids.add(i.id);
            boolean changed = sel.retainAll(ids);
            if (sel.isEmpty()) selecting = false;
            if (changed || !selecting) fire();
        }
        notifyDataSetChanged();
    }

    // ------------------------------------------------------------------ selection

    public boolean isSelecting() {
        return selecting;
    }

    public int selectedCount() {
        return sel.size();
    }

    public List<Item> selectedItems() {
        List<Item> out = new ArrayList<>();
        for (Item i : items) if (sel.contains(i.id)) out.add(i);
        return out;
    }

    /** Long press: starts selecting (or toggles when already selecting). Links cannot be selected. */
    public void beginOrToggle(Item it) {
        if (it.kind == LINK) return;
        selecting = true;
        toggle(it);
    }

    public void toggle(Item it) {
        if (it.kind == LINK) return;
        if (!sel.remove(it.id)) sel.add(it.id);
        if (sel.isEmpty()) selecting = false;
        int pos = items.indexOf(it);
        if (pos >= 0) notifyItemChanged(pos, SEL);
        fire();
    }

    public void selectAll() {
        selecting = true;
        for (Item i : items) if (i.kind != LINK) sel.add(i.id);
        if (sel.isEmpty()) selecting = false;
        notifyItemRangeChanged(0, items.size(), SEL);
        fire();
    }

    public long[] selectedIds() {
        long[] out = new long[sel.size()];
        int k = 0;
        for (Long l : sel) out[k++] = l;
        return out;
    }

    /** Re-selects entries after the screen was recreated (ids that no longer exist are ignored). */
    public void restoreSelection(long[] ids) {
        Set<Long> want = new LinkedHashSet<>();
        for (long l : ids) want.add(l);
        for (Item i : items) if (i.kind != LINK && want.contains(i.id)) sel.add(i.id);
        if (sel.isEmpty()) return;
        selecting = true;
        notifyItemRangeChanged(0, items.size(), SEL);
        fire();
    }

    public void clearSelection() {
        if (!selecting && sel.isEmpty()) return;
        selecting = false;
        sel.clear();
        notifyItemRangeChanged(0, items.size(), SEL);
        fire();
    }

    private void fire() {
        if (selListener != null) selListener.onSelectionChanged(sel.size(), selecting);
    }

    // ------------------------------------------------------------------ adapter

    @Override
    public int getItemCount() {
        return items.size();
    }

    @Override
    public int getItemViewType(int position) {
        return grid ? 1 : 0;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup p, int type) {
        return new VH(LayoutInflater.from(p.getContext())
                .inflate(type == 1 ? R.layout.item_media_grid : R.layout.item_media_row, p, false));
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position, @NonNull List<Object> payloads) {
        if (!payloads.isEmpty()) {            // only the selection changed: animate it, nothing is re-loaded
            applySel(h, items.get(position), true);
            return;
        }
        super.onBindViewHolder(h, position, payloads);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        Item it = items.get(position);
        h.itemView.setOnClickListener(v -> {
            if (selecting) toggle(it);
            else click.onClick(it);
        });
        h.itemView.setOnLongClickListener(v -> {
            if (longClick == null) return false;
            longClick.onLongClick(it, v);
            return true;
        });
        boolean media = it.kind == IMAGE || it.kind == VIDEO;
        if (h.badge != null) {
            h.badge.setVisibility(it.kind == VIDEO ? View.VISIBLE : View.GONE);
            Thumbs.load(h.thumb, it.uri, it.thumb, 0, it.kind == VIDEO, 360);
            applySel(h, it, false);
            return;
        }
        h.title.setText(it.title);
        h.sub.setText(it.sub);
        android.view.ViewGroup.LayoutParams ilp = h.icon.getLayoutParams();
        if (it.kind == LINK) {   // links keep the plain themed glyph
            h.icon.setImageResource(R.drawable.ic_link);
            h.icon.setImageTintList(android.content.res.ColorStateList.valueOf(com.google.android.material.color.MaterialColors
                    .getColor(h.icon, com.google.android.material.R.attr.colorOnSecondaryContainer)));
            ilp.width = ilp.height = Util.dp(h.icon.getContext(), 26);
        } else {   // same file-type artwork as the File Manager
            String cat = it.kind == IMAGE ? "Images" : it.kind == VIDEO ? "Videos" : it.kind == AUDIO ? "Audio"
                    : it.kind == APK ? "APKs" : "";
            int art = FileIcons.forName(it.title, cat);
            h.icon.setImageResource(art);
            h.icon.setImageTintList(null);
            ilp.width = ilp.height = Util.dp(h.icon.getContext(), FileIcons.big(art) ? 40 : 36);
        }
        h.icon.setLayoutParams(ilp);
        if (media) {
            h.thumb.setVisibility(View.VISIBLE);
            Thumbs.load(h.thumb, it.uri, it.thumb, 0, it.kind == VIDEO, 160);
        } else {
            h.thumb.setVisibility(View.GONE);
            h.thumb.setTag(null);
        }
        applySel(h, it, false);
    }

    private void applySel(VH h, Item it, boolean animate) {
        boolean on = sel.contains(it.id);
        h.itemView.setActivated(on);
        if (h.box == null) {                  // list row: the round tick takes the place of the icon / picture
            float a = on ? 0f : 1f;
            h.icon.animate().cancel();
            h.thumb.animate().cancel();
            if (animate) {
                h.icon.animate().alpha(a).setDuration(150).start();
                h.thumb.animate().alpha(a).setDuration(150).start();
            } else {
                h.icon.setAlpha(a);
                h.thumb.setAlpha(a);
            }
        }
        if (h.check != null) {
            h.check.animate().cancel();
            if (!animate) {
                h.check.setVisibility(on ? View.VISIBLE : View.GONE);
                h.check.setScaleX(1f);
                h.check.setScaleY(1f);
                h.check.setAlpha(1f);
            } else if (on) {
                h.check.setVisibility(View.VISIBLE);
                h.check.setScaleX(0.3f);
                h.check.setScaleY(0.3f);
                h.check.setAlpha(0f);
                h.check.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(240).setInterpolator(EASE).start();
            } else {
                h.check.animate().scaleX(0.3f).scaleY(0.3f).alpha(0f).setDuration(150)
                        .withEndAction(() -> h.check.setVisibility(View.GONE)).start();
            }
        }
        if (h.box != null) {                  // picture shrinks a little inside its tile while selected
            float s = on ? 0.86f : 1f;
            h.box.animate().cancel();
            if (animate) h.box.animate().scaleX(s).scaleY(s).setDuration(220).setInterpolator(EASE).start();
            else {
                h.box.setScaleX(s);
                h.box.setScaleY(s);
            }
        }
        if (h.dim != null) {
            float a = on ? 0.25f : 0f;
            h.dim.animate().cancel();
            if (animate) h.dim.animate().alpha(a).setDuration(200).start();
            else h.dim.setAlpha(a);
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        final ImageView thumb, badge, icon, check;
        final TextView title, sub;
        final View box, dim;

        VH(@NonNull View v) {
            super(v);
            thumb = v.findViewById(R.id.ivThumb);
            badge = v.findViewById(R.id.ivBadge);
            icon = v.findViewById(R.id.ivIcon);
            check = v.findViewById(R.id.ivCheck);
            title = v.findViewById(R.id.tvTitle);
            sub = v.findViewById(R.id.tvSub);
            box = v.findViewById(R.id.gridBox);
            dim = v.findViewById(R.id.vDim);
        }
    }
}

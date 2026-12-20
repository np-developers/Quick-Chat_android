package com.quickchat.app;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.quickchat.app.data.ChatEntity;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

public class ChatListAdapter extends ListAdapter<ChatEntity, ChatListAdapter.VH> {
    public interface Listener {
        void onClick(ChatEntity c);

        void onLongClick(ChatEntity c);
    }

    private final Listener listener;
    private Set<String> connected = new HashSet<>();
    private Set<String> selected = new HashSet<>();

    public ChatListAdapter(Listener l) {
        super(new DiffUtil.ItemCallback<ChatEntity>() {
            @Override
            public boolean areItemsTheSame(@NonNull ChatEntity a, @NonNull ChatEntity b) {
                return a.deviceId.equals(b.deviceId);
            }

            @Override
            public boolean areContentsTheSame(@NonNull ChatEntity a, @NonNull ChatEntity b) {
                return Objects.equals(a.name, b.name) && Objects.equals(a.lastMessage, b.lastMessage)
                        && a.lastTime == b.lastTime && a.unread == b.unread && a.pinned == b.pinned;
            }
        });
        this.listener = l;
    }

    private static final Object PAYLOAD_ONLINE = new Object();
    private static final Object PAYLOAD_SEL = new Object();

    /** Live: only the small green dot of the rows is refreshed, the moment a link comes or goes. */
    public void setConnected(Set<String> s) {
        connected = s == null ? new HashSet<>() : s;
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_ONLINE);
    }

    /** Selection mode: only the rows whose state changed are animated. */
    public void setSelected(Set<String> s) {
        Set<String> next = new HashSet<>(s);
        Set<String> changed = new HashSet<>(selected);
        changed.removeAll(next);
        Set<String> added = new HashSet<>(next);
        added.removeAll(selected);
        changed.addAll(added);
        selected = next;
        for (int i = 0; i < getItemCount(); i++) {
            if (changed.contains(getItem(i).deviceId)) notifyItemChanged(i, PAYLOAD_SEL);
        }
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position, @NonNull java.util.List<Object> payloads) {
        if (payloads.contains(PAYLOAD_SEL)) {
            applySelection(h, selected.contains(getItem(position).deviceId), true);
            return;
        }
        if (payloads.contains(PAYLOAD_ONLINE)) {
            String id = getItem(position).deviceId;
            h.online.setVisibility(connected.contains(id) && !selected.contains(id) ? View.VISIBLE : View.GONE);
            return;
        }
        super.onBindViewHolder(h, position, payloads);
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new VH(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_chat, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        ChatEntity c = getItem(position);
        h.id = c.deviceId;
        // a row that came back after a cancelled swipe: normal look (ripple, no swipe card) and in place
        h.card.setBackgroundResource(R.drawable.bg_row_ripple);
        h.itemView.setTranslationX(0f);
        Util.styleAvatar(h.avatar, c.name, c.deviceId);
        h.name.setText(c.name);
        h.last.setText(c.lastMessage == null || c.lastMessage.isEmpty() ? "No messages yet" : c.lastMessage);
        h.time.setText(Util.time(c.lastTime));
        boolean unread = c.unread > 0;
        int style = unread ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL;
        h.name.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL);   // name is never bold
        h.last.setTypeface(h.last.getTypeface(), style);
        h.time.setTypeface(h.time.getTypeface(), style);
        h.unread.setVisibility(unread ? View.VISIBLE : View.GONE);
        h.unread.setText(c.unread > 99 ? "99+" : String.valueOf(c.unread));
        h.pin.setVisibility(c.pinned ? View.VISIBLE : View.GONE);
        applySelection(h, selected.contains(c.deviceId), false);
        h.itemView.setOnClickListener(v -> listener.onClick(c));
        h.itemView.setOnLongClickListener(v -> {
            listener.onLongClick(c);
            return true;
        });
    }

    /** Circle with a tick replaces the avatar, the row gets a rounded highlight. */
    private void applySelection(VH h, boolean on, boolean animate) {
        h.check.animate().cancel();
        h.selBg.animate().cancel();
        boolean isOnline = connected.contains(h.id);
        h.online.setVisibility(isOnline && !on ? View.VISIBLE : View.GONE);
        if (!animate) {
            h.check.setVisibility(on ? View.VISIBLE : View.GONE);
            h.check.setAlpha(1f);
            h.check.setScaleX(1f);
            h.check.setScaleY(1f);
            h.selBg.setAlpha(on ? 1f : 0f);
            return;
        }
        // smooth fade + a very small grow from 88% to 100% (never above 100%: nothing gets clipped, no bounce)
        PathInterpolator ease = new PathInterpolator(0.2f, 0f, 0f, 1f);
        if (on) {
            h.check.setVisibility(View.VISIBLE);
            h.check.setAlpha(0f);
            h.check.setScaleX(0.88f);
            h.check.setScaleY(0.88f);
            h.check.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200)
                    .setInterpolator(ease).start();
            h.selBg.animate().alpha(1f).setDuration(200).setInterpolator(ease).start();
        } else {
            h.check.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(140)
                    .setInterpolator(ease)
                    .withEndAction(() -> {
                        if (!selected.contains(h.id)) {
                            h.check.setVisibility(View.GONE);
                            h.check.setAlpha(1f);
                            h.check.setScaleX(1f);
                            h.check.setScaleY(1f);
                        }
                    }).start();
            h.selBg.animate().alpha(0f).setDuration(180).setInterpolator(ease).start();
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView avatar, name, last, time, unread;
        final View online, selBg, card;
        final ImageView check, pin;
        String id = "";

        VH(@NonNull View v) {
            super(v);
            avatar = v.findViewById(R.id.tvAvatar);
            name = v.findViewById(R.id.tvName);
            last = v.findViewById(R.id.tvLast);
            time = v.findViewById(R.id.tvTime);
            unread = v.findViewById(R.id.tvUnread);
            online = v.findViewById(R.id.vOnline);
            selBg = v.findViewById(R.id.vSelBg);
            card = v.findViewById(R.id.rowCard);
            check = v.findViewById(R.id.ivCheck);
            pin = v.findViewById(R.id.ivPin);
        }
    }
}

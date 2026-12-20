package com.quickchat.app;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Devices of the Connect tab in two sections: "Connected" (phones I have a link with) and "Others"
 * (phones found by the search). Rows are identified by the phone's device id (not by the Nearby endpoint id,
 * which can change when a search restarts), so a restarted search never removes and re-adds a row: the name
 * stays put and nothing flickers. The shown name (rename from the Chats tab wins) is part of the row itself,
 * so it is decided before the row is drawn and never flips afterwards.
 */
public class PeerAdapter extends ListAdapter<PeerAdapter.Row, RecyclerView.ViewHolder> {
    public interface Click {
        void onClick(Peer p, boolean connected);
    }

    private static final int HEADER = 0, PEER = 1;

    /** One line of the list: a section heading or a phone. */
    public static class Row {
        final int type;
        final String id;         // stable identity
        final String title;      // heading text, or the name to show for a phone
        final Peer peer;         // null for a heading
        final boolean connected;

        Row(int type, String id, String title, Peer peer, boolean connected) {
            this.type = type;
            this.id = id;
            this.title = title;
            this.peer = peer;
            this.connected = connected;
        }
    }

    private final Click click;

    public PeerAdapter(Click click) {
        super(new DiffUtil.ItemCallback<Row>() {
            @Override
            public boolean areItemsTheSame(@NonNull Row a, @NonNull Row b) {
                return a.id.equals(b.id);
            }

            @Override
            public boolean areContentsTheSame(@NonNull Row a, @NonNull Row b) {
                if (a.type != b.type || a.connected != b.connected || !a.title.equals(b.title)) return false;
                // endpointId too: the click must always use the newest endpoint of that phone
                return a.peer == null || (a.peer.connecting == b.peer.connecting
                        && a.peer.endpointId.equals(b.peer.endpointId));
            }
        });
        this.click = click;
    }

    /**
     * Builds the sections and shows them. "Connected" lists the phones with a link, "Others" the rest.
     * Headings are only shown when they tell something: "Connected" when at least one phone is connected,
     * "Others" when there is a connected section to tell it apart from.
     *
     * @param names deviceId -> name the user gave in the Chats tab (wins over the advertised name)
     */
    public void submit(List<Peer> peers, Map<String, String> names) {
        List<Row> conn = new ArrayList<>(), others = new ArrayList<>();
        if (peers != null) {
            for (Peer p : peers) {
                String shown = names != null && names.containsKey(p.deviceId) ? names.get(p.deviceId) : p.name;
                Row r = new Row(PEER, "p:" + p.deviceId, shown, p, p.connected);
                (p.connected ? conn : others).add(r);
            }
        }
        List<Row> rows = new ArrayList<>();
        if (!conn.isEmpty()) {
            rows.add(new Row(HEADER, "h:connected", "Connected", null, false));
            rows.addAll(conn);
        }
        if (!others.isEmpty()) {
            if (!conn.isEmpty()) rows.add(new Row(HEADER, "h:others", "Others", null, false));
            rows.addAll(others);
        }
        submitList(rows);
    }

    /** A profile photo arrived / changed: redraw the avatars in place (no flicker, rows stay). */
    public void refreshPhotos() {
        if (getItemCount() > 0) notifyItemRangeChanged(0, getItemCount(), "photo");
    }

    @Override
    public int getItemViewType(int position) {
        return getItem(position).type;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater in = LayoutInflater.from(parent.getContext());
        if (viewType == HEADER) {
            return new HeaderVH(in.inflate(R.layout.item_peer_header, parent, false));
        }
        return new VH(in.inflate(R.layout.item_peer, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        Row r = getItem(position);
        if (holder instanceof HeaderVH) {
            ((HeaderVH) holder).title.setText(r.title);
            return;
        }
        VH h = (VH) holder;
        Peer p = r.peer;
        Util.styleAvatar(h.avatar, r.title, p.deviceId);
        h.name.setText(r.title);
        h.sub.setText(r.connected ? "Connected - tap to open chat"
                : p.connecting ? "Connecting..." : "Tap to connect");
        h.itemView.setOnClickListener(v -> click.onClick(p, r.connected));
    }

    static class HeaderVH extends RecyclerView.ViewHolder {
        final TextView title;

        HeaderVH(@NonNull View v) {
            super(v);
            title = v.findViewById(R.id.tvHeader);
        }
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView avatar, name, sub;

        VH(@NonNull View v) {
            super(v);
            avatar = v.findViewById(R.id.tvAvatar);
            name = v.findViewById(R.id.tvName);
            sub = v.findViewById(R.id.tvSub);
        }
    }
}

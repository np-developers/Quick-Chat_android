package com.quickchat.app;

import android.content.Context;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

/** Rows of the shared-files list (the "Selected files" card and the full list page use the same ones). */
final class ShareRows {
    private ShareRows() {
    }

    static View file(LayoutInflater li, ViewGroup parent, ShareHolder.Item it) {
        View row = li.inflate(R.layout.item_share_file, parent, false);
        ((TextView) row.findViewById(R.id.shName)).setText(it.name);
        if (it.folder) {
            int n = it.count;
            ((TextView) row.findViewById(R.id.shSize)).setText(n <= 0 ? "Folder"
                    : n + (n == 1 ? " file" : " files") + (it.size > 0 ? " · " + Util.size(it.size) : ""));
            icon(row, "Folders", "", it.name);
            return row;
        }
        ((TextView) row.findViewById(R.id.shSize)).setText(it.size > 0 ? Util.size(it.size) : "");
        ImageView thumb = row.findViewById(R.id.shThumb);
        boolean video = "Videos".equals(it.cat);
        if ("Images".equals(it.cat) || video) {
            thumb.setVisibility(View.VISIBLE);
            row.findViewById(R.id.shIconBox).setVisibility(View.GONE);
            row.findViewById(R.id.shPlay).setVisibility(video ? View.VISIBLE : View.GONE);
            Thumbs.load(thumb, it.original.toString(), null, 0, video, 160);
        } else {
            icon(row, it.cat, Util.ext(it.name), it.name);
        }
        return row;
    }

    static View text(LayoutInflater li, ViewGroup parent, String text) {
        View row = li.inflate(R.layout.item_share_file, parent, false);
        ((TextView) row.findViewById(R.id.shName)).setText(text);
        ((TextView) row.findViewById(R.id.shSize)).setText(text.length() + " characters");
        icon(row, "Documents", "TXT", "text.txt");
        return row;
    }

    /** "+N others" row: tapping it opens the full list. */
    static View more(LayoutInflater li, ViewGroup parent, int others) {
        Context c = parent.getContext();
        View row = li.inflate(R.layout.item_share_file, parent, false);
        row.findViewById(R.id.shThumb).setVisibility(View.GONE);
        row.findViewById(R.id.shPlay).setVisibility(View.GONE);
        View box = row.findViewById(R.id.shIconBox);
        box.setVisibility(View.VISIBLE);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(Util.dp(c, 12));
        g.setColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorPrimaryContainer, 0));
        box.setBackground(g);
        row.findViewById(R.id.shIcon).setVisibility(View.GONE);
        TextView n = row.findViewById(R.id.shExt);
        n.setText("+" + others);
        n.setTextSize(16);
        n.setTextColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorOnPrimaryContainer, 0));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) n.getLayoutParams();
        lp.gravity = Gravity.CENTER;
        lp.bottomMargin = 0;
        n.setLayoutParams(lp);
        ((TextView) row.findViewById(R.id.shName)).setText(others == 1 ? "+1 other" : "+" + others + " others");
        ((TextView) row.findViewById(R.id.shSize)).setText("Tap to see all");
        row.setClickable(true);
        row.setFocusable(true);
        return row;
    }

    private static void icon(View row, String cat, String ext, String name) {
        Context c = row.getContext();
        row.findViewById(R.id.shThumb).setVisibility(View.GONE);
        row.findViewById(R.id.shPlay).setVisibility(View.GONE);
        View box = row.findViewById(R.id.shIconBox);
        box.setVisibility(View.VISIBLE);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(Util.dp(c, 12));
        g.setColor(MaterialColors.getColor(c, com.google.android.material.R.attr.colorSurfaceContainerHighest, 0));
        box.setBackground(g);
        ImageView iv = row.findViewById(R.id.shIcon);
        int art = "Folders".equals(cat) ? FileIcons.folder() : FileIcons.forName(name, cat);
        iv.setImageResource(art);
        iv.setImageTintList(null);
        iv.setVisibility(View.VISIBLE);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) iv.getLayoutParams();
        lp.width = lp.height = Util.dp(c, FileIcons.big(art) ? 40 : 34);
        lp.gravity = Gravity.CENTER;
        lp.topMargin = 0;
        iv.setLayoutParams(lp);
        row.findViewById(R.id.shExt).setVisibility(View.GONE);
    }
}

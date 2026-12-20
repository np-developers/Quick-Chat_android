package com.quickchat.app;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.color.MaterialColors;

import java.util.List;

/** Full list of the files being shared (opened from "+N others"). Close button at the top. */
public class ShareFilesActivity extends BaseActivity {
    private LinearLayout list;
    private MaterialToolbar tb;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_share_files);
        int bar = Util.bgColor(this);
        getWindow().setStatusBarColor(bar);
        setNavBarColor(bar);
        tb = findViewById(R.id.toolbar);
        list = findViewById(R.id.list);
        tb.setNavigationOnClickListener(v -> finish());
        // sent / cleared meanwhile: nothing to show any more
        ShareHolder.changed.observe(this, n -> bind());
    }

    private void bind() {
        if (!ShareHolder.active()) {
            finish();
            return;
        }
        List<ShareHolder.Item> items = ShareHolder.items();
        tb.setTitle(items.size() == 1 ? "1 file" : items.size() + " files");
        list.removeAllViews();
        LayoutInflater li = LayoutInflater.from(this);
        if (items.isEmpty()) {
            list.addView(ShareRows.text(li, list, ShareHolder.text()));
            return;
        }
        for (ShareHolder.Item it : items) list.addView(ShareRows.file(li, list, it));
    }
}

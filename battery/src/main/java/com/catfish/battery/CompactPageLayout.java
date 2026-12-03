package com.catfish.battery;

import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** Reflow helpers for native pages. Callers keep their existing wide-window layout unchanged. */
final class CompactPageLayout {
    private CompactPageLayout() { }

    static void attachScrollable(FrameLayout parent, LinearLayout card, boolean compact) {
        if (!compact) {
            parent.addView(card, new FrameLayout.LayoutParams(-1, -1));
            return;
        }
        ScrollView scroll = new ScrollView(parent.getContext());
        scroll.setFillViewport(true);
        scroll.addView(card, new FrameLayout.LayoutParams(-1, -2));
        parent.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
    }

    static View horizontal(View rail) {
        HorizontalScrollView scroll = new HorizontalScrollView(rail.getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(rail, new FrameLayout.LayoutParams(-2, -2));
        return scroll;
    }

    static void addTile(ChargingUi ui, LinearLayout grid, View tile, int index) {
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row;
        if (index % 2 == 0) {
            row = ui.row();
            row.setWeightSum(2f);
            grid.addView(row, ChargingUi.fillWidth());
        } else row = (LinearLayout) grid.getChildAt(grid.getChildCount() - 1);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginEnd(ui.dp(index % 2 == 0 ? 12 : 0));
        lp.bottomMargin = ui.dp(12);
        row.addView(tile, lp);
    }
}

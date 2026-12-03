package com.catfish.battery;

import android.content.Context;
import android.content.ContextWrapper;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

/** Uses the activity's stable window snapshot; opening a keyboard never changes the layout family. */
final class ResponsiveUi {
    private ResponsiveUi() { }

    private static BatteryActivity activity(Context context) {
        for (Context c = context; c != null;) {
            if (c instanceof BatteryActivity) return (BatteryActivity) c;
            if (!(c instanceof ContextWrapper)) break;
            Context next = ((ContextWrapper) c).getBaseContext();
            if (next == c) break;
            c = next;
        }
        return null;
    }

    static boolean compact(Context context) {
        BatteryActivity a = activity(context);
        if (a != null) return a.compactLayout();
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        return WindowLayoutProfile.compact(dm.widthPixels, dm.heightPixels);
    }

    static int width(Context context) {
        BatteryActivity a = activity(context);
        return a == null ? context.getResources().getDisplayMetrics().widthPixels : a.usableWidth();
    }

    static int height(Context context) {
        BatteryActivity a = activity(context);
        return a == null ? context.getResources().getDisplayMetrics().heightPixels : a.usableHeight();
    }

    /** Reflows related blocks in compact pages without changing their values or listeners. */
    static void stack(LinearLayout row, int gapPx) {
        row.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < row.getChildCount(); i++) {
            View child = row.getChildAt(i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = i == 0 ? 0 : gapPx;
            child.setLayoutParams(lp);
        }
    }
}

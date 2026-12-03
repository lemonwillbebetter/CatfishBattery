package com.catfish.battery;

import android.content.Context;
import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

/**
 * Normalizes the activity's virtual density to the 2560 x 1344 dp design canvas (2560 x 1600 at 160 dpi with the car's
 * 96 px status bar and 160 px climate dock). On head units that ship the same physical screen at a higher DPI (such as
 * DX11-A1 at 256 dpi / 1.6x) this uses the same app scale as E245; on smaller or differently
 * proportioned landscape displays it scales uniformly by the tighter axis. Portrait windows retain system density
 * and reflow their native pages within the usable window.
 */
final class DisplayScale {
    /** Reference usable app window in dp (1 dp = 1 px on the 2560 x 1600 @ 160 dpi baseline cars). */
    static final int DESIGN_WIDTH_DP = 2560;
    static final int DESIGN_HEIGHT_DP = 1344;
    static final int BASE_DPI = 160;
    static final int MIN_DPI = 80;
    static final int MAX_DPI = 640;
    /** Ignore tiny post-layout rounding jitter; refine only when real insets move targetDpi noticeably. */
    static final int RECREATE_DPI_THRESHOLD = 3;

    /** Last actual content size, paired with the system measurement that needed correcting. */
    private static volatile Snapshot cachedContent;

    private DisplayScale() { }

    static final class Snapshot {
        final int boundsW, boundsH;
        final int usableW, usableH;
        final int systemDpi;
        final int targetDpi;
        final int reportedUsableW, reportedUsableH;

        Snapshot(int boundsW, int boundsH, int usableW, int usableH, int systemDpi, int targetDpi) {
            this(boundsW, boundsH, usableW, usableH, systemDpi, targetDpi, usableW, usableH);
        }

        private Snapshot(int boundsW, int boundsH, int usableW, int usableH, int systemDpi, int targetDpi,
                         int reportedUsableW, int reportedUsableH) {
            this.boundsW = boundsW;
            this.boundsH = boundsH;
            this.usableW = usableW;
            this.usableH = usableH;
            this.systemDpi = systemDpi;
            this.targetDpi = targetDpi;
            this.reportedUsableW = reportedUsableW;
            this.reportedUsableH = reportedUsableH;
        }

        boolean sameReportedGeometry(Snapshot other) {
            if (other == null) return false;
            return boundsW == other.boundsW
                    && boundsH == other.boundsH
                    && reportedUsableW == other.reportedUsableW
                    && reportedUsableH == other.reportedUsableH
                    && systemDpi == other.systemDpi;
        }

        boolean needsRecreation(Snapshot other) {
            return other != null && (WindowLayoutProfile.compact(usableW, usableH) != WindowLayoutProfile.compact(other.usableW, other.usableH)
                    || Math.abs(targetDpi - other.targetDpi) >= RECREATE_DPI_THRESHOLD);
        }

        Snapshot withContent(int width, int height) {
            return new Snapshot(boundsW, boundsH, width, height, systemDpi, WindowLayoutProfile.densityDpi(width, height, systemDpi),
                    reportedUsableW, reportedUsableH);
        }
    }

    /**
     * Pure JVM calculation: virtual DPI fitting the reference canvas inside the usable pixels,
     * subject to integer-DPI rounding and the supported density limits.
     */
    static int targetDensityDpi(int usableWidthPx, int usableHeightPx) {
        if (usableWidthPx <= 0 || usableHeightPx <= 0) return BASE_DPI;
        float scaleW = usableWidthPx / (float) DESIGN_WIDTH_DP;
        float scaleH = usableHeightPx / (float) DESIGN_HEIGHT_DP;
        int dpi = Math.round(Math.min(scaleW, scaleH) * BASE_DPI);
        return Math.max(MIN_DPI, Math.min(MAX_DPI, dpi));
    }

    /** Pure JVM resolver combining window bounds, insets and DisplayMetrics fallback into a {@link Snapshot}. */
    static Snapshot resolve(int boundsW, int boundsH, int insetL, int insetT, int insetR, int insetB,
                            int fallbackW, int fallbackH, int systemDpi) {
        int safeSysDpi = systemDpi > 0 ? systemDpi : BASE_DPI;
        int w, h;
        if (boundsW > 0 && boundsH > 0) {
            int l = Math.max(0, insetL), t = Math.max(0, insetT), r = Math.max(0, insetR), b = Math.max(0, insetB);
            w = boundsW - l - r;
            h = boundsH - t - b;
            // Before the window attaches, some ROMs report zero insets even though DisplayMetrics already excludes bars.
            if (l == 0 && r == 0 && fallbackW > 0 && fallbackW < w) w = fallbackW;
            if (t == 0 && b == 0 && fallbackH > 0 && fallbackH < h) h = fallbackH;
            if (w <= 0) w = fallbackW > 0 ? fallbackW : boundsW;
            if (h <= 0) h = fallbackH > 0 ? fallbackH : boundsH;
        } else {
            w = fallbackW;
            h = fallbackH;
            boundsW = w;
            boundsH = h;
        }
        return new Snapshot(boundsW, boundsH, w, h, safeSysDpi, WindowLayoutProfile.densityDpi(w, h, safeSysDpi));
    }

    /** Measures the current window's usable pixel bounds from {@code base} (safe to call in attachBaseContext). */
    static Snapshot measure(Context base) {
        DisplayMetrics dm = base.getResources().getDisplayMetrics();
        int fallbackW = dm.widthPixels;
        int fallbackH = dm.heightPixels;
        int systemDpi = dm.densityDpi;
        int boundsW = 0, boundsH = 0;
        int insetL = 0, insetT = 0, insetR = 0, insetB = 0;
        try {
            WindowManager wm = base.getSystemService(WindowManager.class);
            if (wm != null && Build.VERSION.SDK_INT >= 30) {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                Rect b = metrics.getBounds();
                boundsW = b.width();
                boundsH = b.height();
                Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                insetL = insets.left;
                insetT = insets.top;
                insetR = insets.right;
                insetB = insets.bottom;
            } else if (wm != null) {
                // Android 9 has no WindowMetrics. Use pixels, then refine with the window's stable bar insets.
                Point real = new Point();
                wm.getDefaultDisplay().getRealSize(real);
                boundsW = real.x;
                boundsH = real.y;
            }
        } catch (RuntimeException ignored) {
            // Non-visual context or OEM quirk: DisplayMetrics fallback still yields usable dimensions.
        }
        return resolveMeasured(boundsW, boundsH, insetL, insetT, insetR, insetB,
                fallbackW, fallbackH, systemDpi);
    }

    /** Pure measurement resolver, including the last attached window's content correction. */
    static Snapshot resolveMeasured(int boundsW, int boundsH, int insetL, int insetT, int insetR, int insetB,
                                    int fallbackW, int fallbackH, int systemDpi) {
        Snapshot reported = resolve(boundsW, boundsH, insetL, insetT, insetR, insetB,
                fallbackW, fallbackH, systemDpi);
        Snapshot cached = cachedContent;
        // An attached window is authoritative, including a real zero-inset / full-bounds layout. Feeding that
        // back through resolve() would mistake zero for "not known yet" and reapply the smaller fallback forever.
        // Nonzero but incomplete OEM insets must not discard the correction either. Only reuse it while the
        // reported geometry and system density still match, so real resizing / dock changes get measured afresh.
        if (cached != null && cached.sameReportedGeometry(reported)) return cached;
        cachedContent = null;
        return reported;
    }

    /**
     * Records actual post-attach content pixels. Returns {@code true} only when the
     * refined DPI differs from {@code current.targetDpi} by at least {@link #RECREATE_DPI_THRESHOLD}.
     */
    static boolean refineFromContent(Snapshot current, int width, int height) {
        if (current == null || width <= 0 || height <= 0
                || width > current.boundsW || height > current.boundsH) return false;
        Snapshot refined = current.withContent(width, height);
        cachedContent = refined;
        return current.needsRecreation(refined);
    }

    static boolean refineFromInsets(Snapshot current, int boundsW, int boundsH,
                                    int insetL, int insetT, int insetR, int insetB) {
        if (current == null || boundsW != current.boundsW || boundsH != current.boundsH
                || insetL < 0 || insetT < 0 || insetR < 0 || insetB < 0) return false;
        return refineFromContent(current, boundsW - insetL - insetR, boundsH - insetT - insetB);
    }

    static void clearCacheForTest() { cachedContent = null; }
}

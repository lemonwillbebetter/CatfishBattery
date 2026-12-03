package com.catfish.battery;

/** Pure window policy. Dimensions are stable usable pixels, before the activity's density override. */
final class WindowLayoutProfile {
    private WindowLayoutProfile() { }

    static boolean compact(int width, int height) {
        return width > 0 && height > 0 && height > width;
    }

    static int densityDpi(int width, int height, int systemDpi) {
        if (compact(width, height)) return Math.max(80, Math.min(640, systemDpi > 0 ? systemDpi : 160));
        return DisplayScale.targetDensityDpi(width, height);
    }

    static int columns(float availableWidth, float minimumWidth, float gap, int maximum) {
        if (availableWidth <= 0 || minimumWidth <= 0) return 1;
        return Math.max(1, Math.min(maximum, (int) ((availableWidth + gap) / (minimumWidth + gap))));
    }

    static int rows(int count, int columns) {
        return count <= 0 ? 0 : (count + Math.max(1, columns) - 1) / Math.max(1, columns);
    }

    static int schematicHeight(int width) {
        return Math.max(1, Math.round(Math.max(0, width) * SchematicGeometry.HEIGHT / (float) SchematicGeometry.WIDTH));
    }
}

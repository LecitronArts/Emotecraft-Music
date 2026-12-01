package dev.emotecraftmusic;

/** Music Studio's layout tokens in Minecraft GUI units, relative to the panel. */
record StudioLayout(int width, int height, int inset, boolean rail, boolean compactHeight, int bodyX, int bodyWidth,
                    int headingY, int toolbarY, int listY, int pagerY, int playerY, int rowHeight, int rowCount) {
    static final int CONTROL_HEIGHT = 20;
    static final int TRACK_STRIDE = 24;
    static final int GAP = 6;
    static final int RAIL_WIDTH = 92;
    static final int PLAYER_HEIGHT = 38;
    static final int HEADER_CENTER_Y = 17;
    static final int BADGE_SIZE = 24;
    static final int CONTENT_TEXT_INSET = 4;

    static StudioLayout fit(int viewportWidth, int viewportHeight) {
        int width = fitExtent(viewportWidth, 448, 304);
        int height = fitExtent(viewportHeight, 266, 202);
        int inset = width >= 352 ? 12 : 8;
        boolean compact = height < (width >= 352 ? 202 : 220);
        boolean rail = width >= 352 && !compact;
        int bodyX = rail ? RAIL_WIDTH + inset : inset;
        int headingY = rail ? 47 + GAP : 57;
        int toolbarY = compact ? 51 : headingY + 15;
        int listY = toolbarY + CONTROL_HEIGHT + (compact ? 4 : 10);
        int playerY = rail ? 2 : height - PLAYER_HEIGHT - 2;
        int pagerY = compact ? centeredTop(HEADER_CENTER_Y, CONTROL_HEIGHT)
                : (rail ? height - inset : playerY - GAP) - CONTROL_HEIGHT;
        int rowHeight = compact ? 19 : 21;
        int listEnd = compact ? playerY : pagerY;
        int rowCount = rowsBetween(listY, listEnd, rowHeight);
        return new StudioLayout(width, height, inset, rail, compact, bodyX, width - bodyX - inset,
                headingY, toolbarY, listY, pagerY, playerY, rowHeight, rowCount);
    }

    private static int fitExtent(int viewport, int maximum, int compactTarget) {
        // Leave breathing room without spending scarce space on margins in compact viewports.
        int margin = Math.clamp(viewport - compactTarget, 12, Math.max(12, viewport / 7));
        return Math.min(maximum, viewport - margin);
    }

    boolean showRailSubtitle() {
        return rail && height >= 226;
    }

    int navY(int index, int count) {
        if (!rail) return 28;
        int top = showRailSubtitle() ? 65 : 46;
        int step = Math.min(22, (railToolsY() - CONTROL_HEIGHT - 2 - top) / Math.max(1, count - 1));
        return top + index * step;
    }

    int railToolsY() { return height - inset - CONTROL_HEIGHT; }

    int listBottom() {
        return compactHeight ? playerY : pagerY;
    }

    int sourceActionsHeight() {
        return compactHeight && rowsBetween(toolbarY + 2 * CONTROL_HEIGHT + 9, listBottom(), rowHeight) == 0
                ? 18 : CONTROL_HEIGHT;
    }

    int sourceActionsY() {
        return toolbarY + CONTROL_HEIGHT + (sourceActionsHeight() < CONTROL_HEIGHT ? 2 : 5);
    }

    int sourceListY() {
        return sourceActionsY() + sourceActionsHeight()
                + (compactHeight ? (sourceActionsHeight() < CONTROL_HEIGHT ? 2 : 4) : 10);
    }

    int trackStride(int start, int end) {
        return Math.max(rowHeight, Math.min(TRACK_STRIDE, end - start - 3));
    }

    static int rowsBetween(int start, int end, int height) {
        return Math.max(0, (end - start - 3) / height);
    }

    static int centeredTop(int center, int extent) {
        return center - extent / 2;
    }

    static int maxOffset(int items, int visible) {
        return visible <= 0 ? 0 : Math.max(0, items - visible);
    }
}

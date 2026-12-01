package dev.emotecraftmusic;

/** The visible window and keyboard selection of the filtered search history. */
final class SearchHistoryViewport {
    private int count, rows, offset;
    private int selected = -1;

    void update(int count, int limit, boolean reset) {
        this.count = count;
        rows = Math.min(count, limit);
        offset = reset ? 0 : Math.min(offset, maxOffset());
        selected = -1;
    }

    int rows() { return rows; }
    int offset() { return offset; }
    int maxOffset() { return Math.max(0, count - rows); }
    int selected() { return selected; }
    void clearSelection() { selected = -1; }
    int indexAt(int row) { return row >= 0 && row < rows ? offset + row : -1; }

    void scroll(int delta) {
        offset = Math.clamp(offset + delta, 0, maxOffset());
        if (selected < offset || selected >= offset + rows) clearSelection();
    }

    void moveSelection(int direction) {
        if (rows == 0) return;
        select(selected < 0 ? (direction > 0 ? offset : offset + rows - 1) : selected + direction);
    }

    void select(int index) {
        if (rows == 0) return;
        selected = Math.clamp(index, 0, count - 1);
        offset = Math.clamp(offset, Math.max(0, selected - rows + 1), Math.min(selected, maxOffset()));
    }
}

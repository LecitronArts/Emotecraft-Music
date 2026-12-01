package dev.emotecraftmusic;

import java.nio.file.Files;

final class SearchHistorySmoke {
    public static void main(String[] args) throws Exception {
        var path = Files.createTempFile("search-history-smoke", ".txt");
        try {
            var history = new SearchHistory(path);
            for (int i = 0; i < 52; i++) history.record("Song " + i);
            var matches = history.matching(" sOnG ");
            require(matches.size() == 50 && matches.getFirst().equals("Song 51")
                    && matches.getLast().equals("Song 2"), "All retained matches are available in recency order");
            var view = new SearchHistoryViewport();
            view.update(matches.size(), 5, true);
            require(view.rows() == 5 && view.indexAt(5) == -1, "Only five rows are displayed/hittable");
            for (int i = 0; i < 50; i++) {
                view.moveSelection(1);
                require(view.selected() == i && i >= view.offset() && i < view.offset() + view.rows(),
                        "Down walks the entire history and keeps selection visible");
            }
            require(view.offset() == 45 && view.indexAt(4) == 49, "Bottom row maps to the oldest match");
            view.moveSelection(1);
            require(view.selected() == 49, "Down stops at the end");
            view.scroll(-2);
            require(view.selected() == -1 && view.indexAt(0) == 43, "Wheel scrolls rows and clears hidden selection");
            view.moveSelection(-1);
            require(view.selected() == 47, "Up resumes from the bottom visible row after scrolling");
            view.scroll(50);
            history.remove(matches.getLast());
            view.update(history.matching("").size(), 5, false);
            view.select(49);
            require(view.offset() == 44 && view.selected() == 48, "Deletion clamps viewport and selection");
            view.update(history.matching("Song 51").size(), 5, true);
            require(view.rows() == 1 && view.offset() == 0 && view.selected() == -1, "New filter starts at top");
            view.update(0, 5, true);
            view.moveSelection(1);
            require(view.rows() == 0 && view.indexAt(0) == -1 && view.selected() == -1, "Empty history has no selection");
            System.out.println("PASS: search history wheel, keyboard, deletion and filtering");
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

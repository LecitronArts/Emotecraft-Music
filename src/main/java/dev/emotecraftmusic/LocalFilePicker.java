package dev.emotecraftmusic;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

import java.awt.EventQueue;
import java.awt.FileDialog;
import java.awt.Frame;
import java.io.File;
import java.util.function.BiConsumer;

public final class LocalFilePicker {
    private static final int EXPLORER = 0x00080000;
    private static final int FILE_MUST_EXIST = 0x00001000;
    private static final int PATH_MUST_EXIST = 0x00000800;
    private static final int NO_CHANGE_DIR = 0x00000008;
    private static final int BUFFER_LENGTH = 32768;
    private static final String AUDIO_PATTERNS = "*.mp3;*.wav;*.flac;*.m4a;*.aac;*.opus;*.ogg;*.aiff;*.wma;*.webm";

    private LocalFilePicker() {}

    record Labels(String title, String audio, String all) {}

    static void choose(Labels labels, BiConsumer<File, Boolean> complete) {
        choose(labels, AUDIO_PATTERNS, complete);
    }

    static void choose(Labels labels, String patterns, BiConsumer<File, Boolean> complete) {
        if (Platform.isWindows()) {
            HWND foreground = User32.INSTANCE.GetForegroundWindow();
            var process = new IntByReference();
            if (foreground != null) User32.INSTANCE.GetWindowThreadProcessId(foreground, process);
            HWND owner = process.getValue() == ProcessHandle.current().pid() ? foreground : null;
            Thread.ofPlatform().daemon().name("emusic-file-picker").start(() -> {
                File selected;
                try { selected = windows(owner, labels, patterns); }
                catch (RuntimeException | LinkageError e) { complete.accept(null, true); return; }
                complete.accept(selected, false);
            });
        } else {
            EventQueue.invokeLater(() -> {
                File selected;
                try { selected = awt(labels, patterns); }
                catch (RuntimeException | LinkageError | java.awt.AWTError e) { complete.accept(null, true); return; }
                complete.accept(selected, false);
            });
        }
    }

    private static File windows(HWND owner, Labels labels, String patterns) {
        var library = Native.load("comdlg32", Dialogs.class);
        var config = new OpenFileName();
        var suffixes = labels.audio() + "\0" + patterns + "\0"
                + labels.all() + "\0*.*\0";
        try (var buffer = new Memory((long) BUFFER_LENGTH * Native.WCHAR_SIZE);
             var filter = new Memory((long) (suffixes.length() + 1) * Native.WCHAR_SIZE)) {
            buffer.clear();
            filter.setWideString(0, suffixes);
            config.size = config.size();
            config.owner = owner;
            config.file = buffer;
            config.maxFile = BUFFER_LENGTH;
            config.filter = filter;
            config.filterIndex = 1;
            config.title = new WString(labels.title());
            config.flags = EXPLORER | FILE_MUST_EXIST | PATH_MUST_EXIST | NO_CHANGE_DIR;
            if (library.GetOpenFileNameW(config) != 0) return new File(buffer.getWideString(0));
            int error = library.CommDlgExtendedError();
            if (error != 0) throw new IllegalStateException("Windows file picker error " + error);
            return null;
        }
    }

    private static File awt(Labels labels, String patterns) {
        var dialog = new FileDialog((Frame) null, labels.title(), FileDialog.LOAD);
        try {
            if (!AUDIO_PATTERNS.equals(patterns)) {
                var suffixes = java.util.Arrays.stream(patterns.split(";"))
                        .filter(pattern -> pattern.startsWith("*.")).map(pattern -> pattern.substring(1))
                        .map(suffix -> suffix.toLowerCase(java.util.Locale.ROOT)).toList();
                dialog.setFilenameFilter((dir, name) -> suffixes.isEmpty() || suffixes.stream()
                        .anyMatch(name.toLowerCase(java.util.Locale.ROOT)::endsWith));
            }
            dialog.setAlwaysOnTop(true);
            dialog.setVisible(true);
            File[] files = dialog.getFiles();
            return files.length > 0 ? files[0] : null;
        } finally {
            dialog.dispose();
        }
    }

    public interface Dialogs extends StdCallLibrary {
        int GetOpenFileNameW(OpenFileName config);
        int CommDlgExtendedError();
    }

    @Structure.FieldOrder({"size", "owner", "instance", "filter", "customFilter", "maxCustomFilter", "filterIndex",
            "file", "maxFile", "fileTitle", "maxFileTitle", "initialDir", "title", "flags", "fileOffset",
            "extensionOffset", "defaultExtension", "customData", "hook", "templateName", "reserved", "reservedSize", "flagsEx"})
    public static final class OpenFileName extends Structure {
        public int size;
        public HWND owner;
        public Pointer instance;
        public Pointer filter;
        public Pointer customFilter;
        public int maxCustomFilter;
        public int filterIndex;
        public Pointer file;
        public int maxFile;
        public Pointer fileTitle;
        public int maxFileTitle;
        public Pointer initialDir;
        public WString title;
        public int flags;
        public short fileOffset;
        public short extensionOffset;
        public Pointer defaultExtension;
        public Pointer customData;
        public Pointer hook;
        public Pointer templateName;
        public Pointer reserved;
        public int reservedSize;
        public int flagsEx;
    }
}

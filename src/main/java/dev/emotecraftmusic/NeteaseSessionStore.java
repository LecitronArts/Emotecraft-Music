package dev.emotecraftmusic;

import com.sun.jna.platform.win32.Crypt32Util;
import com.sun.jna.platform.win32.WinCrypt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** A Windows DPAPI blob bound to the current OS user, never a plaintext cookie file. */
final class NeteaseSessionStore {
    private static final int MAX_BLOB = 64 * 1024;
    private final Path path;

    NeteaseSessionStore(Path path) { this.path = path; }

    byte[] read() throws IOException {
        byte[] blob;
        try (var input = Files.newInputStream(path)) {
            blob = input.readNBytes(MAX_BLOB + 1);
        } catch (NoSuchFileException e) { return null; }
        if (blob.length == 0 || blob.length > MAX_BLOB) throw new IOException("Invalid NetEase login file");
        try { return Crypt32Util.cryptUnprotectData(blob, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN); }
        catch (RuntimeException | LinkageError e) { throw new IOException("Could not decrypt NetEase login"); }
    }

    void write(byte[] data) throws IOException {
        byte[] blob;
        try { blob = Crypt32Util.cryptProtectData(data, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN); }
        catch (RuntimeException | LinkageError e) { throw new IOException("Could not encrypt NetEase login"); }
        if (blob.length > MAX_BLOB) throw new IOException("NetEase login file exceeds size limit");
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "netease-session-", ".tmp");
        try {
            Files.write(temp, blob);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    void clear() throws IOException { Files.deleteIfExists(path); }
}

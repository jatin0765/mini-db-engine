package com.jatinprakash.minidb.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * fsync of a DIRECTORY. Creating a file is a change of the directory, not of the file: without this,
 * a power failure right after the engine created its data file / log could make the whole file
 * disappear even though its contents were fsync'ed. Works on Linux/macOS; Windows cannot open a
 * directory as a file, so there the call is a harmless no-op.
 */
public final class DirSync {

    private DirSync() {}

    public static void sync(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            // not supported on this platform/file system - nothing else we can do
        }
    }
}

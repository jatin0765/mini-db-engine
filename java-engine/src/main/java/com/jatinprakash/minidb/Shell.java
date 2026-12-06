package com.jatinprakash.minidb;

import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.engine.Transaction;
import com.jatinprakash.minidb.storage.PageManager;
import com.jatinprakash.minidb.storage.Page;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Tiny interactive shell on top of the Storage Engine API.
 *   java -cp out com.jatinprakash.minidb.Shell [dataDir]
 *
 * Handy to try things by hand: write pages, corrupt one on disk, watch the checksum catch it,
 * then `kill -9` the shell in the middle of something and start it again to see recovery report.
 */
public final class Shell {

    private Shell() {}

    public static void main(String[] args) throws Exception {
        run(Path.of(args.length > 0 ? args[0] : "data/shell"),
                new BufferedReader(new InputStreamReader(System.in)));
    }

    /** Runs the shell until 'quit' or end of input (the reader is NOT closed - the caller owns it). */
    public static void run(Path dir, BufferedReader in) throws Exception {
        try (StorageEngine engine = StorageEngine.open(dir)) {

            System.out.println("Mini DB shell - database in " + dir.toAbsolutePath());
            System.out.println("Recovery on start: " + engine.lastRecovery().summary());
            System.out.println("Type 'help' for commands.");

            String line;
            while (true) {
                System.out.print("minidb> ");
                System.out.flush();
                line = in.readLine();
                if (line == null) {
                    break;
                }
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                String[] p = line.split("\\s+", 3);
                try {
                    switch (p[0].toLowerCase()) {
                        case "help" -> help();
                        case "put" -> {
                            engine.writePage(Integer.parseInt(p[1]), bytes(p.length > 2 ? p[2] : ""));
                            System.out.println("OK (committed)");
                        }
                        case "tx" -> {                        // tx 0=aaa 1=bbb  -> atomic multi-page commit
                            Transaction tx = engine.begin();
                            for (int i = 1; i < line.split("\\s+").length; i++) {
                                String[] kv = line.split("\\s+")[i].split("=", 2);
                                tx.write(Integer.parseInt(kv[0]), bytes(kv.length > 1 ? kv[1] : ""));
                            }
                            tx.commit();
                            System.out.println("OK (committed " + tx.size() + " pages atomically)");
                        }
                        case "get" -> System.out.println(show(engine.readPage(Integer.parseInt(p[1]))));
                        case "ids" -> System.out.println(engine.pageIds());
                        case "verify" -> System.out.println(engine.verifyAll());
                        case "stats" -> System.out.println(engine.stats());
                        case "recovery" -> System.out.println(engine.lastRecovery());
                        case "checkpoint" -> {
                            engine.checkpoint();
                            System.out.println("WAL emptied");
                        }
                        case "corrupt" -> {
                            int id = Integer.parseInt(p[1]);
                            PageManager pm = engine.pageManager();
                            long off = PageManager.slotOffset(id, pm.currentSlot(id)) + Page.HEADER_SIZE + 3;
                            try (RandomAccessFile raf = new RandomAccessFile(pm.path().toFile(), "rw")) {
                                raf.seek(off);
                                int b = raf.read();
                                raf.seek(off);
                                raf.writeByte(b ^ 0xFF);
                            }
                            System.out.println("flipped one byte of page " + id + " on disk - now try: get " + id);
                        }
                        case "quit", "exit" -> {
                            return;
                        }
                        default -> System.out.println("unknown command, try 'help'");
                    }
                } catch (Exception e) {
                    System.out.println("ERROR: " + e.getMessage());
                }
            }
        }
    }

    private static void help() {
        System.out.println("  put <id> <text>        write one page (auto-commit)");
        System.out.println("  tx <id>=<text> ...     write several pages in ONE atomic transaction");
        System.out.println("  get <id>               read a page (CRC32-verified)");
        System.out.println("  ids                    list existing pages");
        System.out.println("  verify                 re-check every page on disk");
        System.out.println("  stats                  engine counters");
        System.out.println("  recovery               report of the recovery that ran at start-up");
        System.out.println("  checkpoint             empty the write-ahead log");
        System.out.println("  corrupt <id>           flip a byte of the page ON DISK (demo of corruption detection)");
        System.out.println("  quit");
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String show(byte[] data) {
        int end = data.length;
        while (end > 0 && data[end - 1] == 0) {
            end--;
        }
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }
}

package com.jatinprakash.minidb.crashtest;

import com.jatinprakash.minidb.engine.EngineConfig;
import com.jatinprakash.minidb.engine.StorageEngine;
import com.jatinprakash.minidb.engine.Transaction;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Child process started by {@link CrashTestHarness} (and by the web backend). It is the process that gets killed.
 *
 *   update  MODE DIR GEN          commit generation GEN once (crash point armed via -Dminidb.crash.point=...)
 *   loop    MODE DIR GEN          commit GEN, GEN+1, ... forever, printing "ACK g" after each commit returns
 *                                 (the harness kills it at a random moment)
 *   recover MODE DIR 0            only open the store, i.e. run crash recovery (used to crash DURING recovery)
 *   tx      MODE DIR id=text ...  commit one transaction with the given pages (used by the web UI)
 */
public final class CrashWorker {

    private CrashWorker() {}

    public static void main(String[] args) throws Exception {
        String cmd = args[0];
        String mode = args[1];
        Path dir = Path.of(args[2]);

        switch (cmd) {
            case "update" -> {
                Workload.commitGeneration(mode, dir, Long.parseLong(args[3]), 1);
                System.out.println("DONE");
            }
            case "loop" -> {
                long gen = Long.parseLong(args[3]);
                try (Workload.GenStore store = Workload.openStore(mode, dir, 4)) {
                    System.out.println("READY");
                    System.out.flush();
                    for (long g = gen; ; g++) {
                        store.commit(g);
                        System.out.println("ACK " + g);
                        System.out.flush();
                    }
                }
            }
            case "recover" -> {
                try (Workload.GenStore ignored = Workload.openStore(mode, dir, 1)) {
                    System.out.println("RECOVERED");
                }
            }
            case "tx" -> {
                try (StorageEngine e = StorageEngine.open(dir, EngineConfig.forMode(mode).withCheckpointEvery(1))) {
                    Transaction tx = e.begin();
                    for (int i = 3; i < args.length; i++) {
                        int eq = args[i].indexOf('=');
                        String value = args[i].substring(eq + 1);
                        byte[] data = value.startsWith("b64:")
                                ? java.util.Base64.getDecoder().decode(value.substring(4))
                                : value.getBytes(StandardCharsets.UTF_8);
                        tx.write(Integer.parseInt(args[i].substring(0, eq)), data);
                    }
                    tx.commit();
                    System.out.println("DONE");
                }
            }
            default -> {
                System.err.println("unknown command " + cmd);
                System.exit(2);
            }
        }
    }
}

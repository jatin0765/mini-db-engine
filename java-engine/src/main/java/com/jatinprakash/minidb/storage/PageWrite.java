package com.jatinprakash.minidb.storage;

/** One page-sized change: "page {@code pageId} becomes {@code data}, as of version/LSN {@code version}". */
public record PageWrite(int pageId, long version, byte[] data) {
}

package com.fatefire.pockets;

/**
 * Second worker slot for {@code :wnworker1}.
 *
 * <p>Android identifies a Service component by class name, so a second slot
 * needs a distinct subclass. It shares all protocol and exec code with
 * {@link WorkerService}; the manifest assigns its process.</p>
 */
public final class WorkerService2 extends WorkerService {
}

package com.excent.audioenhancer;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class HookGroupChecks {
    private static int checks;
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
    private static void await(CountDownLatch latch) {
        try { if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("test timeout"); }
        catch (InterruptedException e) { throw new IllegalStateException(e); }
    }
    public static void main(String[] args) throws Exception {
        HookGroup group = new HookGroup();
        List<Integer> retired = new ArrayList<>();
        group.add(() -> retired.add(1));
        group.add(() -> { retired.add(2); throw new IllegalStateException("runtime"); });
        group.add(() -> { retired.add(3); throw new UnsatisfiedLinkError("linkage"); });
        Throwable failure = null;
        try { group.close(); } catch (RuntimeException error) { failure = error; }
        check(retired.equals(List.of(3, 2, 1)), "all recoverable cleanup faults must retire remaining members");
        check(failure != null && failure.getCause() instanceof LinkageError, "linkage failure is a reported cleanup failure");
        check(failure.getCause().getSuppressed().length == 1 && failure.getCause().getSuppressed()[0] instanceof RuntimeException,
                "additional cleanup failure retained");
        check(group.closeUnconfirmed(), "unconfirmed cleanup remains blocked");
        try { group.close(); throw new AssertionError("no false clean retry"); }
        catch (IllegalStateException expected) {}
        check(retired.equals(List.of(3,2,1)) && group.closeUnconfirmed(), "uncertain close neither retries partial finalizer nor clears latch");
        try { group.add(() -> retired.add(4)); throw new AssertionError("new registration forbidden"); }
        catch (IllegalStateException expected) {}
        check(retired.equals(List.of(3,2,1,4)) && group.closeUnconfirmed(), "rejected new registration retired exactly once");

        // A close blocked inside actual host registration disposal may race an
        // attempted new installation. CLOSING is not a successful release.
        HookGroup clean = new HookGroup();
        CountDownLatch entering = new CountDownLatch(1), resume = new CountDownLatch(1);
        AtomicBoolean newRetired = new AtomicBoolean(), oldRetired = new AtomicBoolean();
        AtomicReference<Throwable> err = new AtomicReference<>();
        clean.add(() -> {
            entering.countDown();
            try { if (!resume.await(3, TimeUnit.SECONDS)) throw new AssertionError("test timeout"); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            oldRetired.set(true);
        });
        Thread closer = new Thread(() -> { try { clean.close(); } catch (Throwable e) { err.set(e); } });
        closer.start();
        check(entering.await(2,TimeUnit.SECONDS) && clean.closeUnconfirmed(), "in-flight cleanup not release proof");
        try { clean.close(); throw new AssertionError("parallel close claimed success"); }
        catch (IllegalStateException expected) {}
        try { clean.add(() -> newRetired.set(true)); throw new AssertionError("parallel add accepted"); }
        catch (IllegalStateException expected) {}
        check(newRetired.get() && !oldRetired.get(), "race registration safely retired outside monitor");
        resume.countDown(); closer.join(3000);
        check(!closer.isAlive() && err.get() == null && oldRetired.get() && !clean.closeUnconfirmed(), "clean completion restores reusable group");
        clean.add(() -> retired.add(5)); clean.close(); clean.close();
        check(retired.equals(List.of(3,2,1,4,5)) && !clean.closeUnconfirmed(), "ordinary group may reuse after confirmed close");
        // Closing the original batch is not enough while a concurrent, rejected
        // registration has not returned from its own disposal receipt.
        HookGroup race = new HookGroup();
        CountDownLatch firstIn = new CountDownLatch(1), firstDone = new CountDownLatch(1);
        CountDownLatch rejectedIn = new CountDownLatch(1), rejectedDone = new CountDownLatch(1);
        race.add(() -> { firstIn.countDown(); await(firstDone); });
        AtomicReference<Throwable> batchFailure = new AtomicReference<>();
        Thread batchCloser = new Thread(() -> { try { race.close(); } catch (Throwable e) { batchFailure.set(e); } });
        batchCloser.start();
        check(firstIn.await(2, TimeUnit.SECONDS), "original batch entered");
        Thread rejectedAdder = new Thread(() -> {
            try { race.add(() -> { rejectedIn.countDown(); await(rejectedDone); }); }
            catch (IllegalStateException expected) {}
        });
        rejectedAdder.start();
        check(rejectedIn.await(2, TimeUnit.SECONDS), "rejected registration teardown entered");
        firstDone.countDown(); batchCloser.join(3000);
        check(!batchCloser.isAlive() && batchFailure.get() instanceof IllegalStateException
                && race.closeUnconfirmed(), "batch completion cannot claim outstanding rejected registration retired");
        rejectedDone.countDown(); rejectedAdder.join(3000);
        check(!rejectedAdder.isAlive() && !race.closeUnconfirmed(), "all actual successful cleanup receipts allow a new install");
        race.close();

        // A discarded module instance cannot silently reset the receipt.
        Object host = new Object(), fresh = new Object();
        HookGroup oldModule = new HookGroup(host);
        HookGroup otherModule = new HookGroup(host);
        AtomicInteger actualRetirements = new AtomicInteger();
        otherModule.add(actualRetirements::incrementAndGet);
        oldModule.add(() -> { throw new UnsatisfiedLinkError("old callback unconfirmed"); });
        try { oldModule.close(); throw new AssertionError("failure lost"); }
        catch (IllegalStateException expected) {}
        check(HookGroup.installBlocked(host) && !HookGroup.installBlocked(fresh),
                "cleanup receipt belongs to exact host context, not module instance");
        HookGroup replacement = new HookGroup(host);
        try {
            replacement.requireInstallAllowed();
            throw new AssertionError("replacement would call host register with unknown old scope");
        } catch (IllegalStateException expected) {}
        check(actualRetirements.get() == 0, "preflight prevents invocation of next host registration");
        try { replacement.add(actualRetirements::incrementAndGet); throw new AssertionError("recreated module accepted"); }
        catch (IllegalStateException expected) {}
        check(actualRetirements.get() == 1, "new rejected registration retired");
        otherModule.close();
        check(actualRetirements.get() == 2 && HookGroup.installBlocked(host),
                "remaining existing groups still retire, without clearing old uncertainty");
        HookGroup nextHost = new HookGroup(fresh);
        nextHost.add(actualRetirements::incrementAndGet); nextHost.close();
        check(actualRetirements.get() == 3, "fresh host lifetime can install normally");
        Throwable cascade = QualityPlugin.closeSteps(
                () -> { throw new LinkageError("module bridge failed"); },
                actualRetirements::incrementAndGet,
                () -> { throw new IllegalStateException("cleanup partially failed"); },
                actualRetirements::incrementAndGet);
        check(cascade instanceof LinkageError && cascade.getSuppressed().length == 1
                        && actualRetirements.get() == 5,
                "module cleanup aggregates linkage/runtime faults and reaches independent resources");
        System.out.println(checks + " HookGroup cleanup checks passed");
    }
}

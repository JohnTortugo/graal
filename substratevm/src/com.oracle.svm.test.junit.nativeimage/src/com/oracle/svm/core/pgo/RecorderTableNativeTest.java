/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package com.oracle.svm.core.pgo;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.word.Pointer;
import org.graalvm.word.impl.Word;
import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.RecomputeFieldValue;
import com.oracle.svm.core.annotate.TargetClass;
import com.oracle.svm.core.jfr.sampler.JfrRecurringCallbackExecutionSampler;
import com.oracle.svm.core.thread.RecurringCallbackSupport;
import com.oracle.svm.core.thread.Safepoint;
import com.oracle.svm.guest.staging.c.CGlobalData;
import com.oracle.svm.guest.staging.core.memory.UntrackedNullableNativeMemory;
import com.oracle.svm.guest.staging.core.threadlocal.FastThreadLocalInt;
import com.oracle.svm.guest.staging.option.RuntimeOptionValues;

/**
 * Drives the native counter tables of the PGO recorders through their production paths: growth,
 * long probe chains, the flush of a table at its cap, a thread without a table, which drops its
 * events, the safepoint snapshot, also while other threads take the shared locks, clearing and
 * reuse, the reuse of an
 * exited thread's stack-sample table, and a stack-sample table whose arena is full, with dropped,
 * truncated and repeated stacks.
 * <p>
 * The tests reach the recorders' private table code through {@link Alias} declarations. Only the
 * thread's table pointer is set and read through the recorders' {@code currentTableForTesting} and
 * {@code setTableForTesting}, because Native Image accesses a thread-local only through a
 * compile-time constant, which an alias of it is not. The tests run in images with and without
 * {@code --pgo-instrument}: without it no thread has a table, so they install their own.
 * <p>
 * A snapshot that holds a lock across a safepoint hangs the image. So that such a hang fails the
 * run with a diagnostic, also when the run does not set {@code -XX:SafepointPromptnessFailureNanos}
 * as the gate does, each test sets it to {@link #SAFEPOINT_LIMIT_NANOS} while it runs. A test that
 * waits for a thread it started fails with that thread's stack after {@link #JOIN_LIMIT_MILLIS}.
 */
public class RecorderTableNativeTest {
    /**
     * First counter or site index of the keys a test adds: far above any index an image gives out,
     * so the test's keys never meet the keys of the image's own instrumented code.
     */
    private static final int TEST_KEYS = 1_000_000_000;
    /** Like {@link #TEST_KEYS}, for the tests that fill a table to its cap. */
    private static final int CAP_TEST_KEYS = 1_500_000_000;
    /** Keys the growth tests add, in multiples of a fresh table's buckets: enough to grow it several times. */
    private static final int GROWTH_KEYS_PER_INITIAL_BUCKET = 3;
    /** Largest share of keys, in percent, that may need more probes than the fast path follows. */
    private static final int MAX_LONG_CHAIN_PERCENT = 1;
    /** Like {@link #TEST_KEYS}, for the test that takes snapshots while other threads take the shared locks. */
    private static final int SNAPSHOT_TEST_KEYS = 1_900_000_000;
    /** Keys that test puts into each shared table first, so that reading a shared table takes a while. */
    private static final int SNAPSHOT_TEST_SHARED_KEYS = 100_000;
    /** Threads that take the shared locks while that test takes snapshots. */
    private static final int LOCK_THREADS = 4;
    /** How long that test takes snapshots. */
    private static final long SNAPSHOT_TEST_NANOS = 2_000_000_000L;
    /** Arrays that each of those threads keeps alive, and their length, so that its allocation requests collections. */
    private static final int GARBAGE_SLOTS = 1024;
    private static final int GARBAGE_LONGS = 64;
    /** Threads that the stack-sample table test starts one after another. */
    private static final int SEQUENTIAL_THREADS = 20;
    /** How long a safepoint may take before the image fails, unless the run sets a limit itself (0 is none). */
    private static final long SAFEPOINT_LIMIT_NANOS = 60_000_000_000L;
    /** How long a test waits for a thread it started to end before it fails. */
    private static final long JOIN_LIMIT_MILLIS = 60_000;

    /** Whether this test set the safepoint limit, which it then takes back. */
    private boolean setSafepointLimit;
    /** Like {@link #TEST_KEYS}, for the tests of the event totals. */
    private static final int NO_TOTAL_TEST_KEYS = 1_700_000_000;
    private static final int TOTAL_TEST_KEYS = 1_800_000_000;
    /** Events that the thread of the event-total tests counts after it started, with no table of its own. */
    private static final int TOTAL_TEST_THREAD_EVENTS = 1_000;

    @Before
    public void requireNativeImageRuntimeAndSetSafepointLimit() {
        Assume.assumeTrue(ImageInfo.inImageCode());
        if (Safepoint.Options.SafepointPromptnessFailureNanos.getValue() == 0) {
            Safepoint.Options.SafepointPromptnessFailureNanos.update(SAFEPOINT_LIMIT_NANOS, RuntimeOptionValues.Origin.Runtime);
            setSafepointLimit = true;
        }
    }

    @After
    public void resetSafepointLimit() {
        if (setSafepointLimit) {
            /* 0, the default, waits forever. */
            Safepoint.Options.SafepointPromptnessFailureNanos.update(0L, RuntimeOptionValues.Origin.Runtime);
        }
    }

    /** Joins {@code thread}, and fails with its state and stack if it has not ended within {@link #JOIN_LIMIT_MILLIS}. */
    private static void joinOrFail(Thread thread) throws InterruptedException {
        thread.join(JOIN_LIMIT_MILLIS);
        if (thread.isAlive()) {
            StringBuilder message = new StringBuilder();
            message.append(thread.getName()).append(" did not end within ").append(JOIN_LIMIT_MILLIS).append(" ms, it is ").append(thread.getState());
            for (StackTraceElement element : thread.getStackTrace()) {
                message.append(System.lineSeparator()).append("\tat ").append(element);
            }
            Assert.fail(message.toString());
        }
    }

    /**
     * Buckets of a table that starts at {@code initialBuckets} after {@code keys} distinct keys,
     * by the recorders' growth rule: a table doubles whenever an insertion finds it half full.
     */
    private static long capacityAfterInserting(int initialBuckets, int keys) {
        long capacity = initialBuckets;
        while (2L * keys > capacity) {
            capacity *= 2;
        }
        return capacity;
    }

    @Test
    public void callCountTableHandlesCollisionFullDuplicateAndClear() {
        tableHandlesCollisionFullDuplicateAndClear(new CallCounts());
    }

    @Test
    public void callCountTableFlushesAtItsCap() {
        tableFlushesAtItsCap(new CallCounts());
    }

    @Test
    public void typeProfileTableHandlesCollisionFullDuplicateAndClear() {
        tableHandlesCollisionFullDuplicateAndClear(new TypeProfiles());
    }

    @Test
    public void typeProfileTableFlushesAtItsCap() {
        tableFlushesAtItsCap(new TypeProfiles());
    }

    /**
     * Grows a thread's table of {@code recorder} with more keys than a fresh table holds, checks
     * that its probe chains stay short, that a thread without a table drops its events and counts
     * them, that the snapshot holds every event and clears the thread's table, and that a cleared
     * table takes a key again.
     */
    private static void tableHandlesCollisionFullDuplicateAndClear(CounterTables recorder) {
        final int keys = GROWTH_KEYS_PER_INITIAL_BUCKET * recorder.initialBuckets();
        Pointer table = recorder.allocateTable(recorder.initialBuckets());
        Assert.assertTrue("could not allocate " + recorder + " table test memory", table.isNonNull());
        Pointer previous = recorder.currentTable();
        recorder.setTable(table);
        try {
            int testBase = TEST_KEYS;
            for (int index = 0; index < keys; index++) {
                recorder.record(testBase + index);
            }
            recorder.record(testBase); // an existing key after growth
            table = recorder.currentTable(); // growth replaced the table
            long capacity = recorder.capacity(table);
            int occupied = 0;
            long privateCount = 0;
            for (int bucket = 0; bucket < capacity; bucket++) {
                if (recorder.bucketKey(table, bucket) != 0) {
                    occupied++;
                    privateCount += recorder.bucketCount(table, bucket);
                }
            }
            Assert.assertEquals(keys, occupied);
            Assert.assertEquals(capacityAfterInserting(recorder.initialBuckets(), keys), capacity);
            /* Growth keeps chains short: only a few keys need more probes than the fast path follows. */
            int longChains = 0;
            for (int index = 0; index < keys; index++) {
                if (!recorder.addBounded(table, recorder.key(testBase + index))) {
                    longChains++;
                }
            }
            Assert.assertTrue("long chains: " + longChains, longChains * 100 < keys * MAX_LONG_CHAIN_PERCENT);
            privateCount += keys - longChains; // the chain check incremented every short-chain key once more
            Assert.assertEquals(keys + 1 + keys - longChains, privateCount);

            int withoutTable = testBase + keys;
            recorder.takeSnapshot();
            long droppedBefore = recorder.dropped();
            Pointer stolen = recorder.currentTable();
            /* A thread whose table could not be allocated drops its events and counts them as dropped. */
            recorder.setNoTable(true);
            recorder.setTable(Word.nullPointer());
            recorder.record(withoutTable);
            Pointer afterDrop = recorder.currentTable();
            recorder.setTable(stolen);
            recorder.setNoTable(false);
            Assert.assertTrue("a thread whose table could not be allocated got one", afterDrop.isNull());
            recorder.takeSnapshot(); // the production VM operation merges and clears the live private table
            Assert.assertEquals(0, recorder.snapshotCount(withoutTable, withoutTable + 1));
            Assert.assertTrue(recorder.dropped() > droppedBefore);
            Assert.assertEquals(privateCount, recorder.snapshotCount(testBase, testBase + keys));

            /*
             * In an instrumented image the test thread's own instrumented code keeps recording into
             * this table, so only the test's keys can be required to be gone.
             */
            table = recorder.currentTable();
            capacity = recorder.capacity(table);
            for (int bucket = 0; bucket < capacity; bucket++) {
                long index = recorder.index(recorder.bucketKey(table, bucket));
                Assert.assertFalse("the snapshot left test key " + index + " in the table", index >= testBase && index < testBase + keys);
            }
            long reusedKey = recorder.key(testBase + 1);
            Assert.assertTrue(recorder.addBounded(table, reusedKey));
            boolean reused = false;
            for (int bucket = 0; !reused && bucket < capacity; bucket++) {
                reused = recorder.bucketKey(table, bucket) == reusedKey && recorder.bucketCount(table, bucket) == 1;
            }
            Assert.assertTrue("a cleared table must take a key again", reused);
        } finally {
            Pointer current = recorder.currentTable();
            recorder.setTable(previous);
            freeUnlessSame(current, previous);
        }
    }

    /**
     * Fills a thread's table of {@code recorder} at its cap to half full and one key more: the last
     * key finds the table half full, so the table is flushed into the shared table and then holds
     * only that key. The snapshot must hold every key.
     */
    private static void tableFlushesAtItsCap(CounterTables recorder) {
        final int keys = recorder.maxBuckets() / 2 + 1;
        Pointer table = recorder.allocateTable(recorder.maxBuckets());
        Assert.assertTrue("could not allocate " + recorder + " table test memory", table.isNonNull());
        Pointer previous = recorder.currentTable();
        recorder.setTable(table);
        try {
            int testBase = CAP_TEST_KEYS;
            for (int index = testBase; index < testBase + keys; index++) {
                recorder.record(index);
            }
            table = recorder.currentTable();
            long capacity = recorder.capacity(table);
            int privateTestKeys = 0;
            for (int bucket = 0; bucket < capacity; bucket++) {
                long index = recorder.index(recorder.bucketKey(table, bucket));
                if (index >= testBase && index < testBase + keys) {
                    privateTestKeys++;
                }
            }
            recorder.takeSnapshot();
            long snapshotTestCount = recorder.snapshotCount(testBase, testBase + keys);
            Assert.assertEquals(recorder.maxBuckets(), capacity);
            Assert.assertEquals(1, privateTestKeys);
            Assert.assertEquals(keys, snapshotTestCount);
        } finally {
            Pointer current = recorder.currentTable();
            recorder.setTable(previous);
            freeUnlessSame(current, previous);
        }
    }

    /**
     * Takes snapshots while other threads count events and flush their tables into the shared
     * tables, and allocate. A flush takes the shared lock in uninterruptible code, and allocating
     * requests collections, that is, safepoints. A snapshot that held the lock where it can stop at
     * a safepoint would hang the image: it would wait for the safepoint, and the safepoint would
     * wait for a thread that spins on the lock. Then every event the threads counted must be in the
     * last snapshot, although each snapshot takes the shared tables over and the next one gives
     * them back.
     */
    @Test
    public void snapshotsWhileOtherThreadsTakeTheSharedLocks() throws InterruptedException {
        /* Keys in the shared tables first, so that folding a shared table into a snapshot takes a while. */
        Pointer callCountKeys = CallCountTables.allocateTable(CallCountTables.MAX_BUCKETS);
        Pointer typeKeys = TypeProfileTables.allocateTable(TypeProfileTables.MAX_BUCKETS);
        Assert.assertTrue("could not allocate table test memory", callCountKeys.isNonNull() && typeKeys.isNonNull());
        try {
            for (int index = SNAPSHOT_TEST_KEYS + LOCK_THREADS; index < SNAPSHOT_TEST_KEYS + LOCK_THREADS + SNAPSHOT_TEST_SHARED_KEYS; index++) {
                CallCountTables.addBounded(callCountKeys, index + 1L);
                TypeProfileTables.addBounded(typeKeys, typeTableKey(index));
            }
            CallCountTables.mergeIntoShared(callCountKeys, false);
            TypeProfileTables.mergeIntoShared(typeKeys, false);
        } finally {
            UntrackedNullableNativeMemory.free(callCountKeys);
            UntrackedNullableNativeMemory.free(typeKeys);
        }

        AtomicBoolean stop = new AtomicBoolean();
        long[] events = new long[LOCK_THREADS];
        Thread[] threads = new Thread[LOCK_THREADS];
        for (int i = 0; i < LOCK_THREADS; i++) {
            int thread = i;
            threads[i] = new Thread(() -> events[thread] = countAndFlushUntil(stop, SNAPSHOT_TEST_KEYS + thread));
            threads[i].start();
        }
        int snapshots = 0;
        try {
            /* At least one snapshot, also if this thread does not run until the end has passed. */
            long end = System.nanoTime() + SNAPSHOT_TEST_NANOS;
            do {
                TypeProfileTables.takeSnapshot();
                CallCountTables.takeSnapshot();
                snapshots++;
            } while (System.nanoTime() < end);
        } finally {
            stop.set(true);
            for (Thread thread : threads) {
                joinOrFail(thread);
            }
        }
        TypeProfileTables.takeSnapshot();
        CallCountTables.takeSnapshot();
        Assert.assertTrue(snapshots > 0);
        for (int thread = 0; thread < LOCK_THREADS; thread++) {
            int index = SNAPSHOT_TEST_KEYS + thread;
            Assert.assertTrue("thread " + thread + " counted no events", events[thread] > 0);
            Assert.assertEquals(events[thread], typeSnapshotCount(index, index + 1));
            Assert.assertEquals(events[thread], CallCountProfileRecorder.getCount(index));
        }
    }

    /**
     * Counts events of {@code index} in tables of the thread's own, flushes them into the shared
     * tables, and allocates, once and then until {@code stop} is set. Returns the events counted in each table.
     */
    private static long countAndFlushUntil(AtomicBoolean stop, int index) {
        /* Tables of the thread's own, since a thread of an image without --pgo-instrument has none. */
        Pointer callCountTable = CallCountProfileRecorder.currentTableForTesting();
        Pointer typeTable = TypeProfileRecorder.currentTableForTesting();
        Pointer ownCallCounts = CallCountTables.allocateTable(CallCountTables.INITIAL_BUCKETS);
        Pointer ownTypes = TypeProfileTables.allocateTable(TypeProfileTables.INITIAL_BUCKETS);
        if (ownCallCounts.isNull() || ownTypes.isNull()) {
            UntrackedNullableNativeMemory.free(ownCallCounts);
            UntrackedNullableNativeMemory.free(ownTypes);
            return 0;
        }
        CallCountProfileRecorder.setTableForTesting(ownCallCounts);
        TypeProfileRecorder.setTableForTesting(ownTypes);
        Object[] garbage = new Object[GARBAGE_SLOTS];
        long events = 0;
        try {
            /* At least one event, also if this thread starts only after stop was set. */
            do {
                CallCountTables.incrementSlowPath(index + 1L);
                CallCountTables.mergeIntoShared(CallCountProfileRecorder.currentTableForTesting(), true);
                TypeProfileTables.recordSlowPath(typeTableKey(index));
                TypeProfileTables.mergeIntoShared(TypeProfileRecorder.currentTableForTesting(), true);
                garbage[(int) (events % GARBAGE_SLOTS)] = new long[GARBAGE_LONGS];
                events++;
            } while (!stop.get());
        } finally {
            /* Growth may have replaced the tables; what the image's own code counted in them is kept. */
            ownCallCounts = CallCountProfileRecorder.currentTableForTesting();
            ownTypes = TypeProfileRecorder.currentTableForTesting();
            CallCountProfileRecorder.setTableForTesting(callCountTable);
            TypeProfileRecorder.setTableForTesting(typeTable);
            CallCountTables.mergeIntoShared(ownCallCounts, false);
            TypeProfileTables.mergeIntoShared(ownTypes, false);
            UntrackedNullableNativeMemory.free(ownCallCounts);
            UntrackedNullableNativeMemory.free(ownTypes);
        }
        return events;
    }

    /** The sum of the counts in the last type snapshot of type id 1 at the sites {@code [firstSite, endSite)}. */
    private static long typeSnapshotCount(long firstSite, long endSite) {
        long count = 0;
        for (int bucket = 0; bucket < TypeProfileTables.snapshotBuckets(); bucket++) {
            long key = TypeProfileTables.snapshotKey(bucket);
            long siteIndex = (key >>> 32) - 1;
            if (key != 0 && (int) key == 1 && siteIndex >= firstSite && siteIndex < endSite) {
                count += TypeProfileTables.snapshotCount(bucket);
            }
        }
        return count;
    }

    /**
     * A thread that starts after another one exited takes over a stack-sample table of an exited
     * thread, so the tables do not grow with the number of threads an image runs. Only the threads
     * of a sampling {@code --pgo-instrument} image have tables. A thread returns its table only after
     * {@link Thread#join} returned, so the test waits until the table is in the free list before it
     * starts the next thread, which must then take a table from the free list.
     */
    @Test
    public void stackSampleTablesOfExitedThreadsAreReused() throws InterruptedException {
        Assume.assumeTrue("threads have stack-sample tables only in a sampling --pgo-instrument image", StackSampleRecorder.currentTableForTesting().isNonNull());
        long[] tables = new long[SEQUENTIAL_THREADS];
        for (int i = 0; i < SEQUENTIAL_THREADS; i++) {
            int thread = i;
            Set<Long> free = freeStackSampleTables();
            Thread started = new Thread(() -> tables[thread] = StackSampleRecorder.currentTableForTesting().rawValue());
            started.start();
            joinOrFail(started);
            Assert.assertNotEquals("a thread of a sampling image has no stack-sample table", 0, tables[thread]);
            if (thread > 0) {
                Assert.assertTrue("thread " + thread + " did not take a table from the free list " + free, free.contains(tables[thread]));
            }
            long deadline = System.nanoTime() + JOIN_LIMIT_MILLIS * 1_000_000L;
            while (!freeStackSampleTables().contains(tables[thread])) {
                Assert.assertTrue("the table of thread " + thread + " is not back in the free list " + JOIN_LIMIT_MILLIS + " ms after it ended", System.nanoTime() < deadline);
                Thread.sleep(1);
            }
        }
    }

    /**
     * The tables in the free list of the stack sampler. Read without its lock, which only
     * uninterruptible code may take, so a table that another thread takes or returns meanwhile may
     * be missing.
     */
    private static Set<Long> freeStackSampleTables() {
        Set<Long> free = new HashSet<>();
        Pointer table = StackSampleTables.FREE_TABLES.get().readWord(0);
        /* Ends at the end of the list, or at a table seen before, which only a concurrent change links twice. */
        while (table.isNonNull() && free.add(table.rawValue())) {
            table = table.readWord(StackSampleTables.NEXT_FREE_OFFSET);
        }
        return free;
    }

    /**
     * A table that has grown but holds less than half of what it can hold at its caps goes back to
     * the free list when its thread exits, like a table that did not grow.
     */
    @Test
    public void stackSampleTableThatGrewIsReused() throws InterruptedException {
        Assume.assumeTrue("threads have stack-sample tables only in a sampling --pgo-instrument image", StackSampleRecorder.currentTableForTesting().isNonNull());
        long[] grown = new long[2];
        Thread grower = new Thread(() -> {
            Pointer table = StackSampleRecorder.currentTableForTesting();
            int stacks = StackSampleTables.INITIAL_ARENA_LONGS / StackSampleTables.MAX_FRAMES + 10;
            for (int stack = 0; stack < stacks; stack++) {
                writeScratchStack(table, 1L + (long) stack * StackSampleTables.MAX_FRAMES, false);
                StackSampleCallback.record(table);
            }
            grown[0] = table.rawValue();
            grown[1] = table.readLong(StackSampleTables.ARENA_CAPACITY_OFFSET);
        });
        grower.start();
        joinOrFail(grower);
        Assert.assertTrue("the arena did not grow: " + grown[1], grown[1] > StackSampleTables.INITIAL_ARENA_LONGS);
        long deadline = System.nanoTime() + JOIN_LIMIT_MILLIS * 1_000_000L;
        while (!freeStackSampleTables().contains(grown[0])) {
            Assert.assertTrue("the table that grew is not in the free list " + JOIN_LIMIT_MILLIS + " ms after its thread ended", System.nanoTime() < deadline);
            Thread.sleep(1);
        }
    }

    /** A table as the sampler allocates one for a thread. */
    private static Pointer newStackSampleTable() {
        Pointer table = StackSampleTables.allocateTable();
        Assert.assertTrue("could not allocate stack-sample table test memory", table.isNonNull());
        return table;
    }

    /** Frees a table and the blocks of its buckets and arena; the sampler never frees a table. */
    private static void freeStackSampleTable(Pointer table) {
        Pointer buckets = table.readWord(StackSampleTables.BUCKETS_OFFSET);
        Pointer arena = table.readWord(StackSampleTables.ARENA_OFFSET);
        UntrackedNullableNativeMemory.free(buckets);
        UntrackedNullableNativeMemory.free(arena);
        UntrackedNullableNativeMemory.free(table);
    }

    private static long stackSampleBuckets(Pointer table) {
        return table.readLong(StackSampleTables.BUCKET_MASK_OFFSET) + 1;
    }

    /** The sample counts of the buckets of a stack-sample table: the largest and the sum. */
    private static long[] stackSampleCounts(Pointer table) {
        Pointer buckets = table.readWord(StackSampleTables.BUCKETS_OFFSET);
        long largest = 0;
        long sum = 0;
        for (int index = 0; index < stackSampleBuckets(table); index++) {
            long count = buckets.readLong(index * StackSampleTables.BUCKET_BYTES + StackSampleTables.BUCKET_COUNT);
            largest = Math.max(largest, count);
            sum += count;
        }
        return new long[]{largest, sum};
    }

    /**
     * The arena of a table doubles up to {@link StackSampleTables#MAX_ARENA_LONGS} addresses; a new
     * stack that does not fit then is dropped, while a stack that the table holds is still
     * counted, from an arena that has moved. A truncated stack counts as one.
     */
    @Test
    public void stackSampleTableAccountsForArenaDropTruncationAndDuplicate() {
        Pointer table = newStackSampleTable();
        try {
            int uniqueStacks = StackSampleTables.MAX_ARENA_LONGS / StackSampleTables.MAX_FRAMES + 1;
            for (int sample = 0; sample < uniqueStacks; sample++) {
                writeScratchStack(table, 1L + (long) sample * StackSampleTables.MAX_FRAMES, sample == 0);
                StackSampleCallback.record(table);
            }
            /* Reinsert the first stack after the arena is full; an existing key must still update. */
            writeScratchStack(table, 1L, false);
            StackSampleCallback.record(table);
            /* One full-depth stack more than the largest arena holds is dropped; the first stack was truncated. */
            Assert.assertEquals(StackSampleTables.MAX_ARENA_LONGS, table.readLong(StackSampleTables.ARENA_CAPACITY_OFFSET));
            Assert.assertEquals(uniqueStacks + 1, table.readLong(StackSampleTables.SAMPLES_OFFSET));
            Assert.assertEquals(1, table.readLong(StackSampleTables.DROPPED_OFFSET));
            Assert.assertEquals(1, table.readLong(StackSampleTables.TRUNCATED_OFFSET));
            Assert.assertEquals(2, stackSampleCounts(table)[0]);
        } finally {
            freeStackSampleTable(table);
        }
    }

    /**
     * The buckets of a table double when a new stack would fill them past half, and every stack
     * keeps its count through the moves; at {@link StackSampleTables#MAX_BUCKETS} buckets, a new
     * stack that would fill them past half is dropped, while a stack that the table holds is still
     * counted.
     */
    @Test
    public void stackSampleTableDoublesItsBucketsUpToTheCap() {
        Pointer table = newStackSampleTable();
        try {
            int stacks = StackSampleTables.MAX_BUCKETS / 2;
            for (int stack = 0; stack < stacks; stack++) {
                writeScratchAddress(table, 1L + stack);
                StackSampleCallback.record(table);
                if (stack == StackSampleTables.INITIAL_BUCKETS / 2) {
                    Assert.assertEquals("buckets once a stack filled them past half", 2L * StackSampleTables.INITIAL_BUCKETS, stackSampleBuckets(table));
                }
            }
            Assert.assertEquals(StackSampleTables.MAX_BUCKETS, stackSampleBuckets(table));
            for (int stack = 0; stack <= stacks; stack++) {
                writeScratchAddress(table, 1L + stack);
                StackSampleCallback.record(table);
            }
            /* The last stack is new: it is dropped. Every other one was counted twice. */
            Assert.assertEquals(stacks, table.readLong(StackSampleTables.DISTINCT_OFFSET));
            Assert.assertEquals(1, table.readLong(StackSampleTables.DROPPED_OFFSET));
            Assert.assertEquals(2L * stacks + 1, table.readLong(StackSampleTables.SAMPLES_OFFSET));
            long[] counts = stackSampleCounts(table);
            Assert.assertEquals(2, counts[0]);
            Assert.assertEquals(2L * stacks, counts[1]);
        } finally {
            freeStackSampleTable(table);
        }
    }

    /** Key of the type profile recorder: site index plus one in the high word, type id 1 in the low word. */
    private static long typeTableKey(long siteIndex) {
        return ((siteIndex + 1) << 32) | 1;
    }

    /**
     * What the table tests drive of a recorder with per-thread counter tables, which have one
     * layout and one growth rule: {@link CallCounts} or {@link TypeProfiles}. The tests read the
     * snapshot through the recorder's own accessors. Only {@link #capacity}, {@link #bucketKey} and
     * {@link #bucketCount} read the raw layout of a thread's table, for which the recorders have no
     * accessor.
     */
    private abstract static class CounterTables {
        abstract int initialBuckets();

        abstract int maxBuckets();

        abstract Pointer allocateTable(int buckets);

        abstract Pointer currentTable();

        abstract void setTable(Pointer table);

        /** Marks the current thread as one whose table could not be allocated, or takes the mark back. */
        abstract void setNoTable(boolean noTable);

        /**
         * Records one event of {@code index}: through the entry point of instrumented code in an
         * instrumented image, through the slow path otherwise.
         */
        abstract void record(int index);

        /** The table key of {@code index}. */
        abstract long key(long index);

        /** The index of a table key; -1 for an empty bucket. */
        abstract long index(long key);

        abstract boolean addBounded(Pointer table, long key);

        abstract void takeSnapshot();

        /** The sum of the counts of the indexes {@code [first, end)} in the last snapshot. */
        abstract long snapshotCount(long first, long end);

        /** The events dropped up to the last snapshot. */
        abstract long dropped();

        abstract long capacity(Pointer table);

        abstract long bucketKey(Pointer table, int bucket);

        abstract long bucketCount(Pointer table, int bucket);
    }

    private static final class CallCounts extends CounterTables {
        @Override
        int initialBuckets() {
            return CallCountTables.INITIAL_BUCKETS;
        }

        @Override
        int maxBuckets() {
            return CallCountTables.MAX_BUCKETS;
        }

        @Override
        Pointer allocateTable(int buckets) {
            return CallCountTables.allocateTable(buckets);
        }

        @Override
        Pointer currentTable() {
            return CallCountProfileRecorder.currentTableForTesting();
        }

        @Override
        void setTable(Pointer table) {
            CallCountProfileRecorder.setTableForTesting(table);
        }

        @Override
        void setNoTable(boolean noTable) {
            CallCountTables.NO_TABLE.set(noTable ? 1 : 0);
        }

        @Override
        void record(int index) {
            if (CallCountProfileRecorder.isEnabled()) {
                CallCountProfileRecorder.increment(index);
            } else {
                CallCountTables.incrementSlowPath(key(index));
            }
        }

        @Override
        long key(long index) {
            return index + 1;
        }

        @Override
        long index(long key) {
            return key - 1;
        }

        @Override
        boolean addBounded(Pointer table, long key) {
            return CallCountTables.addBounded(table, key);
        }

        @Override
        void takeSnapshot() {
            CallCountTables.takeSnapshot();
        }

        @Override
        long snapshotCount(long first, long end) {
            long count = 0;
            for (long index = first; index < end; index++) {
                count += CallCountProfileRecorder.getCount((int) index);
            }
            return count;
        }

        @Override
        long dropped() {
            return CallCountProfileRecorder.statistics().dropped();
        }

        @Override
        long capacity(Pointer table) {
            return table.readLong(CallCountTables.MASK_OFFSET) + 1;
        }

        @Override
        long bucketKey(Pointer table, int bucket) {
            return table.readLong(CallCountTables.HEADER_BYTES + bucket * CallCountTables.BUCKET_BYTES + CallCountTables.BUCKET_KEY);
        }

        @Override
        long bucketCount(Pointer table, int bucket) {
            return table.readLong(CallCountTables.HEADER_BYTES + bucket * CallCountTables.BUCKET_BYTES + CallCountTables.BUCKET_COUNT);
        }

        @Override
        public String toString() {
            return "call-count";
        }
    }

    private static final class TypeProfiles extends CounterTables {
        @Override
        int initialBuckets() {
            return TypeProfileTables.INITIAL_BUCKETS;
        }

        @Override
        int maxBuckets() {
            return TypeProfileTables.MAX_BUCKETS;
        }

        @Override
        Pointer allocateTable(int buckets) {
            return TypeProfileTables.allocateTable(buckets);
        }

        @Override
        Pointer currentTable() {
            return TypeProfileRecorder.currentTableForTesting();
        }

        @Override
        void setTable(Pointer table) {
            TypeProfileRecorder.setTableForTesting(table);
        }

        @Override
        void setNoTable(boolean noTable) {
            TypeProfileTables.NO_TABLE.set(noTable ? 1 : 0);
        }

        @Override
        void record(int index) {
            if (TypeProfileRecorder.isEnabled()) {
                TypeProfileTables.recordTypeRuntime(index, 1);
            } else {
                TypeProfileTables.recordSlowPath(key(index));
            }
        }

        @Override
        long key(long index) {
            return typeTableKey(index);
        }

        @Override
        long index(long key) {
            return (key >>> 32) - 1;
        }

        @Override
        boolean addBounded(Pointer table, long key) {
            return TypeProfileTables.addBounded(table, key);
        }

        @Override
        void takeSnapshot() {
            TypeProfileTables.takeSnapshot();
        }

        @Override
        long snapshotCount(long first, long end) {
            return typeSnapshotCount(first, end);
        }

        @Override
        long dropped() {
            return TypeProfileRecorder.statistics().dropped();
        }

        @Override
        long capacity(Pointer table) {
            return table.readLong(TypeProfileTables.MASK_OFFSET) + 1;
        }

        @Override
        long bucketKey(Pointer table, int bucket) {
            return table.readLong(TypeProfileTables.HEADER_BYTES + bucket * TypeProfileTables.BUCKET_BYTES + TypeProfileTables.BUCKET_KEY);
        }

        @Override
        long bucketCount(Pointer table, int bucket) {
            return table.readLong(TypeProfileTables.HEADER_BYTES + bucket * TypeProfileTables.BUCKET_BYTES + TypeProfileTables.BUCKET_COUNT);
        }

        @Override
        public String toString() {
            return "type profile";
        }
    }

    /** Writes a stack of the one frame {@code address} to the scratch area. */
    private static void writeScratchAddress(Pointer table, long address) {
        table.writeLong(StackSampleTables.SCRATCH_LENGTH, 1);
        table.writeLong(StackSampleTables.SCRATCH_TRUNCATED, 0);
        table.writeLong(StackSampleTables.SCRATCH_OFFSET, address);
    }

    /** Writes a full-depth stack of consecutive addresses starting at {@code firstAddress} to the scratch area. */
    private static void writeScratchStack(Pointer table, long firstAddress, boolean truncated) {
        table.writeLong(StackSampleTables.SCRATCH_LENGTH, StackSampleTables.MAX_FRAMES);
        table.writeLong(StackSampleTables.SCRATCH_TRUNCATED, truncated ? 1 : 0);
        for (int frame = 0; frame < StackSampleTables.MAX_FRAMES; frame++) {
            table.writeLong(StackSampleTables.SCRATCH_OFFSET + frame * Long.BYTES, firstAddress + frame);
        }
    }

    /**
     * Counting an event writes only its bucket: a thread's own table keeps no event total, so the
     * header word that holds the total of a shared table stays 0, through growth too.
     */
    @Test
    public void countingAnEventKeepsNoTotalInTheThreadsTable() {
        final int keys = GROWTH_KEYS_PER_INITIAL_BUCKET * CallCountTables.INITIAL_BUCKETS;
        Pointer callCounts = CallCountTables.allocateTable(CallCountTables.INITIAL_BUCKETS);
        Pointer types = TypeProfileTables.allocateTable(TypeProfileTables.INITIAL_BUCKETS);
        Assert.assertTrue("could not allocate table test memory", callCounts.isNonNull() && types.isNonNull());
        Pointer previousCallCounts = CallCountProfileRecorder.currentTableForTesting();
        Pointer previousTypes = TypeProfileRecorder.currentTableForTesting();
        CallCountProfileRecorder.setTableForTesting(callCounts);
        TypeProfileRecorder.setTableForTesting(types);
        try {
            for (int index = NO_TOTAL_TEST_KEYS; index < NO_TOTAL_TEST_KEYS + keys; index++) {
                incrementCallCount(CallCountProfileRecorder.isEnabled(), index);
                incrementCallCount(CallCountProfileRecorder.isEnabled(), index);
                recordType(TypeProfileRecorder.isEnabled(), index);
                recordType(TypeProfileRecorder.isEnabled(), index);
            }
            Assert.assertEquals("call-count table total", 0, CallCountProfileRecorder.currentTableForTesting().readLong(CallCountTables.TOTAL_OFFSET));
            Assert.assertEquals("type table total", 0, TypeProfileRecorder.currentTableForTesting().readLong(TypeProfileTables.TOTAL_OFFSET));
        } finally {
            Pointer currentCallCounts = CallCountProfileRecorder.currentTableForTesting();
            Pointer currentTypes = TypeProfileRecorder.currentTableForTesting();
            CallCountProfileRecorder.setTableForTesting(previousCallCounts);
            TypeProfileRecorder.setTableForTesting(previousTypes);
            CallCountTables.mergeIntoShared(currentCallCounts, true);
            TypeProfileTables.mergeIntoShared(currentTypes, true);
            freeUnlessSame(currentCallCounts, previousCallCounts);
            freeUnlessSame(currentTypes, previousTypes);
        }
    }

    /**
     * The events that the statistics of a snapshot report are the sum of its counts, although a
     * thread's table keeps no total: the merge into the shared table sums them. The test counts
     * events into tables of its own that grow, merges them, and, in an instrumented image, starts a
     * thread that counts with the table it gets at its first event and folds it in when it exits.
     */
    @Test
    public void snapshotEventsAreTheSumOfTheCounts() throws InterruptedException {
        final int keys = GROWTH_KEYS_PER_INITIAL_BUCKET * CallCountTables.INITIAL_BUCKETS;
        int threadKey = TOTAL_TEST_KEYS + keys;
        Pointer callCounts = CallCountTables.allocateTable(CallCountTables.INITIAL_BUCKETS);
        Pointer types = TypeProfileTables.allocateTable(TypeProfileTables.INITIAL_BUCKETS);
        Assert.assertTrue("could not allocate table test memory", callCounts.isNonNull() && types.isNonNull());
        Pointer previousCallCounts = CallCountProfileRecorder.currentTableForTesting();
        Pointer previousTypes = TypeProfileRecorder.currentTableForTesting();
        CallCountProfileRecorder.setTableForTesting(callCounts);
        TypeProfileRecorder.setTableForTesting(types);
        long expected = 0;
        try {
            for (int index = TOTAL_TEST_KEYS; index < TOTAL_TEST_KEYS + keys; index++) {
                int repeat = 1 + index % 3;
                for (int i = 0; i < repeat; i++) {
                    incrementCallCount(CallCountProfileRecorder.isEnabled(), index);
                    recordType(TypeProfileRecorder.isEnabled(), index);
                }
                expected += repeat;
            }
        } finally {
            Pointer currentCallCounts = CallCountProfileRecorder.currentTableForTesting();
            Pointer currentTypes = TypeProfileRecorder.currentTableForTesting();
            CallCountProfileRecorder.setTableForTesting(previousCallCounts);
            TypeProfileRecorder.setTableForTesting(previousTypes);
            CallCountTables.mergeIntoShared(currentCallCounts, false);
            TypeProfileTables.mergeIntoShared(currentTypes, false);
            freeUnlessSame(currentCallCounts, previousCallCounts);
            freeUnlessSame(currentTypes, previousTypes);
        }
        boolean threadCounts = CallCountProfileRecorder.isEnabled() && TypeProfileRecorder.isEnabled();
        if (threadCounts) {
            Thread thread = new Thread(() -> {
                for (int i = 0; i < TOTAL_TEST_THREAD_EVENTS; i++) {
                    incrementCallCount(CallCountProfileRecorder.isEnabled(), threadKey);
                    recordType(TypeProfileRecorder.isEnabled(), threadKey);
                }
            });
            thread.start();
            thread.join();
        }
        CallCountTables.takeSnapshot();
        TypeProfileTables.takeSnapshot();
        long callCountSum = 0;
        Pointer snapshot = CallCountTables.SNAPSHOT.get().readWord(0);
        long callCountBuckets = snapshot.isNull() ? 0 : snapshot.readLong(CallCountTables.MASK_OFFSET) + 1;
        for (int index = 0; index < callCountBuckets; index++) {
            int bucket = CallCountTables.HEADER_BYTES + index * CallCountTables.BUCKET_BYTES;
            if (snapshot.readLong(bucket + CallCountTables.BUCKET_KEY) != 0) {
                callCountSum += snapshot.readLong(bucket + CallCountTables.BUCKET_COUNT);
            }
        }
        long typeSum = 0;
        for (int bucket = 0; bucket < TypeProfileTables.snapshotBuckets(); bucket++) {
            if (TypeProfileTables.snapshotKey(bucket) != 0) {
                typeSum += TypeProfileTables.snapshotCount(bucket);
            }
        }
        Assert.assertEquals("call-count events", callCountSum, CallCountProfileRecorder.statistics().events());
        Assert.assertEquals("type events", typeSum, TypeProfileRecorder.statistics().events());
        long testCallCounts = 0;
        for (int index = TOTAL_TEST_KEYS; index < TOTAL_TEST_KEYS + keys; index++) {
            testCallCounts += CallCountProfileRecorder.getCount(index);
        }
        Assert.assertEquals("call counts of the test's keys", expected, testCallCounts);
        Assert.assertEquals("types of the test's keys", expected, typeSnapshotCount(TOTAL_TEST_KEYS, TOTAL_TEST_KEYS + keys));
        if (threadCounts) {
            Assert.assertEquals("call counts of the thread", TOTAL_TEST_THREAD_EVENTS, CallCountProfileRecorder.getCount(threadKey));
            Assert.assertEquals("types of the thread", TOTAL_TEST_THREAD_EVENTS, typeSnapshotCount(threadKey, threadKey + 1));
        }
    }

    /**
     * The sampler makes an image support recurring callbacks, which make every safepoint poll
     * update a counter, only if the image samples stacks: the threads of such an image, and only
     * those, have a stack-sample table. The JFR execution sampler, which the test image may hold,
     * also needs recurring callbacks; the gate's recurring-callback check builds images without it.
     */
    @Test
    public void recurringCallbacksAreSupportedWhereStacksAreSampled() {
        boolean samplesStacks = StackSampleRecorder.currentTableForTesting().isNonNull();
        Assert.assertEquals("the image " + (samplesStacks ? "samples" : "does not sample") + " stacks", samplesStacks, StackSampleRecorder.isPresent());
        if (samplesStacks) {
            Assert.assertTrue("an image that samples stacks supports recurring callbacks", RecurringCallbackSupport.isEnabled());
        } else if (!JfrRecurringCallbackExecutionSampler.isPresent()) {
            Assert.assertFalse("an image that does not sample stacks supports recurring callbacks", RecurringCallbackSupport.isEnabled());
        }
    }

    private static void incrementCallCount(boolean routedThroughRuntime, int counterIndex) {
        if (routedThroughRuntime) {
            CallCountProfileRecorder.increment(counterIndex);
        } else {
            CallCountTables.incrementSlowPath(counterIndex + 1L);
        }
    }

    private static void recordType(boolean routedThroughRuntime, int siteIndex) {
        if (routedThroughRuntime) {
            TypeProfileTables.recordTypeRuntime(siteIndex, 1);
        } else {
            TypeProfileTables.recordSlowPath(typeTableKey(siteIndex));
        }
    }

    /** Frees the table the test installed, or the one growth replaced it with. */
    private static void freeUnlessSame(Pointer current, Pointer previous) {
        if (current.isNonNull() && current.notEqual(previous)) {
            UntrackedNullableNativeMemory.free(current);
        }
    }

    @TargetClass(CallCountProfileRecorder.class)
    static final class CallCountTables {
        // Checkstyle: stop
        @Alias //
        static int INITIAL_BUCKETS;
        @Alias //
        static int MAX_BUCKETS;
        @Alias //
        static int HEADER_BYTES;
        @Alias //
        static int MASK_OFFSET;
        @Alias //
        static int BUCKET_BYTES;
        @Alias //
        static int BUCKET_KEY;
        @Alias //
        static int BUCKET_COUNT;
        @Alias //
        static int TOTAL_OFFSET;
        @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.None, isFinal = true) //
        static FastThreadLocalInt NO_TABLE;
        @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.None, isFinal = true) //
        static CGlobalData<Pointer> SNAPSHOT;
        // Checkstyle: resume

        @Alias
        static native Pointer allocateTable(int buckets);

        @Alias
        static native void mergeIntoShared(Pointer source, boolean clear);

        @Alias
        static native boolean addBounded(Pointer table, long key);

        @Alias
        static native void incrementSlowPath(long key);

        @Alias
        static native void takeSnapshot();
    }

    @TargetClass(TypeProfileRecorder.class)
    static final class TypeProfileTables {
        // Checkstyle: stop
        @Alias //
        static int INITIAL_BUCKETS;
        @Alias //
        static int MAX_BUCKETS;
        @Alias //
        static int HEADER_BYTES;
        @Alias //
        static int MASK_OFFSET;
        @Alias //
        static int BUCKET_BYTES;
        @Alias //
        static int BUCKET_KEY;
        @Alias //
        static int BUCKET_COUNT;
        @Alias //
        static int TOTAL_OFFSET;
        @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.None, isFinal = true) //
        static FastThreadLocalInt NO_TABLE;
        // Checkstyle: resume

        @Alias
        static native Pointer allocateTable(int buckets);

        @Alias
        static native int snapshotBuckets();

        @Alias
        static native long snapshotKey(int index);

        @Alias
        static native long snapshotCount(int index);

        @Alias
        static native boolean addBounded(Pointer table, long key);

        @Alias
        static native void recordTypeRuntime(int siteIndex, int typeId);

        @Alias
        static native void recordSlowPath(long key);

        @Alias
        static native void mergeIntoShared(Pointer source, boolean clear);

        @Alias
        static native void takeSnapshot();
    }

    @TargetClass(StackSampleRecorder.class)
    static final class StackSampleTables {
        // Checkstyle: stop
        @Alias //
        static int MAX_FRAMES;
        @Alias //
        static int SAMPLES_OFFSET;
        @Alias //
        static int DROPPED_OFFSET;
        @Alias //
        static int TRUNCATED_OFFSET;
        @Alias //
        static int DISTINCT_OFFSET;
        @Alias //
        static int BUCKETS_OFFSET;
        @Alias //
        static int BUCKET_MASK_OFFSET;
        @Alias //
        static int ARENA_OFFSET;
        @Alias //
        static int ARENA_CAPACITY_OFFSET;
        @Alias //
        static int INITIAL_BUCKETS;
        @Alias //
        static int MAX_BUCKETS;
        @Alias //
        static int BUCKET_BYTES;
        @Alias //
        static int BUCKET_COUNT;
        @Alias //
        static int INITIAL_ARENA_LONGS;
        @Alias //
        static int MAX_ARENA_LONGS;
        @Alias //
        static int SCRATCH_OFFSET;
        @Alias //
        static int SCRATCH_TRUNCATED;
        @Alias //
        static int SCRATCH_LENGTH;
        @Alias //
        static int NEXT_FREE_OFFSET;
        @Alias @RecomputeFieldValue(kind = RecomputeFieldValue.Kind.None, isFinal = true) //
        static CGlobalData<Pointer> FREE_TABLES;
        // Checkstyle: resume

        @Alias
        static native Pointer allocateTable();
    }

    @TargetClass(className = "com.oracle.svm.core.pgo.StackSampleRecorder", innerClass = "SampleCallback")
    static final class StackSampleCallback {
        @Alias
        static native void record(Pointer table);
    }
}

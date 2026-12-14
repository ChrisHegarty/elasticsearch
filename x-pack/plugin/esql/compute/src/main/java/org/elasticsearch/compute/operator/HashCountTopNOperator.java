/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.compute.operator;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.action.support.SubscribableListener;
import org.elasticsearch.compute.data.Block;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.LongBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.core.Releasables;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PROTOTYPE. {@code STATS COUNT(*) BY bytes_ref_field | SORT count DESC | LIMIT n}, counted by hash instead of by value.
 * <p>
 *     Valid only when this operator sees <strong>every</strong> row of the query: one shard, one node. All drivers of the
 *     data node share one {@link Shared} (it lives in the {@link Factory}), because a value's rows are spread over the
 *     drivers and only the sum of the counts says whether it is in the top {@code n}.
 * </p>
 * <ol>
 *     <li>Pass 1, per driver, per row: hash the bytes to 64 bits, count the hash in a small sketch (one counter per cell, a
 *         cell is shared by many values so it only over counts), remember the hash. Values counted a lot in this driver are
 *         copied, so that the top values can be named later.</li>
 *     <li>Barrier: the sketches are added. The first threshold {@code T} is half of the {@code n}-th largest cell.</li>
 *     <li>A round, per driver: scan the remembered hashes, count exactly those whose cell reaches {@code T}. Barrier.
 *         The last driver adds the exact counts. Every value whose true count is at least {@code T} has a cell at least
 *         {@code T}, so if the {@code n}-th exact count reaches {@code T} the top {@code n} is proven. If not, {@code T} is
 *         halved and the round runs again, down to {@code T = 1}, which counts every hash exactly.</li>
 *     <li>The last driver names the winners and emits them as partial {@code COUNT} groups.</li>
 * </ol>
 * Naming: a driver copies a value when its own cell reaches {@link #CAPTURE_AT}. With {@code retain} the pages are also kept
 * so that any value can be named. Two different values with the same 64 bit hash would be counted as one. Not handled.
 */
public final class HashCountTopNOperator implements Operator {
    private static final Logger logger = LogManager.getLogger(HashCountTopNOperator.class);

    static final int SKETCH_CELLS = 1 << 20;
    /** A driver copies a value once its own cell reaches this. */
    static final int CAPTURE_AT = 64;
    static final int CAPTURE_SLOTS = 1 << 16;
    static final int MAX_CAPTURED = 1 << 15;
    /** Rows a driver reads before it takes part in the decision to count by hash or not. */
    static final int SAMPLE_ROWS = 1 << 16;
    /** Count by hash only if the 10th largest cell of the sample's merged sketch reaches this: the values are skewed. */
    static final int SKEW_MIN = 32;
    /** Most candidates one driver counts in a round. */
    static final int MAX_LOCAL_CANDIDATES = 1 << 22;

    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    public static final class Factory implements OperatorFactory {
        private final int channel;
        private final int topN;
        private final boolean retain;
        private final int maxHotCells;
        private final OperatorFactory fallback;
        private final Shared shared = new Shared();

        /**
         * @param retain keep the pages, to name any value and to be able to fall back
         * @param maxHotCells fall back (needs {@code retain}) when more cells than this would have to be counted exactly
         * @param fallback the regular aggregation, run over the retained pages when hash counting does not pay
         */
        public Factory(int channel, int topN, boolean retain, int maxHotCells, OperatorFactory fallback) {
            this.channel = channel;
            this.topN = topN;
            this.retain = retain;
            this.maxHotCells = maxHotCells;
            this.fallback = fallback;
        }

        @Override
        public Operator get(DriverContext driverContext) {
            // All drivers are created before any of them runs.
            HashCountTopNOperator op = new HashCountTopNOperator(driverContext, channel, topN, retain, maxHotCells, fallback, shared);
            shared.drivers.add(op);
            shared.registered.incrementAndGet();
            return op;
        }

        @Override
        public String describe() {
            return "HashCountTopNOperator[channel=" + channel + ", topN=" + topN + ", retain=" + retain + "]";
        }
    }

    /** One pass over the remembered hashes with one threshold. */
    private static final class Round {
        final int index;
        final int threshold;
        final long startNanos = System.nanoTime();
        final AtomicInteger arrived = new AtomicInteger();
        final SubscribableListener<Void> complete = new SubscribableListener<>();
        volatile Round next;
        volatile boolean proven;
        volatile RuntimeException failure;

        Round(int index, int threshold) {
            this.index = index;
            this.threshold = threshold;
        }
    }

    private static final class Shared {
        final List<HashCountTopNOperator> drivers = new CopyOnWriteArrayList<>();
        final AtomicInteger registered = new AtomicInteger();
        final AtomicInteger sketched = new AtomicInteger();
        final int[] sketch = new int[SKETCH_CELLS];
        final SubscribableListener<Void> sketchesMerged = new SubscribableListener<>();
        volatile Round firstRound;
        final AtomicInteger sampled = new AtomicInteger();
        /** How many of the drivers arrived at the sample because their input ended. */
        final AtomicInteger sampleEnded = new AtomicInteger();
        final SubscribableListener<Void> sampleDecided = new SubscribableListener<>();
        volatile boolean regularAggregation;
        // Guarded by this.
        final Map<Long, byte[]> names = new HashMap<>();
        Map<Long, long[]> exact = new HashMap<>();
        long nullCount;
    }

    private final BlockFactory blockFactory;
    private final int channel;
    private final int topN;
    private final boolean retain;
    private final int maxHotCells;
    private final OperatorFactory fallbackFactory;
    private final DriverContext driverContext;
    private final Shared shared;
    /** The regular aggregation, once the sample showed that counting by hash does not pay. */
    private Operator fallback;
    private final boolean sampling;
    private boolean sampleArrived;
    private boolean sampleSettled;
    private boolean finishRequested;

    /** Allocated by the first row, so that a driver without input does not pay for it. */
    private int[] sketch;
    private long[] hashes = new long[8 * 1024];
    private int rows;
    private long nullCount;
    /** Copies of frequent values, by hash: an open addressing table, no boxing in the per row path. */
    private final long[] capturedKeys = new long[CAPTURE_SLOTS];
    private final byte[][] capturedValues = new byte[CAPTURE_SLOTS][];
    private int capturedSize;
    /** With {@code retain}: the pages, and the index into {@link #hashes} of each page's first value. */
    private final List<Page> retained = new ArrayList<>();
    private final List<Integer> retainedStart = new ArrayList<>();

    private enum Stage {
        INPUT,
        WAIT_SKETCHES,
        COUNT,
        WAIT_ROUND,
        DONE
    }

    private Stage stage = Stage.INPUT;
    private Round round;
    private Page output;

    HashCountTopNOperator(
        DriverContext driverContext,
        int channel,
        int topN,
        boolean retain,
        int maxHotCells,
        OperatorFactory fallbackFactory,
        Shared shared
    ) {
        this.driverContext = driverContext;
        this.maxHotCells = maxHotCells;
        this.fallbackFactory = fallbackFactory;
        this.sampling = retain && fallbackFactory != null;
        this.blockFactory = driverContext.blockFactory();
        this.channel = channel;
        this.topN = topN;
        this.retain = retain;
        this.shared = shared;
    }

    @Override
    public boolean needsInput() {
        settleSample();
        if (fallback != null) {
            return finishRequested == false && fallback.needsInput();
        }
        if (sampleArrived && sampleSettled == false) {
            return false; // wait for the others to read their sample
        }
        return stage == Stage.INPUT && finishRequested == false;
    }

    /** Once every driver has read its sample: act on the decision. */
    private void settleSample() {
        if (sampling == false || sampleArrived == false || sampleSettled || shared.sampleDecided.isDone() == false) {
            return;
        }
        sampleSettled = true;
        if (shared.regularAggregation) {
            hashes = null;
            fallback = fallbackFactory.get(driverContext);
            for (int i = 0; i < retained.size(); i++) {
                Page page = retained.get(i);
                retained.set(i, null);
                fallback.addInput(page); // takes the page
            }
            retained.clear();
            if (finishRequested) {
                fallback.finish();
            }
        } else if (finishRequested == false) {
            // More input is coming: only the hashes are needed from here on
            for (Page page : retained) {
                page.releaseBlocks();
            }
            retained.clear();
            retainedStart.clear();
        } else {
            // The whole input is retained: it can name any value
            beginCounting();
        }
    }

    /**
     * This driver has read its sample, or all it has. The last driver to arrive decides. When every driver's whole input fit in its
     * sample, the input is small and the fixed cost of the sketches (allocating, merging and scanning a million cells per driver)
     * is more than counting it the regular way, so it does not even merge them.
     */
    private void arriveAtSample() {
        if (sampling == false || sampleArrived) {
            return;
        }
        sampleArrived = true;
        if (finishRequested) {
            shared.sampleEnded.incrementAndGet();
        }
        if (shared.sampled.incrementAndGet() == shared.registered.get()) {
            // Every driver has arrived and none reads input until the decision is made, so the sketches are stable
            // Drivers whose input ended inside the sample read less than SAMPLE_ROWS rows. When fewer than half of the drivers have
            // more than that, the input is small or sits in a few slices, and the regular aggregation is cheaper than the rounds.
            int registered = shared.registered.get();
            boolean small = (registered - shared.sampleEnded.get()) * 2 < registered;
            int[] top = new int[topN];
            if (small == false) {
                int[] merged = new int[SKETCH_CELLS];
                for (HashCountTopNOperator driver : shared.drivers) {
                    int[] other = driver.sketch;
                    if (other == null) {
                        continue;
                    }
                    for (int i = 0; i < merged.length; i++) {
                        merged[i] += other[i];
                    }
                }
                for (int c : merged) {
                    if (c > top[0]) {
                        top[0] = c;
                        for (int i = 0; i + 1 < topN && top[i] > top[i + 1]; i++) {
                            int t = top[i];
                            top[i] = top[i + 1];
                            top[i + 1] = t;
                        }
                    }
                }
            }
            shared.regularAggregation = small || top[0] < SKEW_MIN;
            logger.info(
                "hash count sample: [{}] of the [{}]th largest cell, {}{}",
                top[0],
                topN,
                shared.regularAggregation ? "regular aggregation" : "counting by hash",
                small ? " (small input or few slices)" : ""
            );
            shared.sampleDecided.onResponse(null);
        }
    }

    @Override
    public void addInput(Page page) {
        if (fallback != null) {
            fallback.addInput(page);
            return;
        }
        boolean keep = false;
        try {
            BytesRefBlock block = page.getBlock(channel);
            BytesRef scratch = new BytesRef();
            int positions = block.getPositionCount();
            if (hashes.length < rows + positions * 2) {
                hashes = Arrays.copyOf(hashes, Math.max(hashes.length * 2, rows + positions * 2));
            }
            if (sampling && sampleArrived == false) {
                retained.add(page);
                retainedStart.add(rows);
                keep = true;
            }
            if (this.sketch == null) {
                this.sketch = new int[SKETCH_CELLS];
            }
            final int[] sketch = this.sketch;
            for (int p = 0; p < positions; p++) {
                if (block.isNull(p)) {
                    nullCount++;
                    continue;
                }
                int first = block.getFirstValueIndex(p);
                for (int i = 0, n = block.getValueCount(p); i < n; i++) {
                    BytesRef ref = block.getBytesRef(first + i, scratch);
                    long h = hash(ref.bytes, ref.offset, ref.length);
                    if (rows == hashes.length) {
                        hashes = Arrays.copyOf(hashes, hashes.length * 2);
                    }
                    hashes[rows++] = h;
                    int cell = (int) (h >>> 40) & (SKETCH_CELLS - 1);
                    if (++sketch[cell] >= CAPTURE_AT) {
                        capture(h, ref);
                    }
                }
            }
        } finally {
            if (keep == false) {
                page.releaseBlocks();
            }
        }
        if (sampling && sampleArrived == false && rows >= SAMPLE_ROWS) {
            arriveAtSample();
        }
    }

    private void capture(long h, BytesRef ref) {
        if (capturedSize >= MAX_CAPTURED) {
            return; // out of room: a value we could not copy has to be named from the retained pages
        }
        int slot = (int) h & (CAPTURE_SLOTS - 1);
        while (capturedValues[slot] != null) {
            if (capturedKeys[slot] == h) {
                return;
            }
            slot = (slot + 1) & (CAPTURE_SLOTS - 1);
        }
        capturedSize++;
        capturedKeys[slot] = h;
        capturedValues[slot] = Arrays.copyOfRange(ref.bytes, ref.offset, ref.offset + ref.length);
    }

    @Override
    public void finish() {
        if (finishRequested) {
            return;
        }
        finishRequested = true;
        if (fallback != null) {
            fallback.finish();
            return;
        }
        arriveAtSample();
        settleSample(); // acts if every driver already read its sample
        if (fallback == null && (sampling == false || sampleSettled)) {
            beginCounting();
        }
    }

    /** All input is in: add the sketch to the shared one, the last driver sets the first threshold. */
    private void beginCounting() {
        if (stage != Stage.INPUT) {
            return;
        }
        stage = Stage.WAIT_SKETCHES;
        synchronized (shared) {
            if (sketch != null) {
                int[] merged = shared.sketch;
                for (int i = 0; i < merged.length; i++) {
                    merged[i] += sketch[i];
                }
            }
            for (int i = 0; i < CAPTURE_SLOTS; i++) {
                if (capturedValues[i] != null) {
                    shared.names.putIfAbsent(capturedKeys[i], capturedValues[i]);
                }
            }
            shared.nullCount += nullCount;
        }
        if (shared.sketched.incrementAndGet() == shared.registered.get()) {
            // Half of the n-th largest cell.
            int[] top = new int[topN];
            for (int c : shared.sketch) {
                if (c > top[0]) {
                    top[0] = c;
                    for (int i = 0; i + 1 < topN && top[i] > top[i + 1]; i++) {
                        int t = top[i];
                        top[i] = top[i + 1];
                        top[i + 1] = t;
                    }
                }
            }
            int threshold = Math.max(1, top[0] / 2);
            shared.firstRound = new Round(0, threshold);
            shared.sketchesMerged.onResponse(null);
        }
    }

    @Override
    public IsBlockedResult isBlocked() {
        if (fallback != null) {
            return fallback.isBlocked();
        }
        if (sampling && sampleArrived && sampleSettled == false && shared.sampleDecided.isDone() == false) {
            return new IsBlockedResult(shared.sampleDecided, "waiting for the other drivers to read their sample");
        }
        if (stage == Stage.WAIT_SKETCHES && shared.sketchesMerged.isDone() == false) {
            return new IsBlockedResult(shared.sketchesMerged, "waiting for the sketches");
        }
        if (stage == Stage.WAIT_ROUND && round.complete.isDone() == false) {
            return new IsBlockedResult(round.complete, "waiting for the other drivers to count");
        }
        return NOT_BLOCKED;
    }

    @Override
    public boolean isFinished() {
        if (fallback != null) {
            return fallback.isFinished();
        }
        return stage == Stage.DONE && output == null;
    }

    @Override
    public boolean canProduceMoreDataWithoutExtraInput() {
        if (fallback != null) {
            return fallback.canProduceMoreDataWithoutExtraInput();
        }
        return stage != Stage.INPUT && isFinished() == false;
    }

    @Override
    public Page getOutput() {
        settleSample();
        if (fallback != null) {
            return fallback.getOutput();
        }
        while (true) {
            switch (stage) {
                case INPUT -> {
                    return null;
                }
                case WAIT_SKETCHES -> {
                    if (shared.sketchesMerged.isDone() == false) {
                        return null;
                    }
                    round = shared.firstRound;
                    stage = Stage.COUNT;
                }
                case COUNT -> {
                    boolean last = countAndArrive();
                    if (last) {
                        endRound();
                    }
                    stage = Stage.WAIT_ROUND;
                }
                case WAIT_ROUND -> {
                    if (round.complete.isDone() == false) {
                        return null;
                    }
                    if (round.failure != null) {
                        throw round.failure;
                    }
                    if (round.proven) {
                        stage = Stage.DONE;
                    } else {
                        round = round.next;
                        stage = Stage.COUNT;
                    }
                }
                case DONE -> {
                    Page result = output;
                    output = null;
                    return result;
                }
            }
        }
    }

    /** Count the candidates of the round, add them to the shared counts. True if this is the last driver of the round. */
    private boolean countAndArrive() {
        final int threshold = round.threshold;
        final int[] merged = shared.sketch; // read only from here on
        int capacity = 1 << 12;
        long[] keys = new long[capacity];
        int[] counts = new int[capacity];
        int size = 0;
        final int mask = SKETCH_CELLS - 1;
        for (int r = 0; r < rows; r++) {
            long h = hashes[r];
            if (merged[(int) (h >>> 40) & mask] < threshold) {
                continue;
            }
            int slot = (int) (h ^ (h >>> 32)) & (capacity - 1);
            while (counts[slot] != 0 && keys[slot] != h) {
                slot = (slot + 1) & (capacity - 1);
            }
            if (counts[slot] == 0) {
                if (size + 1 > capacity / 2) {
                    if (size + 1 > MAX_LOCAL_CANDIDATES) {
                        round.failure = new IllegalStateException(
                            "round [" + round.index + "] threshold [" + threshold + "]: too many candidates to count by hash"
                        );
                        break;
                    }
                    int newCapacity = capacity * 2;
                    long[] newKeys = new long[newCapacity];
                    int[] newCounts = new int[newCapacity];
                    for (int i = 0; i < capacity; i++) {
                        if (counts[i] != 0) {
                            int s = (int) (keys[i] ^ (keys[i] >>> 32)) & (newCapacity - 1);
                            while (newCounts[s] != 0) {
                                s = (s + 1) & (newCapacity - 1);
                            }
                            newKeys[s] = keys[i];
                            newCounts[s] = counts[i];
                        }
                    }
                    keys = newKeys;
                    counts = newCounts;
                    capacity = newCapacity;
                    slot = (int) (h ^ (h >>> 32)) & (capacity - 1);
                    while (counts[slot] != 0) {
                        slot = (slot + 1) & (capacity - 1);
                    }
                }
                keys[slot] = h;
                size++;
            }
            counts[slot]++;
        }
        synchronized (shared) {
            if (round.failure == null) {
                for (int i = 0; i < capacity; i++) {
                    if (counts[i] != 0) {
                        shared.exact.computeIfAbsent(keys[i], k -> new long[1])[0] += counts[i];
                    }
                }
            }
        }
        return round.arrived.incrementAndGet() == shared.registered.get();
    }

    /** The last driver of a round decides whether the top n is proven and, if so, builds the result. */
    private void endRound() {
        try {
            if (round.failure == null) {
                List<Map.Entry<Long, long[]>> entries = new ArrayList<>(shared.exact.entrySet());
                entries.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
                int n = Math.min(topN, entries.size());
                long nth = n == topN ? entries.get(topN - 1).getValue()[0] : -1;
                boolean proven = round.threshold <= 1 || (n == topN && nth >= round.threshold);
                logger.info(
                    "hash count round [{}] threshold [{}] candidates [{}] nth [{}] proven [{}] took [{}ms]",
                    round.index,
                    round.threshold,
                    entries.size(),
                    nth,
                    proven,
                    (System.nanoTime() - round.startNanos) / 1_000_000
                );
                if (proven) {
                    output = result(entries, n);
                    round.proven = true;
                } else {
                    shared.exact = new HashMap<>();
                    round.next = new Round(round.index + 1, round.threshold / 2);
                }
            }
        } catch (RuntimeException e) {
            round.failure = e;
        } finally {
            round.complete.onResponse(null);
        }
    }

    private Page result(List<Map.Entry<Long, long[]>> entries, int n) {
        int rowsOut = n + (shared.nullCount > 0 ? 1 : 0);
        if (rowsOut == 0) {
            return null;
        }
        Block keys = null;
        Block counts = null;
        Block seen = null;
        boolean success = false;
        try {
            try (
                BytesRefBlock.Builder k = blockFactory.newBytesRefBlockBuilder(rowsOut);
                LongBlock.Builder c = blockFactory.newLongBlockBuilder(rowsOut)
            ) {
                if (shared.nullCount > 0) {
                    k.appendNull();
                    c.appendLong(shared.nullCount);
                }
                for (int i = 0; i < n; i++) {
                    long h = entries.get(i).getKey();
                    byte[] name = shared.names.get(h);
                    for (int d = 0; name == null && d < shared.drivers.size(); d++) {
                        name = shared.drivers.get(d).find(h);
                    }
                    if (name == null) {
                        throw new IllegalStateException("no driver copied a top value and the pages were not retained");
                    }
                    k.appendBytesRef(new BytesRef(name));
                    c.appendLong(entries.get(i).getValue()[0]);
                }
                keys = k.build();
                counts = c.build();
            }
            seen = blockFactory.newConstantBooleanBlockWith(true, rowsOut);
            success = true;
            return new Page(keys, counts, seen);
        } finally {
            if (success == false) {
                Releasables.closeExpectNoException(keys, counts, seen);
            }
        }
    }

    /** The bytes of the first value with this hash in the retained pages, or null. */
    private byte[] find(long h) {
        if (retain == false) {
            return null;
        }
        for (int r = 0; r < rows; r++) {
            if (hashes[r] != h) {
                continue;
            }
            int page = pageOf(r);
            BytesRefBlock block = retained.get(page).getBlock(channel);
            int index = r - retainedStart.get(page);
            BytesRef scratch = new BytesRef();
            for (int p = 0; p < block.getPositionCount(); p++) {
                if (block.isNull(p)) {
                    continue;
                }
                int n = block.getValueCount(p);
                if (index < n) {
                    BytesRef ref = block.getBytesRef(block.getFirstValueIndex(p) + index, scratch);
                    return Arrays.copyOfRange(ref.bytes, ref.offset, ref.offset + ref.length);
                }
                index -= n;
            }
        }
        return null;
    }

    /** The last retained page that starts at or before {@code row}. */
    private int pageOf(int row) {
        int lo = 0;
        int hi = retainedStart.size() - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (retainedStart.get(mid) <= row) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    @Override
    public void close() {
        if (output != null) {
            output.releaseBlocks();
            output = null;
        }
        for (Page page : retained) {
            if (page != null) {
                page.releaseBlocks();
            }
        }
        retained.clear();
        if (fallback != null) {
            fallback.close();
        }
    }

    @Override
    public String toString() {
        return "HashCountTopNOperator[channel=" + channel + ", topN=" + topN + ", retain=" + retain + "]";
    }

    private static long mix(long h) {
        h ^= h >>> 32;
        h *= 0x9E3779B97F4A7C15L;
        h ^= h >>> 29;
        h *= 0xBF58476D1CE4E5B9L;
        return h ^ (h >>> 32);
    }

    /** 64 bit hash of {@code bytes[offset, offset + length)}, 8 bytes at a time. */
    static long hash(byte[] bytes, int offset, int length) {
        long h = 0x2545F4914F6CDD1DL ^ length;
        int i = 0;
        for (; i + 8 <= length; i += 8) {
            h = (h ^ (long) LONG.get(bytes, offset + i)) * 0x9FB21C651E98DF25L;
            h ^= h >>> 29;
        }
        if (i < length) {
            long tail = 0;
            int rest = length - i;
            if (offset + i + 8 <= bytes.length) {
                tail = (long) LONG.get(bytes, offset + i) & (-1L >>> (64 - 8 * rest));
            } else {
                for (int j = 0; j < rest; j++) {
                    tail |= (bytes[offset + i + j] & 0xffL) << (8 * j);
                }
            }
            h = (h ^ tail) * 0x9FB21C651E98DF25L;
            h ^= h >>> 29;
        }
        return mix(h);
    }
}

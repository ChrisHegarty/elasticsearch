/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.esql;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
import org.elasticsearch.common.breaker.NoopCircuitBreaker;
import org.elasticsearch.common.util.BigArrays;
import org.elasticsearch.compute.aggregation.AggregatorMode;
import org.elasticsearch.compute.aggregation.CountAggregatorFunction;
import org.elasticsearch.compute.aggregation.blockhash.BlockHash;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.ElementType;
import org.elasticsearch.compute.data.LongBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.operator.DriverContext;
import org.elasticsearch.compute.operator.HashAggregationOperator;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Ceiling for {@code STATS COUNT(*) BY URL | SORT c DESC | LIMIT 10} over a plain (no ordinals) string column.
 * Reads length prefixed URLs (ClickHouse RowBinary, {@code SELECT URL ... FORMAT RowBinary}) from {@code -Dclickbench.urls}.
 * <ul>
 *     <li>{@code hashAgg}: what ES|QL does today for the INITIAL phase: {@link HashAggregationOperator} over
 *         pages of {@link BytesRefBlock}. Excludes the final merge.</li>
 *     <li>{@code hashOnly}: a 64 bit hash of every value. The floor for any approach that looks at every byte.</li>
 *     <li>{@code twoPass}: pass 1 hashes each value, counts it in a small sketch of saturating-free int counters and
 *         remembers the hash. Pass 2 scans the remembered hashes, exactly counts those whose sketch cell can reach
 *         the top N and keeps one row per candidate to resolve the string. Exact, as long as the hash has no
 *         collision among candidates.</li>
 * </ul>
 */
@Warmup(iterations = 3, time = 3, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 3, timeUnit = TimeUnit.SECONDS)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = { "-Xmx10g", "-Xms10g" })
public class HashCountCeilingBenchmark {
    static {
        BenchmarkLogging.configure();
    }

    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final BlockFactory blockFactory = BlockFactory.builder(BigArrays.NON_RECYCLING_INSTANCE)
        .breaker(NoopCircuitBreaker.INSTANCE)
        .build();
    private static final int TOP = 10;

    /** First row and number of rows to use. One driver sees about 1/19 of the 20M rows. */
    @Param({ "1050000", "20000000" })
    public int rows;

    @Param({ "4096" })
    public int pageSize;

    @Param({ "1048576" })
    public int sketchCells;

    @Param({ "hashAgg", "hashOnly", "twoPass" })
    public String impl;

    private byte[] bytes;
    private int[] offsets; // rows + 1
    private List<Page> pages;
    private long[] expectedTop;

    @Setup
    public void setup() throws IOException {
        byte[] file = Files.readAllBytes(Path.of(System.getProperty("clickbench.urls", "/tmp/urls20m.rowbin")));
        offsets = new int[rows + 1];
        bytes = new byte[file.length];
        int in = 0;
        int out = 0;
        for (int r = 0; r < rows; r++) {
            int len = 0;
            int shift = 0;
            int b;
            do {
                b = file[in++] & 0xff;
                len |= (b & 0x7f) << shift;
                shift += 7;
            } while ((b & 0x80) != 0);
            offsets[r] = out;
            System.arraycopy(file, in, bytes, out, len);
            in += len;
            out += len;
        }
        offsets[rows] = out;
        bytes = Arrays.copyOf(bytes, out + 8); // 8 bytes of slack so a long read at the end is in bounds
        pages = new ArrayList<>();
        for (int start = 0; start < rows; start += pageSize) {
            int end = Math.min(rows, start + pageSize);
            try (BytesRefBlock.Builder b = blockFactory.newBytesRefBlockBuilder(end - start)) {
                BytesRef ref = new BytesRef();
                for (int r = start; r < end; r++) {
                    ref.bytes = bytes;
                    ref.offset = offsets[r];
                    ref.length = offsets[r + 1] - offsets[r];
                    b.appendBytesRef(ref);
                }
                pages.add(new Page(b.build(), blockFactory.newConstantIntBlockWith(1, end - start)));
            }
        }
        expectedTop = referenceTop();
        long[] actual = twoPass();
        if (Arrays.equals(expectedTop, actual) == false) {
            throw new AssertionError("expected " + Arrays.toString(expectedTop) + " but twoPass found " + Arrays.toString(actual));
        }
        long counted = hashAgg()[0];
        if (counted != rows) {
            throw new AssertionError("hashAgg counted [" + counted + "] rows, expected [" + rows + "]");
        }
        System.out.println("rows=" + rows + " top counts=" + Arrays.toString(expectedTop));
    }

    @Benchmark
    public long[] benchmark() {
        return switch (impl) {
            case "hashAgg" -> hashAgg();
            case "hashOnly" -> new long[] { hashOnly() };
            case "twoPass" -> twoPass();
            default -> throw new IllegalArgumentException(impl);
        };
    }

    private long[] referenceTop() {
        Map<String, int[]> counts = new HashMap<>();
        for (int r = 0; r < rows; r++) {
            counts.computeIfAbsent(new String(bytes, offsets[r], offsets[r + 1] - offsets[r], StandardCharsets.ISO_8859_1), k -> new int[1])[0]++;
        }
        return counts.values().stream().mapToLong(c -> c[0]).boxed().sorted((a, b) -> Long.compare(b, a)).limit(TOP).mapToLong(l -> l).toArray();
    }

    // ---- hashAgg ----

    private long[] hashAgg() {
        DriverContext driverContext = new DriverContext(BigArrays.NON_RECYCLING_INSTANCE, blockFactory, null);
        long[] top = new long[1]; // total of the counts: INITIAL emits partial groups, the merge is not part of this measurement
        try (
            HashAggregationOperator agg = new HashAggregationOperator.Builder().mode(AggregatorMode.INITIAL)
                .aggregators(List.of(CountAggregatorFunction.supplier().groupingAggregatorFactory(AggregatorMode.INITIAL, List.of(1))))
                .groups(List.of(new BlockHash.GroupSpec(0, ElementType.BYTES_REF)))
                .build()
                .get(driverContext)
        ) {
            for (Page page : pages) {
                agg.addInput(page.shallowCopy());
                Page partial;
                while ((partial = agg.getOutput()) != null) {
                    track(top, partial);
                    partial.releaseBlocks();
                }
            }
            agg.finish();
            while (agg.isFinished() == false) {
                Page out = agg.getOutput();
                if (out != null) {
                    track(top, out);
                    out.releaseBlocks();
                }
            }
        }
        return top;
    }

    private static void track(long[] top, Page page) {
        LongBlock count = page.getBlock(1);
        for (int p = 0; p < count.getPositionCount(); p++) {
            top[0] += count.getLong(count.getFirstValueIndex(p));
        }
    }

    // ---- hashing ----

    private static long mix(long h) {
        h ^= h >>> 32;
        h *= 0x9E3779B97F4A7C15L;
        h ^= h >>> 29;
        h *= 0xBF58476D1CE4E5B9L;
        return h ^ (h >>> 32);
    }

    /** 64 bit hash of {@code bytes[from, to)}, 8 bytes at a time. */
    private long hash(int from, int to) {
        long h = 0x2545F4914F6CDD1DL ^ (to - from);
        int i = from;
        for (; i + 8 <= to; i += 8) {
            h = (h ^ (long) LONG.get(bytes, i)) * 0x9FB21C651E98DF25L;
            h ^= h >>> 29;
        }
        if (i < to) {
            long tail = (long) LONG.get(bytes, i);
            tail &= -1L >>> (64 - 8 * (to - i)); // keep only the bytes inside the value
            h = (h ^ tail) * 0x9FB21C651E98DF25L;
            h ^= h >>> 29;
        }
        return mix(h);
    }

    private long hashOnly() {
        long acc = 0;
        for (int r = 0; r < rows; r++) {
            acc += hash(offsets[r], offsets[r + 1]);
        }
        return acc;
    }

    // ---- twoPass ----

    private long[] twoPass() {
        // Pass 1: hash, count in the sketch, remember the hash.
        int mask = sketchCells - 1;
        int[] sketch = new int[sketchCells];
        long[] hashes = new long[rows];
        for (int r = 0; r < rows; r++) {
            long h = hash(offsets[r], offsets[r + 1]);
            hashes[r] = h;
            sketch[(int) (h >>> 40) & mask]++;
        }
        // Threshold: half of the TOP-th largest cell. Exact counts are only trusted if the TOP-th exact count reaches it.
        int threshold = topCell(sketch) / 2;
        while (true) {
            long[] top = pass2(hashes, sketch, mask, Math.max(threshold, 1));
            if (top != null) {
                return top;
            }
            threshold /= 2;
        }
    }

    private static int topCell(int[] sketch) {
        int[] top = new int[TOP];
        for (int c : sketch) {
            if (c > top[0]) {
                top[0] = c;
                // keep top[0] the smallest of the TOP largest
                int i = 0;
                while (i + 1 < TOP && top[i] > top[i + 1]) {
                    int t = top[i];
                    top[i] = top[i + 1];
                    top[i + 1] = t;
                    i++;
                }
            }
        }
        return top[0];
    }

    /** Exact counts for every value whose sketch cell is at least {@code threshold}. Null if the top N can't be proven. */
    private long[] pass2(long[] hashes, int[] sketch, int mask, int threshold) {
        int capacity = 1 << 16;
        long[] keys = new long[capacity];
        int[] counts = new int[capacity];
        int[] firstRow = new int[capacity];
        int size = 0;
        for (int r = 0; r < rows; r++) {
            long h = hashes[r];
            if (sketch[(int) (h >>> 40) & mask] < threshold) {
                continue;
            }
            int slot = (int) h & (capacity - 1);
            while (counts[slot] != 0 && keys[slot] != h) {
                slot = (slot + 1) & (capacity - 1);
            }
            if (counts[slot] == 0) {
                keys[slot] = h;
                firstRow[slot] = r;
                if (++size > capacity / 2) {
                    return null; // too many candidates: a real implementation falls back to the hash aggregation
                }
            }
            counts[slot]++;
        }
        long[] top = new long[TOP];
        for (int i = 0; i < capacity; i++) {
            if (counts[i] > top[TOP - 1]) {
                top[TOP - 1] = counts[i];
                Arrays.sort(top);
                for (int j = 0; j < TOP / 2; j++) {
                    long t = top[j];
                    top[j] = top[TOP - 1 - j];
                    top[TOP - 1 - j] = t;
                }
            }
        }
        // Every value with a true count of at least threshold is a candidate, so the top N is proven if the Nth count reaches it.
        return top[TOP - 1] >= threshold ? top : null;
    }
}

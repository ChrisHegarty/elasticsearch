/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.compute.operator;

import org.apache.lucene.index.DocValues;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.SortedDocValues;
import org.apache.lucene.index.SortedSetDocValues;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.common.util.BigArrays;
import org.elasticsearch.common.util.BitArray;
import org.elasticsearch.common.util.BytesRefHashTable;
import org.elasticsearch.common.util.IntArray;
import org.elasticsearch.common.util.LongArray;
import org.elasticsearch.compute.aggregation.blockhash.HashImplFactory;
import org.elasticsearch.compute.data.Block;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.DocBlock;
import org.elasticsearch.compute.data.DocVector;
import org.elasticsearch.compute.data.IntVector;
import org.elasticsearch.compute.data.LongBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.lucene.IndexedByShardId;
import org.elasticsearch.compute.lucene.read.ValuesSourceReaderOperator;
import org.elasticsearch.core.RefCounted;
import org.elasticsearch.core.Releasables;
import org.elasticsearch.index.mapper.BlockLoader;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

/**
 * {@code STATS COUNT(*) BY keyword_field} computed by counting <strong>segment ordinals</strong>.
 * <p>
 *     Consumes pages of doc ids (what {@code LuceneSourceOperator} emits) instead of pages of loaded values.
 *     For each segment it reads the doc values ordinal of every document and increments a counter indexed
 *     by that ordinal. Nothing is looked up or hashed per document. When the segment is done (the next page
 *     comes from another segment, or the operator finishes) it visits the ordinals that were seen, in
 *     ascending order, resolves each term <em>once</em> with {@code lookupOrd}, adds it to a hash shared
 *     by all segments and adds the segment's count to the term's total.
 * </p>
 * <p>
 *     Compared with {@code ValuesSourceReaderOperator -> HashAggregationOperator}, which builds a per page
 *     dictionary (a {@code lookupOrd} per distinct ordinal per page) and hashes it into a group per page,
 *     this does one {@code lookupOrd} and one hash probe per distinct term <em>per segment</em>.
 * </p>
 * <p>
 *     Output is a single page of {@code [key, count, seen]}: the intermediate layout of a grouping
 *     {@code COUNT} in {@code INITIAL} mode, so it can feed a {@code FINAL} {@code HashAggregationOperator}.
 * </p>
 * <p>
 *     Not handled yet: pages that aren't single segment and non decreasing, fields without doc values,
 *     selective queries (the counter array is sized to the segment's whole dictionary, the reason the old
 *     {@code OrdinalsGroupingOperator} was slower on sparse input), partial emit, memory based fallback.
 * </p>
 */
public final class SegmentOrdinalCountOperator implements Operator {
    public record Factory(
        IndexedByShardId<? extends ValuesSourceReaderOperator.ShardContext> shardContexts,
        ValuesSourceReaderOperator.BuildLoader buildLoader,
        String field,
        int docChannel
    ) implements OperatorFactory {

        @Override
        public Operator get(DriverContext driverContext) {
            return new SegmentOrdinalCountOperator(driverContext, shardContexts, buildLoader, field, docChannel);
        }

        @Override
        public String describe() {
            return "SegmentOrdinalCountOperator[field=" + field + "]";
        }
    }

    private final DriverContext driverContext;
    private final BlockFactory blockFactory;
    private final BigArrays bigArrays;
    private final IndexedByShardId<? extends ValuesSourceReaderOperator.ShardContext> shardContexts;
    private final ValuesSourceReaderOperator.BuildLoader buildLoader;
    private final Map<Integer, BlockLoader> blockLoaders = new HashMap<>();
    private final String field;
    private final int docChannel;

    /** Terms from all segments, mapped to a group id. */
    private final BytesRefHashTable hash;
    /** Total count by group id. */
    private LongArray totals;
    private long nullCount;

    // The segment being counted.
    private int currentShard = -1;
    private int currentSegment = -1;
    private RefCounted currentShardRefs;
    private SortedDocValues single;
    private SortedSetDocValues multi;
    /** Number of docs per segment ordinal. Sized to the largest dictionary seen, reset by {@link #flushSegment}. */
    private IntArray segmentCounts;
    /** Segment ordinals with a non zero count. */
    private BitArray segmentSeen;

    private boolean finished;
    private boolean outputDone;

    public SegmentOrdinalCountOperator(
        DriverContext driverContext,
        IndexedByShardId<? extends ValuesSourceReaderOperator.ShardContext> shardContexts,
        ValuesSourceReaderOperator.BuildLoader buildLoader,
        String field,
        int docChannel
    ) {
        this.driverContext = driverContext;
        this.buildLoader = buildLoader;
        this.blockFactory = driverContext.blockFactory();
        this.bigArrays = driverContext.bigArrays();
        this.shardContexts = shardContexts;
        this.field = field;
        this.docChannel = docChannel;
        // Prototype: not leak safe if an allocation throws half way.
        this.hash = HashImplFactory.newBytesRefHash(blockFactory);
        this.totals = bigArrays.newLongArray(1024, true);
        this.segmentCounts = bigArrays.newIntArray(1024, true);
        this.segmentSeen = new BitArray(1024, bigArrays);
    }

    @Override
    public boolean needsInput() {
        return finished == false;
    }

    @Override
    public void addInput(Page page) {
        try {
            DocVector docVector = page.<DocBlock>getBlock(docChannel).asVector();
            if (docVector == null || docVector.singleSegmentNonDecreasing() == false) {
                throw new IllegalStateException("segment ordinal count needs pages of one segment with non decreasing doc ids");
            }
            int shard = docVector.shards().getInt(0);
            int segment = docVector.segments().getInt(0);
            IntVector docs = docVector.docs();
            if (shard != currentShard || segment != currentSegment || canReuseDocValues(docs.getInt(0)) == false) {
                flushSegment();
                openSegment(docVector, shard, segment);
            }
            if (single != null) {
                countSingle(docs);
            } else if (multi != null) {
                countMulti(docs);
            } else {
                nullCount += docs.getPositionCount();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            page.releaseBlocks();
        }
    }

    private boolean canReuseDocValues(int firstDoc) {
        int docId = single != null ? single.docID() : multi != null ? multi.docID() : -1;
        return docId <= firstDoc;
    }

    private void openSegment(DocVector docVector, int shard, int segment) throws IOException {
        LeafReaderContext leaf = shardContexts.get(shard).reader().leaves().get(segment);
        RefCounted refs = docVector.shardRefCounted(shard);
        refs.mustIncRef();
        currentShardRefs = refs;
        currentShard = shard;
        currentSegment = segment;
        BlockLoader loader = blockLoaders.computeIfAbsent(shard, k -> buildLoader.build(driverContext, k).loader());
        if (loader.supportsOrdinals() == false) {
            // The optimizer only plans this for fields that do, see SearchStats#readsSegmentOrdinals
            throw new IllegalStateException("[" + field + "] does not read ordinals on shard [" + shard + "]: " + loader);
        }
        SortedSetDocValues dv = loader.ordinals(leaf);
        single = DocValues.unwrapSingleton(dv);
        multi = single == null ? dv : null;
        long valueCount = dv.getValueCount();
        if (valueCount > 0) {
            segmentCounts = bigArrays.grow(segmentCounts, valueCount);
        }
    }

    private void addTerm(BytesRef term, long count) {
        long id = hash.add(term);
        if (id < 0) {
            id = -1 - id;
        }
        totals = bigArrays.grow(totals, id + 1);
        totals.increment(id, count);
    }

    private void countSingle(IntVector docs) throws IOException {
        final SortedDocValues dv = single;
        final IntArray counts = segmentCounts;
        final BitArray seen = segmentSeen;
        final int positions = docs.getPositionCount();
        long nulls = 0;
        for (int p = 0; p < positions; p++) {
            if (dv.advanceExact(docs.getInt(p))) {
                int ord = dv.ordValue();
                if (counts.increment(ord, 1) == 1) {
                    seen.set(ord);
                }
            } else {
                nulls++;
            }
        }
        nullCount += nulls;
    }

    private void countMulti(IntVector docs) throws IOException {
        final SortedSetDocValues dv = multi;
        final IntArray counts = segmentCounts;
        final BitArray seen = segmentSeen;
        final int positions = docs.getPositionCount();
        for (int p = 0; p < positions; p++) {
            if (dv.advanceExact(docs.getInt(p)) == false) {
                nullCount++;
                continue;
            }
            for (int i = 0, n = dv.docValueCount(); i < n; i++) {
                long ord = dv.nextOrd();
                if (counts.increment(ord, 1) == 1) {
                    seen.set(ord);
                }
            }
        }
    }

    /** Move the counts of the current segment into the shared hash and reset them. */
    private void flushSegment() throws IOException {
        if (currentSegment < 0) {
            return;
        }
        try {
            BytesRef scratch = new BytesRef();
            for (long ord = segmentSeen.nextSetBit(0); ord != Long.MAX_VALUE; ord = segmentSeen.nextSetBit(ord + 1)) {
                BytesRef term = single != null ? single.lookupOrd((int) ord) : multi.lookupOrd(ord);
                addTerm(term, segmentCounts.get(ord));
                segmentCounts.set(ord, 0);
                segmentSeen.clear(ord);
            }
        } finally {
            single = null;
            multi = null;
            currentSegment = -1;
            currentShard = -1;
            RefCounted refs = currentShardRefs;
            currentShardRefs = null;
            if (refs != null) {
                refs.decRef();
            }
        }
    }

    @Override
    public void finish() {
        if (finished == false) {
            finished = true;
            try {
                flushSegment();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public boolean isFinished() {
        return finished && outputDone;
    }

    @Override
    public boolean canProduceMoreDataWithoutExtraInput() {
        return finished && outputDone == false;
    }

    private static final int OUTPUT_PAGE_SIZE = 16 * 1024;
    /** Next row to emit. Row 0 is the null group when there is one. */
    private long nextRow;

    @Override
    public Page getOutput() {
        if (finished == false || outputDone) {
            return null;
        }
        long groups = hash.size();
        long rows = groups + (nullCount > 0 ? 1 : 0);
        int size = (int) Math.min(OUTPUT_PAGE_SIZE, rows - nextRow);
        if (size <= 0) {
            outputDone = true;
            return null;
        }
        Block keys = null;
        Block counts = null;
        Block seen = null;
        boolean success = false;
        try {
            try (
                BytesRefBlock.Builder k = blockFactory.newBytesRefBlockBuilder(size);
                LongBlock.Builder c = blockFactory.newLongBlockBuilder(size)
            ) {
                BytesRef scratch = new BytesRef();
                for (int i = 0; i < size; i++) {
                    long row = nextRow + i;
                    if (nullCount > 0 && row == 0) {
                        k.appendNull();
                        c.appendLong(nullCount);
                    } else {
                        long id = nullCount > 0 ? row - 1 : row;
                        k.appendBytesRef(hash.get(id, scratch));
                        c.appendLong(totals.get(id));
                    }
                }
                keys = k.build();
                counts = c.build();
            }
            seen = blockFactory.newConstantBooleanBlockWith(true, size);
            nextRow += size;
            if (nextRow >= rows) {
                outputDone = true;
            }
            success = true;
            return new Page(keys, counts, seen);
        } finally {
            if (success == false) {
                Releasables.closeExpectNoException(keys, counts, seen);
            }
        }
    }

    @Override
    public void close() {
        Releasables.closeExpectNoException(hash, totals, segmentCounts, segmentSeen);
        RefCounted refs = currentShardRefs;
        currentShardRefs = null;
        if (refs != null) {
            refs.decRef();
        }
    }

    @Override
    public String toString() {
        return "SegmentOrdinalCountOperator[field=" + field + "]";
    }
}

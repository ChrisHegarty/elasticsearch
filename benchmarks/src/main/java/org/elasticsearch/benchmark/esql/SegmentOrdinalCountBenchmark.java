/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.esql;

import org.apache.lucene.document.FieldType;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
import org.elasticsearch.common.breaker.NoopCircuitBreaker;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.unit.ByteSizeValue;
import org.elasticsearch.common.util.BigArrays;
import org.elasticsearch.compute.aggregation.AggregatorMode;
import org.elasticsearch.compute.aggregation.CountAggregatorFunction;
import org.elasticsearch.compute.aggregation.blockhash.BlockHash;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.DocVector;
import org.elasticsearch.compute.data.ElementType;
import org.elasticsearch.compute.data.IntVector;
import org.elasticsearch.compute.data.LongBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.lucene.AlwaysReferencedIndexedByShardId;
import org.elasticsearch.compute.lucene.IndexedByShardIdFromSingleton;
import org.elasticsearch.compute.lucene.read.ValuesSourceReaderOperator;
import org.elasticsearch.compute.operator.DriverContext;
import org.elasticsearch.compute.operator.HashAggregationOperator;
import org.elasticsearch.compute.operator.Operator;
import org.elasticsearch.compute.operator.SegmentOrdinalCountOperator;
import org.elasticsearch.index.mapper.blockloader.docvalues.BytesRefsFromOrdsBlockLoader;
import org.elasticsearch.core.IOUtils;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.index.mapper.FieldNamesFieldMapper;
import org.elasticsearch.index.mapper.KeywordFieldMapper;
import org.elasticsearch.index.mapper.MappedFieldType;
import org.elasticsearch.index.mapper.MappingLookup;
import org.elasticsearch.index.mapper.blockloader.BlockLoaderFunctionConfig;
import org.elasticsearch.index.mapper.blockloader.Warnings;
import org.elasticsearch.search.lookup.SearchLookup;
import org.elasticsearch.xpack.esql.planner.PlannerSettings;
import org.elasticsearch.xpack.esql.plugin.EsqlPlugin;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * {@code STATS COUNT(*) BY keyword}, per shard, over a single index.
 * <ul>
 *     <li>{@code hash}: what ES|QL does today. {@code ValuesSourceReaderOperator} builds an ordinals block with a
 *         per page dictionary, {@code HashAggregationOperator} hashes the dictionary and counts by group id.</li>
 *     <li>{@code segmentOrdinals}: {@link SegmentOrdinalCountOperator}, counts by segment ordinal and resolves each
 *         term once per segment.</li>
 * </ul>
 * Both start from the same pages of doc ids, the way {@code LuceneSourceOperator} emits them.
 */
@Warmup(iterations = 3, time = 3, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 3, timeUnit = TimeUnit.SECONDS)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Thread)
@Fork(value = 1, jvmArgsAppend = { "-Xmx4g", "-Xms4g" })
public class SegmentOrdinalCountBenchmark {
    static {
        BenchmarkLogging.configure();
    }

    private static final String FIELD = "url";
    private static final BlockFactory blockFactory = BlockFactory.builder(BigArrays.NON_RECYCLING_INSTANCE)
        .breaker(NoopCircuitBreaker.INSTANCE)
        .build();

    @Param({ "4000000" })
    public int docs;

    @Param({ "8" })
    public int segments;

    /** Number of distinct terms. Terms are picked with a skewed distribution: a short head and a long tail. */
    @Param({ "1000", "100000", "2000000" })
    public int distinct;

    /** Only every Nth doc matches, to model a selective query. 1 means match all. */
    @Param({ "1", "100" })
    public int matchEvery;

    /** Rows per page. ES|QL sizes pages at 256kb / estimated row size, a few thousand for a keyword. */
    @Param({ "4096" })
    public int pageSize;

    @Param({ "hash", "segmentOrdinals" })
    public String impl;

    private Directory directory;
    private IndexReader reader;
    private List<Page> pages;
    private long matchedDocs;

    @Setup
    public void setup() throws IOException {
        directory = new ByteBuffersDirectory();
        FieldType type = new FieldType(KeywordFieldMapper.Defaults.FIELD_TYPE);
        type.freeze();
        Random random = new Random(42);
        int perSegment = docs / segments;
        try (IndexWriter iw = new IndexWriter(directory, new IndexWriterConfig().setMergePolicy(NoMergePolicy.INSTANCE))) {
            for (int i = 0; i < docs; i++) {
                int id = (int) (distinct * Math.pow(random.nextDouble(), 3));
                iw.addDocument(List.of(new KeywordFieldMapper.KeywordField(FIELD, new BytesRef("https://www.example.com/catalog/item/" + id), type)));
                if ((i + 1) % perSegment == 0) {
                    iw.commit();
                }
            }
        }
        reader = DirectoryReader.open(directory);
        pages = new ArrayList<>();
        matchedDocs = 0;
        for (LeafReaderContext ctx : reader.leaves()) {
            IntVector.Builder builder = blockFactory.newIntVectorBuilder(pageSize);
            int size = 0;
            for (int doc = 0; doc < ctx.reader().maxDoc(); doc++) {
                if (doc % matchEvery != 0) {
                    continue;
                }
                builder.appendInt(doc);
                matchedDocs++;
                if (++size == pageSize) {
                    pages.add(docPage(builder.build(), ctx.ord));
                    builder = blockFactory.newIntVectorBuilder(pageSize);
                    size = 0;
                }
            }
            if (size > 0) {
                pages.add(docPage(builder.build(), ctx.ord));
            } else {
                builder.close();
            }
        }
        // run() checks that every matching doc was counted, for both implementations.
        run("hash");
        run("segmentOrdinals");
    }

    private Page docPage(IntVector docs, int segment) {
        int count = docs.getPositionCount();
        return new Page(
            new DocVector(
                AlwaysReferencedIndexedByShardId.INSTANCE,
                blockFactory.newConstantIntVector(0, count),
                blockFactory.newConstantIntVector(segment, count),
                docs,
                DocVector.config().singleSegmentNonDecreasing(true)
            ).asBlock()
        );
    }

    @TearDown
    public void tearDown() throws IOException {
        IOUtils.close(reader, directory);
    }

    @Benchmark
    public long benchmark() {
        return run(impl);
    }

    private long run(String impl) {
        DriverContext driverContext = new DriverContext(BigArrays.NON_RECYCLING_INSTANCE, blockFactory, null);
        var shardContext = new IndexedByShardIdFromSingleton<>(new ValuesSourceReaderOperator.ShardContext(reader, (sourcePaths) -> {
            throw new UnsupportedOperationException("can't load _source here");
        }, EsqlPlugin.STORED_FIELDS_SEQUENTIAL_PROPORTION.getDefault(Settings.EMPTY)));
        ValuesSourceReaderOperator loader = null;
        Operator agg;
        switch (impl) {
            case "hash" -> {
                loader = new ValuesSourceReaderOperator(
                    driverContext,
                    ByteSizeValue.ofMb(1).getBytes(),
                    List.of(
                        new ValuesSourceReaderOperator.FieldInfo(
                            FIELD,
                            ElementType.BYTES_REF,
                            false,
                            (ctx, shardIdx) -> ValuesSourceReaderOperator.load(blockLoader())
                        )
                    ),
                    shardContext,
                    true,
                    0,
                    PlannerSettings.SOURCE_RESERVATION_FACTOR.getDefault(Settings.EMPTY),
                    PlannerSettings.DOC_SEQUENCE_BYTES_REF_FIELD_THRESHOLD.getDefault(Settings.EMPTY),
                    () -> 0L
                );
                agg = new HashAggregationOperator.Builder().mode(AggregatorMode.INITIAL)
                    .aggregators(List.of(CountAggregatorFunction.supplier().groupingAggregatorFactory(AggregatorMode.INITIAL, List.of(2))))
                    .groups(List.of(new BlockHash.GroupSpec(1, ElementType.BYTES_REF)))
                    .build()
                    .get(driverContext);
            }
            case "segmentOrdinals" -> agg = new SegmentOrdinalCountOperator.Factory(
                shardContext,
                (dc, shard) -> ValuesSourceReaderOperator.load(new BytesRefsFromOrdsBlockLoader(FIELD, ByteSizeValue.ofMb(1))),
                FIELD,
                0
            ).get(driverContext);
            default -> throw new IllegalArgumentException(impl);
        }
        long groups = 0;
        long counted = 0;
        try {
            for (Page page : pages) {
                Page in = page.shallowCopy();
                if (loader != null) {
                    loader.addInput(in);
                    Page loaded = loader.getOutput();
                    // COUNT(*) is COUNT(constant): add the constant as the last channel.
                    in = loaded.appendBlock(blockFactory.newConstantIntBlockWith(1, loaded.getPositionCount()));
                }
                agg.addInput(in);
                // INITIAL hash aggregation emits partial pages when it holds many keys, drain like a Driver would.
                Page partial;
                while ((partial = agg.getOutput()) != null) {
                    groups += partial.getPositionCount();
                    counted += sum(partial);
                    partial.releaseBlocks();
                }
            }
            agg.finish();
            while (agg.isFinished() == false) {
                Page out = agg.getOutput();
                if (out == null) {
                    continue;
                }
                groups += out.getPositionCount();
                counted += sum(out);
                out.releaseBlocks();
            }
        } finally {
            org.elasticsearch.core.Releasables.close(agg, loader);
        }
        if (counted != matchedDocs) {
            throw new AssertionError("[" + impl + "] counted [" + counted + "] docs but expected [" + matchedDocs + "]");
        }
        return groups;
    }

    private static long sum(Page page) {
        LongBlock count = page.getBlock(1);
        long sum = 0;
        for (int p = 0; p < count.getPositionCount(); p++) {
            sum += count.getLong(count.getFirstValueIndex(p));
        }
        return sum;
    }

    private static org.elasticsearch.index.mapper.BlockLoader blockLoader() {
        FieldType ft = new FieldType(KeywordFieldMapper.Defaults.FIELD_TYPE);
        ft.freeze();
        return new KeywordFieldMapper.KeywordFieldType(FIELD, ft, false).blockLoader(new BenchContext());
    }

    private static class BenchContext implements MappedFieldType.BlockLoaderContext {
        @Override
        public String indexName() {
            return "benchmark";
        }

        @Override
        public IndexSettings indexSettings() {
            throw new UnsupportedOperationException();
        }

        @Override
        public MappedFieldType.FieldExtractPreference fieldExtractPreference() {
            return MappedFieldType.FieldExtractPreference.NONE;
        }

        @Override
        public SearchLookup lookup() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> sourcePaths(String name) {
            return Set.of(name);
        }

        @Override
        public String parentField(String field) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FieldNamesFieldMapper.FieldNamesFieldType fieldNames() {
            return FieldNamesFieldMapper.FieldNamesFieldType.get(true);
        }

        @Override
        public MappingLookup mappingLookup() {
            return null;
        }

        @Override
        public BlockLoaderFunctionConfig blockLoaderFunctionConfig() {
            return null;
        }

        @Override
        public Warnings warnings() {
            return null;
        }

        @Override
        public ByteSizeValue ordinalsByteSize() {
            return DEFAULT_ORDINALS_BYTE_SIZE;
        }

        @Override
        public ByteSizeValue scriptByteSize() {
            return DEFAULT_SCRIPT_BYTE_SIZE;
        }
    }
}

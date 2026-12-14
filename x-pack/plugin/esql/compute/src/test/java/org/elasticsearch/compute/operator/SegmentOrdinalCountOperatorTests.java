/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.compute.operator;

import org.apache.lucene.document.Document;
import org.apache.lucene.document.SortedSetDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.index.RandomIndexWriter;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.BytesRefBlock;
import org.elasticsearch.compute.data.DocVector;
import org.elasticsearch.compute.data.IntVector;
import org.elasticsearch.compute.data.LongBlock;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.lucene.AlwaysReferencedIndexedByShardId;
import org.elasticsearch.compute.lucene.IndexedByShardIdFromSingleton;
import org.elasticsearch.compute.lucene.read.ValuesSourceReaderOperator;
import org.elasticsearch.compute.test.ComputeTestCase;
import org.elasticsearch.core.ByteSizeValue;
import org.elasticsearch.index.mapper.blockloader.docvalues.BytesRefsFromOrdsBlockLoader;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.hamcrest.Matchers.equalTo;

public class SegmentOrdinalCountOperatorTests extends ComputeTestCase {
    private static final String FIELD = "f";

    public void testSingleValued() throws IOException {
        test(false, between(1, 2000), between(1, 50));
    }

    private static final ValuesSourceReaderOperator.BuildLoader BUILD_LOADER = (driverContext, shard) -> ValuesSourceReaderOperator.load(
        new BytesRefsFromOrdsBlockLoader(FIELD, ByteSizeValue.ofMb(1))
    );

    public void testMultiValued() throws IOException {
        test(true, between(1, 2000), between(1, 50));
    }

    public void testHighCardinality() throws IOException {
        test(randomBoolean(), between(1000, 5000), between(500, 5000));
    }

    private void test(boolean multiValued, int numDocs, int distinct) throws IOException {
        BlockFactory blockFactory = blockFactory();
        Map<String, Long> expected = new HashMap<>();
        long expectedNulls = 0;
        try (Directory dir = newDirectory(); RandomIndexWriter writer = new RandomIndexWriter(random(), dir)) {
            for (int i = 0; i < numDocs; i++) {
                Document doc = new Document();
                if (randomInt(9) == 0) {
                    expectedNulls++;
                } else {
                    int values = multiValued ? between(1, 3) : 1;
                    // A sorted set holds each value once per doc.
                    Set<String> unique = new TreeSet<>();
                    for (int v = 0; v < values; v++) {
                        unique.add("value-" + between(0, distinct - 1));
                    }
                    for (String value : unique) {
                        doc.add(new SortedSetDocValuesField(FIELD, new BytesRef(value)));
                        expected.merge(value, 1L, Long::sum);
                    }
                }
                writer.addDocument(doc);
                if (randomInt(300) == 0) {
                    writer.commit();
                }
            }
            writer.commit();
            try (DirectoryReader reader = writer.getReader()) {
                DriverContext driverContext = new DriverContext(blockFactory.bigArrays(), blockFactory, null);
                var shards = new IndexedByShardIdFromSingleton<>(new ValuesSourceReaderOperator.ShardContext(reader, unused -> {
                    throw new UnsupportedOperationException();
                }, 0.2));
                Map<String, Long> actual = new HashMap<>();
                long actualNulls = 0;
                try (Operator op = new SegmentOrdinalCountOperator.Factory(shards, BUILD_LOADER, FIELD, 0).get(driverContext)) {
                    for (LeafReaderContext leaf : reader.leaves()) {
                        int maxDoc = leaf.reader().maxDoc();
                        int start = 0;
                        while (start < maxDoc) {
                            int end = Math.min(maxDoc, start + between(1, 700));
                            IntVector.Builder docs = blockFactory.newIntVectorBuilder(end - start);
                            for (int d = start; d < end; d++) {
                                docs.appendInt(d);
                            }
                            int count = end - start;
                            op.addInput(
                                new Page(
                                    new DocVector(
                                        AlwaysReferencedIndexedByShardId.INSTANCE,
                                        blockFactory.newConstantIntVector(0, count),
                                        blockFactory.newConstantIntVector(leaf.ord, count),
                                        docs.build(),
                                        DocVector.config().singleSegmentNonDecreasing(true)
                                    ).asBlock()
                                )
                            );
                            start = end;
                        }
                    }
                    op.finish();
                    Page out;
                    while ((out = op.getOutput()) != null) {
                        BytesRefBlock keys = out.getBlock(0);
                        LongBlock counts = out.getBlock(1);
                        for (int p = 0; p < out.getPositionCount(); p++) {
                            if (keys.isNull(p)) {
                                actualNulls += counts.getLong(p);
                            } else {
                                assertNull(actual.put(keys.getBytesRef(p, new BytesRef()).utf8ToString(), counts.getLong(p)));
                            }
                        }
                        out.releaseBlocks();
                    }
                    assertTrue(op.isFinished());
                }
                assertThat(actual, equalTo(expected));
                assertThat(actualNulls, equalTo(expectedNulls));
            }
        }
    }
}

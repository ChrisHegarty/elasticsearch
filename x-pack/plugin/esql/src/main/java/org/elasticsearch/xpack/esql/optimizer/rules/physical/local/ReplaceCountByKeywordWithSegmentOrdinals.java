/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.optimizer.rules.physical.local;

import org.elasticsearch.compute.aggregation.AggregatorMode;
import org.elasticsearch.index.IndexMode;
import org.elasticsearch.index.mapper.MappedFieldType;
import org.elasticsearch.xpack.esql.core.expression.Alias;
import org.elasticsearch.xpack.esql.core.expression.FieldAttribute;
import org.elasticsearch.xpack.esql.expression.function.aggregate.Count;
import org.elasticsearch.xpack.esql.optimizer.LocalPhysicalOptimizerContext;
import org.elasticsearch.xpack.esql.optimizer.PhysicalOptimizerRules;
import org.elasticsearch.xpack.esql.plan.physical.AggregateExec;
import org.elasticsearch.xpack.esql.plan.physical.EsQueryExec;
import org.elasticsearch.xpack.esql.plan.physical.PhysicalPlan;
import org.elasticsearch.xpack.esql.plan.physical.SegmentOrdinalCountExec;

import java.util.List;

/**
 * Counts {@code STATS COUNT(*) BY keyword} by the ordinals of each segment's doc values:
 * <pre>
 *  Aggregate[INITIAL] (count(*) by keyword)
 *  └── FieldExtract [keyword]
 *      └── Query
 *  </pre>
 *  becomes
 *  <pre>
 *  SegmentOrdinalCountExec (count(*) by keyword)
 *  └── Query
 *  </pre>
 * The field is not loaded. Reading the value of every document means resolving each ordinal against the terms dictionary, which
 * is compressed, and hashing the value, once per document or at best once per page. Counting ordinals needs neither: a segment
 * is counted in an array indexed by ordinal, and each term that occurs is resolved and hashed once per segment, in ascending
 * order, which is also the order the dictionary is cheapest to read.
 * <p>
 * Runs after {@link PushCountByKeywordToSource}, which answers the few-values case from the terms dictionary without visiting the
 * documents, and applies to the rest: many values, or a query to match. Only for fields that are read from sorted set doc values,
 * see {@link org.elasticsearch.xpack.esql.stats.SearchStats#readsSegmentOrdinals}.
 */
public class ReplaceCountByKeywordWithSegmentOrdinals extends PhysicalOptimizerRules.ParameterizedOptimizerRule<
    AggregateExec,
    LocalPhysicalOptimizerContext> {

    @Override
    protected PhysicalPlan rule(AggregateExec aggregateExec, LocalPhysicalOptimizerContext ctx) {
        if (aggregateExec.getClass() != AggregateExec.class
            || aggregateExec.getMode() != AggregatorMode.INITIAL
            || aggregateExec.groupings().size() != 1
            || aggregateExec.groupings().getFirst() instanceof FieldAttribute == false
            || aggregateExec.child() instanceof EsQueryExec == false
            || isCountAll(aggregateExec) == false) {
            return aggregateExec;
        }
        if (ctx.configuration().pragmas().segmentOrdinalCount() == false
            || ctx.configuration().pragmas().fieldExtractPreference() == MappedFieldType.FieldExtractPreference.STORED) {
            return aggregateExec;
        }
        FieldAttribute field = (FieldAttribute) aggregateExec.groupings().getFirst();
        if (PushCountByKeywordToSource.isPlainKeyword(field) == false
            || isPlainScan((EsQueryExec) aggregateExec.child()) == false
            || ctx.searchStats().readsSegmentOrdinals(field.fieldName()) == false) {
            return aggregateExec;
        }
        return new SegmentOrdinalCountExec(
            aggregateExec.source(),
            aggregateExec.child(),
            aggregateExec.groupings(),
            aggregateExec.aggregates(),
            aggregateExec.getMode(),
            aggregateExec.intermediateAttributes(),
            aggregateExec.estimatedRowSize()
        );
    }

    /** Exactly one {@code COUNT(*)}, plus the grouping itself. */
    private static boolean isCountAll(AggregateExec aggregateExec) {
        return PushCountQueryAndTagsToSource.isPushableGroupedCount(aggregateExec.aggregates(), aggregateExec.groupings())
            && Alias.unwrap(aggregateExec.aggregates().getFirst()) instanceof Count;
    }

    /**
     * Whether the source emits the documents of each segment once, in order: no sort, no limit and no tags. Any query is fine, it
     * only decides which documents are counted.
     */
    private static boolean isPlainScan(EsQueryExec queryExec) {
        if (queryExec.indexMode() != IndexMode.STANDARD
            || queryExec.limit() != null
            || queryExec.sorts() != null && queryExec.sorts().isEmpty() == false) {
            return false;
        }
        List<EsQueryExec.QueryBuilderAndTags> queryBuilderAndTags = queryExec.queryBuilderAndTags();
        return queryBuilderAndTags.size() == 1 && queryBuilderAndTags.getFirst().tags().isEmpty();
    }
}

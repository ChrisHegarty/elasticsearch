/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the Elastic License
 * 2.0; you may not use this file except in compliance with the Elastic License
 * 2.0.
 */

package org.elasticsearch.xpack.esql.plan.physical;

import org.elasticsearch.common.io.stream.StreamOutput;
import org.elasticsearch.compute.aggregation.AggregatorMode;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.core.expression.AttributeSet;
import org.elasticsearch.xpack.esql.core.expression.Expression;
import org.elasticsearch.xpack.esql.core.expression.NamedExpression;
import org.elasticsearch.xpack.esql.core.tree.NodeInfo;
import org.elasticsearch.xpack.esql.core.tree.Source;
import org.elasticsearch.xpack.esql.plan.logical.Aggregate;

import java.io.IOException;
import java.util.List;

/**
 * A partial {@code STATS COUNT(*) BY keyword} straight over an index scan, counted by the ordinals of each segment's doc values.
 * <p>
 *     It is a {@link AggregateExec} that does not reference its grouping field: the field is not loaded, the operator reads the
 *     doc values itself, so no value is materialized per document. See
 *     {@link org.elasticsearch.compute.operator.SegmentOrdinalCountOperator}.
 * </p>
 * <p>
 *     Only ever created by the local physical plan optimizer, from the shards of a data node, so it is not serialized.
 * </p>
 */
public class SegmentOrdinalCountExec extends AggregateExec {
    public SegmentOrdinalCountExec(
        Source source,
        PhysicalPlan child,
        List<? extends Expression> groupings,
        List<? extends NamedExpression> aggregates,
        AggregatorMode mode,
        List<Attribute> intermediateAttributes,
        Integer estimatedRowSize
    ) {
        super(source, child, groupings, aggregates, mode, intermediateAttributes, estimatedRowSize);
        if (mode != AggregatorMode.INITIAL || groupings.size() != 1) {
            throw new IllegalArgumentException("segment ordinal count is a partial aggregation with one grouping");
        }
    }

    /** The field the counts are grouped by. */
    public Attribute groupAttribute() {
        return (Attribute) groupings().getFirst();
    }

    @Override
    protected AttributeSet computeReferences() {
        // The grouping field is read by the operator, it is not an input of it
        return Aggregate.computeReferences(aggregates(), groupings()).subtract(AttributeSet.of(groupAttribute()));
    }

    @Override
    public void writeTo(StreamOutput out) throws IOException {
        throw new UnsupportedOperationException("not serialized");
    }

    @Override
    public String getWriteableName() {
        throw new UnsupportedOperationException("not serialized");
    }

    @Override
    protected NodeInfo<? extends AggregateExec> info() {
        return NodeInfo.create(
            this,
            SegmentOrdinalCountExec::new,
            child(),
            groupings(),
            aggregates(),
            getMode(),
            intermediateAttributes(),
            estimatedRowSize()
        );
    }

    @Override
    public SegmentOrdinalCountExec replaceChild(PhysicalPlan newChild) {
        return new SegmentOrdinalCountExec(
            source(),
            newChild,
            groupings(),
            aggregates(),
            getMode(),
            intermediateAttributes(),
            estimatedRowSize()
        );
    }

    @Override
    public AggregateExec withAggregates(List<? extends NamedExpression> newAggregates) {
        return new SegmentOrdinalCountExec(
            source(),
            child(),
            groupings(),
            newAggregates,
            getMode(),
            intermediateAttributes(),
            estimatedRowSize()
        );
    }

    @Override
    public AggregateExec withMode(AggregatorMode newMode) {
        if (newMode == AggregatorMode.INITIAL) {
            return this;
        }
        // Only a partial aggregation can read ordinals: a plain one loads the field
        return new AggregateExec(source(), child(), groupings(), aggregates(), newMode, intermediateAttributes(), estimatedRowSize());
    }

    @Override
    protected AggregateExec withEstimatedSize(int estimatedRowSize) {
        return new SegmentOrdinalCountExec(
            source(),
            child(),
            groupings(),
            aggregates(),
            getMode(),
            intermediateAttributes(),
            estimatedRowSize
        );
    }
}

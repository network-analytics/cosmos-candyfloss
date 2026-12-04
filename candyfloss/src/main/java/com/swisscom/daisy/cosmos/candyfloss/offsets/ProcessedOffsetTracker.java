package com.swisscom.daisy.cosmos.candyfloss.offsets;

import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;

/**
 * Placed right after the source, it tells {@link StopAtOffsets} which records were completely
 * processed. Downstream processing is synchronous, so a record is done once forward returns.
 */
public class ProcessedOffsetTracker<K, V> implements Processor<K, V, K, V> {
  private final StopAtOffsets stopAtOffsets;
  private ProcessorContext<K, V> context;

  public ProcessedOffsetTracker(StopAtOffsets stopAtOffsets) {
    this.stopAtOffsets = stopAtOffsets;
  }

  @Override
  public void init(ProcessorContext<K, V> context) {
    this.context = context;
  }

  @Override
  public void process(Record<K, V> record) {
    var metadata = context.recordMetadata();
    context.forward(record);
    metadata.ifPresent(
        m -> stopAtOffsets.processed(new TopicPartition(m.topic(), m.partition()), m.offset()));
  }
}

package com.swisscom.daisy.cosmos.candyfloss.offsets;

import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

public class StopAtOffsetConsumer extends KafkaConsumer<byte[], byte[]> {
  private final StopAtOffsets stopAtOffsets;

  public StopAtOffsetConsumer(Map<String, Object> configs, StopAtOffsets stopAtOffsets) {
    super(configs, new ByteArrayDeserializer(), new ByteArrayDeserializer());
    this.stopAtOffsets = stopAtOffsets;
    stopAtOffsets.register(this);
  }

  @Override
  public ConsumerRecords<byte[], byte[]> poll(Duration timeout) {
    return stopAtOffsets.onPoll(this, super.poll(timeout));
  }

  @Override
  public void resume(Collection<TopicPartition> partitions) {
    super.resume(stopAtOffsets.filterResumable(partitions));
  }

  @Override
  public void close() {
    stopAtOffsets.forget(this);
    super.close();
  }

  @Override
  public void close(Duration timeout) {
    stopAtOffsets.forget(this);
    super.close(timeout);
  }
}

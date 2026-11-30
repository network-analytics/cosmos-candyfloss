package com.swisscom.daisy.cosmos.candyfloss.monitors;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerInterceptor;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs, once per partition, the offset from which the main consumer starts consuming it.
 */
public class StartOffsetLogger<K, V> implements ConsumerInterceptor<K, V> {
  private static final Logger logger = LoggerFactory.getLogger(StartOffsetLogger.class);

  // Only touched from the consumer's poll thread
  private final Set<TopicPartition> started = new HashSet<>();

  @Override
  public ConsumerRecords<K, V> onConsume(ConsumerRecords<K, V> records) {
    for (TopicPartition tp : records.partitions()) {
      if (started.add(tp)) {
        logger.info(
            "Start consuming topic: {} partition: {} from offset: {}",
            tp.topic(),
            tp.partition(),
            records.records(tp).get(0).offset());
      }
    }
    return records;
  }

  @Override
  public void onCommit(Map<TopicPartition, OffsetAndMetadata> offsets) {}

  @Override
  public void close() {}

  @Override
  public void configure(Map<String, ?> configs) {}
}

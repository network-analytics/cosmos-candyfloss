package com.swisscom.daisy.cosmos.candyfloss.offsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Uses a real KafkaConsumer, without broker: the positions are set with seek. */
class StopAtOffsetConsumerTest {
  private final TopicPartition tp0 = new TopicPartition("input", 0);
  private final TopicPartition tp1 = new TopicPartition("input", 1);
  private StopAtOffsetConsumer consumer;

  private StopAtOffsetConsumer create(StopAtOffsets stop) {
    consumer =
        new StopAtOffsetConsumer(
            Map.of(
                CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG,
                "localhost:1",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false),
            stop);
    return consumer;
  }

  @AfterEach
  void close() {
    if (consumer != null) {
      consumer.close(Duration.ZERO);
    }
  }

  @Test
  void pausesThePartitionThatReachedTheLimitAndKeepsItPausedOnResume() {
    var stop = new StopAtOffsets(Map.of(tp0, 5L, tp1, 5L));
    var consumer = create(stop);
    consumer.assign(List.of(tp0, tp1));
    consumer.seek(tp0, 5);
    consumer.seek(tp1, 2);

    consumer.poll(Duration.ZERO);

    assertEquals(Set.of(tp0), consumer.paused());

    // As Kafka Streams does after a rebalance or when its buffers are drained
    consumer.resume(List.of(tp0, tp1));

    assertEquals(Set.of(tp0), consumer.paused());
  }

  @Test
  void resumesThePartitionsThatDidNotReachTheLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 5L, tp1, 5L));
    var consumer = create(stop);
    consumer.assign(List.of(tp0, tp1));
    consumer.seek(tp0, 0);
    consumer.seek(tp1, 0);
    consumer.pause(List.of(tp0, tp1));

    consumer.resume(List.of(tp0, tp1));

    assertTrue(consumer.paused().isEmpty());
  }

  @Test
  void completesWhenAllThePartitionsAreAtTheirLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 5L, tp1, 7L));
    var consumer = create(stop);
    consumer.assign(List.of(tp0, tp1));
    consumer.seek(tp0, 5);
    consumer.seek(tp1, 6);

    consumer.poll(Duration.ZERO);
    assertFalse(stop.completion().isDone());

    consumer.seek(tp1, 7);
    consumer.poll(Duration.ZERO);
    assertTrue(stop.completion().isDone());
  }

  @Test
  void forgetsTheConsumerWhenClosed() {
    var stop = new StopAtOffsets(Map.of(tp0, 5L, tp1, 7L));
    var closing = create(stop);
    closing.assign(List.of(tp0));
    closing.seek(tp0, 5);
    var other =
        new StopAtOffsetConsumer(
            Map.of(
                CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG,
                "localhost:1",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false),
            stop);
    other.assign(List.of(tp1));
    other.seek(tp1, 0);
    try {
      closing.poll(Duration.ZERO);
      other.poll(Duration.ZERO);
      closing.poll(Duration.ZERO);
      assertFalse(stop.completion().isDone());

      other.close(Duration.ZERO);
      closing.poll(Duration.ZERO);

      assertTrue(stop.completion().isDone());
    } finally {
      other.close(Duration.ZERO);
    }
  }
}

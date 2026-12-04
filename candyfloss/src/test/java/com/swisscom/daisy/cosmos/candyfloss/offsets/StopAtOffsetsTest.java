package com.swisscom.daisy.cosmos.candyfloss.offsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

class StopAtOffsetsTest {
  private final TopicPartition tp0 = new TopicPartition("input", 0);
  private final TopicPartition tp1 = new TopicPartition("input", 1);

  private MockConsumer<String, String> consumer(long startOffset, TopicPartition... partitions) {
    var consumer = new MockConsumer<String, String>(OffsetResetStrategy.NONE);
    consumer.assign(List.of(partitions));
    for (var tp : partitions) {
      consumer.updateBeginningOffsets(Map.of(tp, 0L));
      consumer.seek(tp, startOffset);
    }
    return consumer;
  }

  private void add(MockConsumer<String, String> consumer, TopicPartition tp, long... offsets) {
    for (long offset : offsets) {
      consumer.addRecord(
          new ConsumerRecord<>(tp.topic(), tp.partition(), offset, "key", "value-" + offset));
    }
  }

  private ConsumerRecords<String, String> poll(
      StopAtOffsets stop, MockConsumer<String, String> consumer) {
    return stop.onPoll(consumer, consumer.poll(Duration.ZERO));
  }

  private List<Long> offsets(ConsumerRecords<String, String> records, TopicPartition tp) {
    return records.records(tp).stream().map(ConsumerRecord::offset).toList();
  }

  @Test
  void parsesStopOffsets() {
    assertEquals(
        Map.of(
            new TopicPartition("daisy.dev.device-json-raw", 1), 120L,
            new TopicPartition("daisy.dev.device-json-raw", 0), 0L,
            new TopicPartition("other", 12), 5L),
        StopAtOffsets.parse(
            "daisy.dev.device-json-raw-1=120, daisy.dev.device-json-raw-0=0,,other-12=5"));
    assertTrue(StopAtOffsets.parse("").isEmpty());
  }

  @Test
  void parsesOffsetsBeyondTheIntRange() {
    var parsed =
        StopAtOffsets.parse(
            "daisy.prod.device-json-raw-0=21428852237,daisy.prod.device-json-raw-47=6868677514");

    assertEquals(21428852237L, parsed.get(new TopicPartition("daisy.prod.device-json-raw", 0)));
    assertEquals(6868677514L, parsed.get(new TopicPartition("daisy.prod.device-json-raw", 47)));
  }

  @Test
  void rejectsInvalidStopOffsets() {
    for (var invalid :
        List.of(
            "input",
            "input-0",
            "input-0=",
            "input-0=abc",
            "input-x=1",
            "input=1",
            "-0=1",
            "input-0=-1",
            "input-0=1,input-0=2")) {
      assertThrows(
          IllegalArgumentException.class, () -> StopAtOffsets.parse(invalid), "for: " + invalid);
    }
  }

  @Test
  void dropsRecordsAtAndAfterTheLimitAndPauses() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1, 2, 3, 4);

    var result = poll(stop, consumer);

    assertEquals(List.of(0L, 1L, 2L), offsets(result, tp0));
    assertEquals(Set.of(tp0), consumer.paused());
  }

  @Test
  void rewindsThePositionToTheFirstDroppedRecord() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1, 2, 3, 4);

    poll(stop, consumer);

    // The position is what Kafka Streams commits, it must be the next offset to continue from
    assertEquals(3L, consumer.position(tp0));
  }

  @Test
  void doesNotRewindBeforeTheFirstDroppedRecordWhenOffsetsHaveGaps() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1, 2, 5, 6);

    var result = poll(stop, consumer);

    assertEquals(List.of(0L, 1L, 2L), offsets(result, tp0));
    assertEquals(5L, consumer.position(tp0));
  }

  @Test
  void doesNotMoveThePositionOfPartitionsBelowTheLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1);

    poll(stop, consumer);

    assertEquals(2L, consumer.position(tp0));
  }

  @Test
  void keepsEverythingBeforeTheLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1);

    var result = poll(stop, consumer);

    assertEquals(List.of(0L, 1L), offsets(result, tp0));
    assertTrue(consumer.paused().isEmpty());
    assertFalse(stop.completion().isDone());
  }

  @Test
  void pausesWhenThePositionReachedTheLimitWithoutAnyRecord() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(3, tp0);

    var result = poll(stop, consumer);

    assertTrue(result.isEmpty());
    assertEquals(Set.of(tp0), consumer.paused());
    // Nothing was delivered, so there is nothing left to process
    assertTrue(stop.completion().isDone());
  }

  @Test
  void pausesWhenThePositionIsPastTheLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(10, tp0);

    poll(stop, consumer);

    assertEquals(Set.of(tp0), consumer.paused());
    assertTrue(stop.completion().isDone());
  }

  @Test
  void limitsArePerPartition() {
    var stop = new StopAtOffsets(Map.of(tp0, 2L, tp1, 10L));
    var consumer = consumer(0, tp0, tp1);
    add(consumer, tp0, 0, 1, 2, 3);
    add(consumer, tp1, 0, 1, 2, 3);

    var result = poll(stop, consumer);

    assertEquals(List.of(0L, 1L), offsets(result, tp0));
    assertEquals(List.of(0L, 1L, 2L, 3L), offsets(result, tp1));
    assertEquals(Set.of(tp0), consumer.paused());
  }

  @Test
  void otherPartitionsKeepConsumingAfterOneReachedItsLimitAndCompletionWaitsForThem() {
    var stop = new StopAtOffsets(Map.of(tp0, 2L, tp1, 6L));
    var consumer = consumer(0, tp0, tp1);
    add(consumer, tp0, 0, 1, 2, 3);
    add(consumer, tp1, 0, 1);
    var first = poll(stop, consumer);
    assertEquals(List.of(0L, 1L), offsets(first, tp0));
    assertEquals(List.of(0L, 1L), offsets(first, tp1));
    stop.processed(tp0, 1);
    stop.processed(tp1, 1);
    assertEquals(Set.of(tp0), consumer.paused());

    add(consumer, tp0, 4, 5);
    add(consumer, tp1, 2, 3, 4, 5);
    var second = poll(stop, consumer);

    assertTrue(offsets(second, tp0).isEmpty());
    assertEquals(List.of(2L, 3L, 4L, 5L), offsets(second, tp1));
    assertEquals(Set.of(tp0, tp1), consumer.paused());
    // tp0 is done, but tp1 still has delivered records that were not processed
    assertFalse(stop.completion().isDone());

    stop.processed(tp1, 5);
    poll(stop, consumer);

    assertTrue(stop.completion().isDone());
  }

  @Test
  void filtersTheResumeOfPartitionsThatReachedTheLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 10L));
    var consumer = consumer(0, tp0, tp1);
    add(consumer, tp0, 0, 1);
    poll(stop, consumer);

    assertEquals(List.of(tp1), stop.filterResumable(List.of(tp0, tp1)));
    assertTrue(stop.filterResumable(List.of(tp0)).isEmpty());
  }

  @Test
  void completesOnlyOnceTheDeliveredRecordsAreProcessed() {
    var stop = new StopAtOffsets(Map.of(tp0, 3L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1, 2, 3);
    poll(stop, consumer);

    assertFalse(stop.completion().isDone());
    stop.processed(tp0, 1);
    assertFalse(stop.completion().isDone());
    stop.processed(tp0, 2);
    // Completion is evaluated on the next poll of the paused consumer
    assertFalse(stop.completion().isDone());
    poll(stop, consumer);
    assertTrue(stop.completion().isDone());
  }

  @Test
  void completesWhenTheLastBeforeTheLimitIsAGap() {
    // e.g. a compacted topic or a transaction marker, offset 4 does not hold a record
    var stop = new StopAtOffsets(Map.of(tp0, 5L));
    var consumer = consumer(0, tp0);
    add(consumer, tp0, 0, 1, 2, 3, 5);
    poll(stop, consumer);
    stop.processed(tp0, 3);

    poll(stop, consumer);

    assertTrue(stop.completion().isDone());
  }

  @Test
  void doesNotCompleteWhileAPartitionHasNotReachedItsLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 2L, tp1, 10L));
    var consumer = consumer(0, tp0, tp1);
    add(consumer, tp0, 0, 1, 2);
    add(consumer, tp1, 0, 1);
    poll(stop, consumer);
    stop.processed(tp0, 1);
    stop.processed(tp1, 1);

    poll(stop, consumer);

    assertFalse(stop.completion().isDone());
  }

  @Test
  void doesNotCompleteWithAPartitionWithoutLimit() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L));
    var consumer = consumer(1, tp0, tp1);

    poll(stop, consumer);

    assertEquals(Set.of(tp0), consumer.paused());
    assertFalse(stop.completion().isDone());
  }

  @Test
  void doesNotCompleteWithoutAssignedPartitions() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L));
    var consumer = new MockConsumer<String, String>(OffsetResetStrategy.NONE);

    poll(stop, consumer);

    assertFalse(stop.completion().isDone());
  }

  @Test
  void waitsForAllTheConsumers() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 1L));
    var consumer0 = consumer(1, tp0);
    var consumer1 = consumer(0, tp1);
    stop.register(consumer0);
    stop.register(consumer1);

    poll(stop, consumer0);
    poll(stop, consumer1);
    assertFalse(stop.completion().isDone());

    add(consumer1, tp1, 0, 1);
    poll(stop, consumer1);
    stop.processed(tp1, 0);
    poll(stop, consumer1);
    // Every consumer has to confirm, after the last change
    assertFalse(stop.completion().isDone());
    poll(stop, consumer0);
    assertTrue(stop.completion().isDone());
  }

  @Test
  void waitsForAConsumerThatDidNotPollYet() {
    // The stream threads of an instance start rebalancing independently
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 1L));
    var consumer0 = consumer(1, tp0);
    var consumer1 = consumer(1, tp1);
    stop.register(consumer0);
    stop.register(consumer1);

    poll(stop, consumer0);
    poll(stop, consumer0);
    assertFalse(stop.completion().isDone());

    poll(stop, consumer1);
    assertFalse(stop.completion().isDone());
    poll(stop, consumer0);
    assertTrue(stop.completion().isDone());
  }

  @Test
  void doesNotCompleteWhenAConsumerGetsANewPartitionAfterTheOthersConfirmed() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 100L));
    var consumer0 = consumer(1, tp0);
    var consumer1 = new MockConsumer<String, String>(OffsetResetStrategy.NONE);
    stop.register(consumer0);
    stop.register(consumer1);
    poll(stop, consumer0);
    poll(stop, consumer1);

    // The rebalance hands tp1 to the second consumer
    consumer1.assign(List.of(tp1));
    consumer1.updateBeginningOffsets(Map.of(tp1, 0L));
    consumer1.seek(tp1, 0);
    poll(stop, consumer1);
    poll(stop, consumer0);

    assertFalse(stop.completion().isDone());
  }

  @Test
  void reEvaluatesAPartitionThatMovedAwayAndCameBack() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 100L));
    var consumer = consumer(1, tp0, tp1);
    poll(stop, consumer);
    assertEquals(List.of(tp1), stop.filterResumable(List.of(tp0, tp1)));

    // tp0 is revoked by a rebalance
    consumer.assign(List.of(tp1));
    poll(stop, consumer);
    assertEquals(List.of(tp0, tp1), stop.filterResumable(List.of(tp0, tp1)));

    // and comes back, with a position before the limit
    consumer.assign(List.of(tp0, tp1));
    consumer.seek(tp0, 0);
    consumer.seek(tp1, 0);
    add(consumer, tp0, 0, 1);
    var result = poll(stop, consumer);

    assertEquals(List.of(0L), offsets(result, tp0));
    assertFalse(stop.completion().isDone());
  }

  @Test
  void forgetsTheAssignmentOfAClosedConsumer() {
    var stop = new StopAtOffsets(Map.of(tp0, 1L, tp1, 100L));
    var consumer0 = consumer(1, tp0);
    var consumer1 = consumer(0, tp1);
    stop.register(consumer0);
    stop.register(consumer1);
    poll(stop, consumer0);
    poll(stop, consumer1);
    assertFalse(stop.completion().isDone());

    stop.forget(consumer1);
    poll(stop, consumer0);

    assertTrue(stop.completion().isDone());
  }

  @Test
  void keepsTheProcessedOffsetsMonotonic() {
    var stop = new StopAtOffsets(Map.of(tp0, 10L));

    stop.processed(tp0, 5);
    stop.processed(tp0, 3);

    assertEquals(5L, stop.lastProcessedOffset(tp0));
  }
}

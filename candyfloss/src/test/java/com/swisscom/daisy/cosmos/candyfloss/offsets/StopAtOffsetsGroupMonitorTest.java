package com.swisscom.daisy.cosmos.candyfloss.offsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

class StopAtOffsetsGroupMonitorTest {
  private final TopicPartition tp0 = new TopicPartition("input", 0);
  private final TopicPartition tp1 = new TopicPartition("input", 1);

  private static class FakeOffsets implements StopAtOffsetsGroupMonitor.GroupOffsets {
    final Map<TopicPartition, Long> committed = new HashMap<>();
    final Map<TopicPartition, Long> earliest = new HashMap<>();
    final AtomicInteger committedCalls = new AtomicInteger();
    volatile int failures;

    @Override
    public Map<TopicPartition, Long> committed() throws Exception {
      committedCalls.incrementAndGet();
      if (failures > 0) {
        failures--;
        throw new java.util.concurrent.TimeoutException("broker not reachable");
      }
      return Map.copyOf(committed);
    }

    @Override
    public Map<TopicPartition, Long> earliest(Collection<TopicPartition> partitions) {
      Map<TopicPartition, Long> result = new HashMap<>();
      partitions.forEach(tp -> result.put(tp, earliest.getOrDefault(tp, 0L)));
      return result;
    }
  }

  private StopAtOffsetsGroupMonitor monitor(FakeOffsets offsets) {
    return new StopAtOffsetsGroupMonitor(
        Map.of(tp0, 10L, tp1, 20L), offsets, Duration.ofMillis(10));
  }

  @Test
  void isNotDoneWhileAPartitionOfTheGroupDidNotCommitItsLimit() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 19L);

    assertFalse(monitor(offsets).check());
  }

  @Test
  void isNotDoneWhenAPartitionNeverCommitted() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);

    assertFalse(monitor(offsets).check());
  }

  @Test
  void isDoneWhenAllThePartitionsCommittedAtLeastTheirLimit() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 25L);

    assertTrue(monitor(offsets).check());
  }

  @Test
  void isDoneWhenRetentionDeletedAllTheRecordsBelowTheLimit() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 5L);
    offsets.earliest.put(tp1, 20L);

    assertTrue(monitor(offsets).check());
  }

  @Test
  void isNotDoneWhenRetentionDeletedOnlyPartOfTheRecordsBelowTheLimit() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 5L);
    offsets.earliest.put(tp1, 19L);

    assertFalse(monitor(offsets).check());
  }

  @Test
  void ignoresThePartitionsWithoutLimit() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 20L);
    offsets.committed.put(new TopicPartition("other", 0), 0L);

    assertTrue(monitor(offsets).check());
  }

  @Test
  void completesOnceTheWholeGroupIsDoneAndNotBefore() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    try (var monitor = monitor(offsets)) {
      monitor.start();

      // The other partition is still being consumed, the monitor keeps checking
      int calls = offsets.committedCalls.get();
      Thread.sleep(100);
      assertTrue(offsets.committedCalls.get() > calls);
      assertFalse(monitor.completion().isDone());

      offsets.committed.put(tp1, 20L);
      monitor.completion().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void keepsCheckingWhenTheBrokerCannotBeRead() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 20L);
    offsets.failures = 3;
    try (var monitor = monitor(offsets)) {
      monitor.start();

      monitor.completion().get(5, TimeUnit.SECONDS);
    }

    assertTrue(offsets.committedCalls.get() >= 4);
  }

  @Test
  void stopsCheckingOnceDone() throws Exception {
    var offsets = new FakeOffsets();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 20L);
    try (var monitor = monitor(offsets)) {
      monitor.start();
      monitor.completion().get(5, TimeUnit.SECONDS);
      Thread.sleep(50);
      int calls = offsets.committedCalls.get();
      Thread.sleep(100);

      assertEquals(calls, offsets.committedCalls.get());
    }
  }

  @Test
  void doesNotCompleteAfterClose() throws Exception {
    var offsets = new FakeOffsets();
    var monitor = monitor(offsets);
    monitor.start();
    monitor.close();
    offsets.committed.put(tp0, 10L);
    offsets.committed.put(tp1, 20L);

    assertThrows(
        java.util.concurrent.TimeoutException.class,
        () -> monitor.completion().get(200, TimeUnit.MILLISECONDS));
  }

  @Test
  void checkPropagatesTheErrorOfTheBroker() {
    var offsets = new FakeOffsets();
    offsets.failures = 1;

    assertThrows(java.util.concurrent.TimeoutException.class, () -> monitor(offsets).check());
  }
}

package com.swisscom.daisy.cosmos.candyfloss.offsets;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class StopAtOffsetsGroupMonitor implements AutoCloseable {
  private static final Logger logger = LoggerFactory.getLogger(StopAtOffsetsGroupMonitor.class);

  public interface GroupOffsets {
    Map<TopicPartition, Long> committed() throws Exception;

    Map<TopicPartition, Long> earliest(Collection<TopicPartition> partitions) throws Exception;
  }

  private final Map<TopicPartition, Long> limits;
  private final GroupOffsets offsets;
  private final Duration interval;
  private final CompletableFuture<Void> completion = new CompletableFuture<>();
  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            var thread = new Thread(runnable, "stop-at-offsets-group-monitor");
            thread.setDaemon(true);
            return thread;
          });

  private volatile Set<TopicPartition> lastLogged = Set.of();

  public StopAtOffsetsGroupMonitor(
      Map<TopicPartition, Long> limits, GroupOffsets offsets, Duration interval) {
    this.limits = Map.copyOf(limits);
    this.offsets = offsets;
    this.interval = interval;
  }

  public CompletableFuture<Void> completion() {
    return completion;
  }

  public void start() {
    executor.scheduleWithFixedDelay(this::run, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  @Override
  public void close() {
    executor.shutdownNow();
  }

  private void run() {
    try {
      if (check()) {
        executor.shutdown();
        completion.complete(null);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      logger.warn("Cannot read the offsets of the consumer group, will retry: {}", e.toString());
    }
  }

  /** Whether all the partitions are done, the ones that are not are logged when they change. */
  boolean check() throws Exception {
    Map<TopicPartition, Long> committed = offsets.committed();
    List<TopicPartition> pending =
        limits.entrySet().stream()
            .filter(limit -> committed.getOrDefault(limit.getKey(), -1L) < limit.getValue())
            .map(Map.Entry::getKey)
            .toList();
    if (!pending.isEmpty()) {
      // Nothing left to read when retention already deleted all the records below the limit
      Map<TopicPartition, Long> earliest = offsets.earliest(pending);
      pending =
          pending.stream().filter(tp -> earliest.getOrDefault(tp, -1L) < limits.get(tp)).toList();
    }
    Set<TopicPartition> remaining = Set.copyOf(pending);
    if (!remaining.isEmpty() && !remaining.equals(lastLogged)) {
      logger.info(
          "Waiting for {} partition(s) of the group to reach their stop offset: {}",
          remaining.size(),
          remaining.stream().map(TopicPartition::toString).sorted().collect(Collectors.toList()));
    }
    lastLogged = remaining;
    return remaining.isEmpty();
  }
}

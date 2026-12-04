package com.swisscom.daisy.cosmos.candyfloss.offsets;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stops consuming a partition once it reaches a configured (exclusive) end offset, and completes
 * {@link #completion()} once every partition assigned to this instance has reached its end offset
 * and all the records delivered before it have been processed.
 *
 * <p>The limits are keyed by topic-partition, not by consumer, so they follow the partitions across
 * rebalances and pods.
 *
 * <p>State is shared between all the stream threads of the instance and thread safe.
 */
public class StopAtOffsets {
  private static final Logger logger = LoggerFactory.getLogger(StopAtOffsets.class);

  private final Map<TopicPartition, Long> limits;

  private final Set<Object> registered = ConcurrentHashMap.newKeySet();

  private final Map<Object, Set<TopicPartition>> assignments = new ConcurrentHashMap<>();

  private final Set<Object> confirmed = ConcurrentHashMap.newKeySet();
  private final Set<TopicPartition> reached = ConcurrentHashMap.newKeySet();
  private final Set<TopicPartition> warned = ConcurrentHashMap.newKeySet();

  private final Map<TopicPartition, Long> lastDelivered = new ConcurrentHashMap<>();
  private final Map<TopicPartition, Long> lastProcessed = new ConcurrentHashMap<>();
  private final CompletableFuture<Void> completion = new CompletableFuture<>();

  public StopAtOffsets(Map<TopicPartition, Long> limits) {
    this.limits = Map.copyOf(limits);
  }

  public static Map<TopicPartition, Long> parse(String spec) {
    Map<TopicPartition, Long> limits = new LinkedHashMap<>();
    for (String entry : spec.split(",")) {
      entry = entry.trim();
      if (entry.isEmpty()) {
        continue;
      }
      int equals = entry.lastIndexOf('=');
      int dash = equals < 0 ? -1 : entry.lastIndexOf('-', equals);
      if (dash <= 0) {
        throw new IllegalArgumentException(
            "Invalid stop offset '" + entry + "', expected topic-partition=offset");
      }
      try {
        var topicPartition =
            new TopicPartition(
                entry.substring(0, dash).trim(),
                Integer.parseInt(entry.substring(dash + 1, equals).trim()));
        long offset = Long.parseLong(entry.substring(equals + 1).trim());
        if (topicPartition.partition() < 0 || offset < 0) {
          throw new IllegalArgumentException("negative partition or offset");
        }
        if (limits.put(topicPartition, offset) != null) {
          throw new IllegalArgumentException("duplicate partition");
        }
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "Invalid stop offset '" + entry + "': " + e.getMessage(), e);
      }
    }
    return limits;
  }

  /** Completes (once) when all the assigned partitions reached their stop offset. */
  public CompletableFuture<Void> completion() {
    return completion;
  }

  /** To be called when a consumer is created, so completion waits for its first poll. */
  public void register(Object consumer) {
    registered.add(consumer);
  }

  public <K, V> ConsumerRecords<K, V> onPoll(
      Consumer<K, V> consumer, ConsumerRecords<K, V> polled) {
    Set<TopicPartition> assigned = Set.copyOf(consumer.assignment());
    registered.add(consumer);
    trackAssignment(consumer, assigned);

    ConsumerRecords<K, V> result = polled;
    Map<TopicPartition, List<ConsumerRecord<K, V>>> kept = new HashMap<>();
    boolean dropped = false;
    for (TopicPartition tp : polled.partitions()) {
      List<ConsumerRecord<K, V>> records = polled.records(tp);
      Long limit = limits.get(tp);
      if (limit == null) {
        kept.put(tp, records);
        continue;
      }
      List<ConsumerRecord<K, V>> within =
          records.stream().filter(record -> record.offset() < limit).toList();
      if (!within.isEmpty()) {
        kept.put(tp, within);
        lastDelivered.merge(tp, within.get(within.size() - 1).offset(), Math::max);
      }
      if (within.size() != records.size()) {
        dropped = true;
        // Kafka Streams commits the consumer position when its buffer is empty, so the position
        // must not stay after the records that were dropped.
        consumer.seek(tp, records.get(within.size()).offset());
        markReached(tp, limit);
      }
    }
    if (dropped) {
      result = new ConsumerRecords<>(kept);
    }

    for (TopicPartition tp : assigned) {
      Long limit = limits.get(tp);
      if (limit != null && !reached.contains(tp) && positionReached(consumer, tp, limit)) {
        markReached(tp, limit);
      }
    }
    Set<TopicPartition> toPause =
        assigned.stream().filter(reached::contains).collect(Collectors.toSet());
    if (!toPause.isEmpty()) {
      consumer.pause(toPause);
    }

    checkCompletion(consumer);
    return result;
  }

  /** Removes the partitions that already reached their stop offset, to be used on resume. */
  public List<TopicPartition> filterResumable(Collection<TopicPartition> partitions) {
    return partitions.stream().filter(tp -> !reached.contains(tp)).toList();
  }

  /** To be called once a record of the partition was completely processed. */
  public void processed(TopicPartition tp, long offset) {
    lastProcessed.merge(tp, offset, Math::max);
  }

  /** To be called when a consumer is closed. */
  public synchronized void forget(Object consumer) {
    registered.remove(consumer);
    confirmed.remove(consumer);
    Set<TopicPartition> previous = assignments.remove(consumer);
    if (previous != null) {
      previous.stream().filter(tp -> !assignedElsewhere(tp)).forEach(this::forgetPartition);
    }
  }

  Long lastProcessedOffset(TopicPartition tp) {
    return lastProcessed.get(tp);
  }

  private synchronized void trackAssignment(Object consumer, Set<TopicPartition> assigned) {
    Set<TopicPartition> previous = assignments.put(consumer, assigned);
    if (!assigned.equals(previous)) {
      confirmed.clear();
    }
    if (previous != null) {
      previous.stream()
          .filter(tp -> !assigned.contains(tp) && !assignedElsewhere(tp))
          .forEach(this::forgetPartition);
    }
    for (TopicPartition tp : assigned) {
      if (!limits.containsKey(tp) && warned.add(tp)) {
        logger.warn("No stop offset configured for {}, it is consumed without limit", tp);
      }
    }
  }

  private boolean assignedElsewhere(TopicPartition tp) {
    return assignments.values().stream().anyMatch(assigned -> assigned.contains(tp));
  }

  // A partition that moved away can come back later and must be evaluated from scratch
  private void forgetPartition(TopicPartition tp) {
    reached.remove(tp);
    warned.remove(tp);
    lastDelivered.remove(tp);
    lastProcessed.remove(tp);
  }

  private <K, V> boolean positionReached(Consumer<K, V> consumer, TopicPartition tp, long limit) {
    try {
      return consumer.position(tp, Duration.ZERO) >= limit;
    } catch (TimeoutException e) {
      // Position not known yet, it is checked again at the next poll
      return false;
    }
  }

  private void markReached(TopicPartition tp, long limit) {
    if (reached.add(tp)) {
      logger.info(
          "Reached stop offset: {} for topic: {} partition: {}", limit, tp.topic(), tp.partition());
    }
  }

  private boolean isDone(TopicPartition tp) {
    if (!reached.contains(tp)) {
      return false;
    }
    Long delivered = lastDelivered.get(tp);
    return delivered == null || lastProcessed.getOrDefault(tp, -1L) >= delivered;
  }

  private synchronized void checkCompletion(Object consumer) {
    if (completion.isDone()) {
      return;
    }
    Set<TopicPartition> all =
        assignments.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
    if (all.isEmpty() || !all.stream().allMatch(this::isDone)) {
      confirmed.clear();
      return;
    }
    confirmed.add(consumer);
    if (confirmed.containsAll(registered)
        && assignments.keySet().containsAll(registered)
        && completion.complete(null)) {
      logger.info("All assigned partitions reached their stop offset: {}", all);
    }
  }
}

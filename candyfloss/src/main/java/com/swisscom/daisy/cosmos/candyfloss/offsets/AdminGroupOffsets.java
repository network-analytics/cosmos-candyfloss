package com.swisscom.daisy.cosmos.candyfloss.offsets;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/** {@link StopAtOffsetsGroupMonitor.GroupOffsets} read through the Kafka admin client. */
public class AdminGroupOffsets implements StopAtOffsetsGroupMonitor.GroupOffsets, AutoCloseable {
  private static final long TIMEOUT_SECONDS = 30;

  private final Admin admin;
  private final String groupId;

  public AdminGroupOffsets(Admin admin, String groupId) {
    this.admin = admin;
    this.groupId = groupId;
  }

  @Override
  public Map<TopicPartition, Long> committed() throws Exception {
    Map<TopicPartition, OffsetAndMetadata> committed =
        admin
            .listConsumerGroupOffsets(groupId)
            .partitionsToOffsetAndMetadata()
            .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    Map<TopicPartition, Long> result = new HashMap<>();
    committed.forEach(
        (tp, offset) -> {
          if (offset != null) {
            result.put(tp, offset.offset());
          }
        });
    return result;
  }

  @Override
  public Map<TopicPartition, Long> earliest(Collection<TopicPartition> partitions)
      throws Exception {
    return admin
        .listOffsets(
            partitions.stream().collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.earliest())))
        .all()
        .get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .entrySet()
        .stream()
        .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().offset()));
  }

  @Override
  public void close() {
    admin.close();
  }
}

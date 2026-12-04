package com.swisscom.daisy.cosmos.candyfloss.monitors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.streams.StreamsConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class StartOffsetLoggerTest {
  private final TopicPartition tp0 = new TopicPartition("input", 0);
  private final TopicPartition tp1 = new TopicPartition("input", 1);
  private final StartOffsetLogger<String, String> interceptor = new StartOffsetLogger<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(StartOffsetLogger.class);
  private ListAppender<ILoggingEvent> appender;

  @BeforeEach
  void setUp() {
    appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(appender);
  }

  private ConsumerRecords<String, String> records(TopicPartition tp, long from, long to) {
    var list = new ArrayList<ConsumerRecord<String, String>>();
    for (long offset = from; offset <= to; offset++) {
      list.add(new ConsumerRecord<>(tp.topic(), tp.partition(), offset, "k", "v"));
    }
    return new ConsumerRecords<>(Map.of(tp, list));
  }

  private List<String> messages() {
    return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  @Test
  void logsFirstOffsetPerPartition() {
    interceptor.onConsume(records(tp0, 100, 102));
    interceptor.onConsume(records(tp1, 7, 8));

    assertEquals(
        List.of(
            "Start consuming topic: input partition: 0 from offset: 100",
            "Start consuming topic: input partition: 1 from offset: 7"),
        messages());
  }

  @Test
  void doesNotLogContiguousBatches() {
    interceptor.onConsume(records(tp0, 100, 102));
    interceptor.onConsume(records(tp0, 103, 110));

    assertEquals(1, messages().size());
  }

  @Test
  void doesNotLogAgainForSamePartitionAfterOffsetJump() {
    interceptor.onConsume(records(tp0, 100, 102));
    interceptor.onConsume(records(tp0, 95, 96));
    interceptor.onConsume(records(tp0, 500, 501));

    assertEquals(1, messages().size());
  }

  @Test
  void isRegisteredOnMainConsumerOnly() {
    var props = new Properties();
    props.put(StreamsConfig.APPLICATION_ID_CONFIG, "test-app");
    props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
    props.put(
        StreamsConfig.mainConsumerPrefix(ConsumerConfig.INTERCEPTOR_CLASSES_CONFIG),
        StartOffsetLogger.class.getName());
    var streamsConfig = new StreamsConfig(props);

    var main = streamsConfig.getMainConsumerConfigs("test-app", "client", 0);
    var restore = streamsConfig.getRestoreConsumerConfigs("client");

    assertTrue(
        main.get(ConsumerConfig.INTERCEPTOR_CLASSES_CONFIG)
            .toString()
            .contains(StartOffsetLogger.class.getName()));
    assertFalse(restore.containsKey(ConsumerConfig.INTERCEPTOR_CLASSES_CONFIG));
  }
}

package com.swisscom.daisy.cosmos.candyfloss.offsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.swisscom.daisy.cosmos.candyfloss.CandyflossKStreamsApplication;
import com.swisscom.daisy.cosmos.candyfloss.config.JsonKStreamApplicationConfig;
import com.swisscom.daisy.cosmos.candyfloss.config.exceptions.InvalidConfigurations;
import com.swisscom.daisy.cosmos.candyfloss.testutils.JsonUtil;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import java.util.Map;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class StopAtOffsetsApplicationTest {
  private static final String CONF = "transformers/application.conf";
  private TopologyTestDriver driver;

  @AfterEach
  void cleanUp() {
    if (driver != null) {
      driver.close();
    }
  }

  private JsonKStreamApplicationConfig config(String stopOffsets) throws Exception {
    Config base = ConfigFactory.load(CONF);
    if (stopOffsets != null) {
      base = ConfigFactory.parseMap(Map.of("kstream.stop.offsets", stopOffsets)).withFallback(base);
    }
    return JsonKStreamApplicationConfig.fromConfig(base);
  }

  @Test
  void stopOffsetsAreDisabledByDefault() throws Exception {
    var conf = config(null);
    var app = new CandyflossKStreamsApplication(conf);

    assertTrue(conf.getStopOffsets().isEmpty());
    assertTrue(app.getStopAtOffsets().isEmpty());
    assertFalse(app.buildTopology().describe().toString().contains("offsetTracker"));
  }

  @Test
  void emptyStopOffsetsAreDisabled() throws Exception {
    assertTrue(new CandyflossKStreamsApplication(config("")).getStopAtOffsets().isEmpty());
  }

  @Test
  void parsesTheStopOffsetsFromTheConfiguration() throws Exception {
    var conf = config("daisy.prod.device-json-raw-0=100,daisy.prod.device-json-raw-1=250");

    assertEquals(
        Map.of(
            new TopicPartition("daisy.prod.device-json-raw", 0), 100L,
            new TopicPartition("daisy.prod.device-json-raw", 1), 250L),
        conf.getStopOffsets());
  }

  @Test
  void rejectsInvalidStopOffsets() {
    var e = assertThrows(InvalidConfigurations.class, () -> config("not-valid"));

    assertTrue(e.getMessage().contains("kstream.stop.offsets"), e.getMessage());
  }

  @Test
  void trackerIsOnlyInTheTopologyWhenStopOffsetsAreConfigured() throws Exception {
    var app = new CandyflossKStreamsApplication(config("daisy.prod.device-json-raw-0=3"));

    assertTrue(app.getStopAtOffsets().isPresent());
    assertTrue(app.buildTopology().describe().toString().contains("offsetTracker"));
  }

  @Test
  void trackerReportsTheProcessedOffsetsAndTheOutputIsUnchanged() throws Exception {
    var conf = config("daisy.prod.device-json-raw-0=3");
    var app = new CandyflossKStreamsApplication(conf);
    var stop = app.getStopAtOffsets().orElseThrow();
    driver = new TopologyTestDriver(app.buildTopology(), conf.getKafkaProperties());
    var inputTopic =
        driver.createInputTopic(
            conf.getInputTopicName(), Serdes.String().serializer(), Serdes.String().serializer());
    var output =
        driver.createOutputTopic(
            "output2", Serdes.String().deserializer(), Serdes.String().deserializer());
    var input =
        JsonUtil.readFromInputStream(
            getClass().getClassLoader().getResourceAsStream("transformers/telemetry-decoded.json"));
    var partition = new TopicPartition(conf.getInputTopicName(), 0);

    inputTopic.pipeInput("key", input);
    assertEquals(0L, stop.lastProcessedOffset(partition));
    assertFalse(output.isEmpty());

    inputTopic.pipeInput("key", "not a json");
    inputTopic.pipeInput("key", input);
    assertEquals(2L, stop.lastProcessedOffset(partition));
    // Records that go to the DLQ count as processed too
    assertEquals(
        1,
        driver
            .createOutputTopic(
                conf.getDlqTopicName(),
                Serdes.String().deserializer(),
                Serdes.String().deserializer())
            .getQueueSize());
  }
}

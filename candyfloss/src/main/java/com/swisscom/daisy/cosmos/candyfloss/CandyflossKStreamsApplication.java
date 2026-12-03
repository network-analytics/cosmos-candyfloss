package com.swisscom.daisy.cosmos.candyfloss;

import com.swisscom.daisy.cosmos.candyfloss.config.JsonKStreamApplicationConfig;
import com.swisscom.daisy.cosmos.candyfloss.config.MetricRegistryConfig;
import com.swisscom.daisy.cosmos.candyfloss.config.exceptions.InvalidConfigurations;
import com.swisscom.daisy.cosmos.candyfloss.messages.ValueErrorMessage;
import com.swisscom.daisy.cosmos.candyfloss.monitors.RestoreLogger;
import com.swisscom.daisy.cosmos.candyfloss.monitors.StateLogger;
import com.swisscom.daisy.cosmos.candyfloss.offsets.AdminGroupOffsets;
import com.swisscom.daisy.cosmos.candyfloss.offsets.ProcessedOffsetTracker;
import com.swisscom.daisy.cosmos.candyfloss.offsets.StopAtOffsetClientSupplier;
import com.swisscom.daisy.cosmos.candyfloss.offsets.StopAtOffsets;
import com.swisscom.daisy.cosmos.candyfloss.offsets.StopAtOffsetsGroupMonitor;
import com.swisscom.daisy.cosmos.candyfloss.processors.*;
import com.swisscom.daisy.cosmos.candyfloss.transformations.Transformer;
import com.swisscom.daisy.cosmos.candyfloss.transformations.match.exceptions.InvalidMatchConfiguration;
import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import io.confluent.kafka.serializers.AbstractKafkaSchemaSerDeConfig;
import io.confluent.kafka.streams.serdes.avro.GenericAvroSerde;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.io.DatumWriter;
import org.apache.avro.io.Encoder;
import org.apache.avro.io.EncoderFactory;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.*;
import org.apache.kafka.streams.state.Stores;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CandyflossKStreamsApplication {
  private static final Logger logger = LoggerFactory.getLogger(CandyflossKStreamsApplication.class);
  private static final Duration GROUP_CHECK_INTERVAL = Duration.ofSeconds(10);
  private final JsonKStreamApplicationConfig config;
  private final Optional<StopAtOffsets> stopAtOffsets;

  public CandyflossKStreamsApplication(JsonKStreamApplicationConfig config) {
    this.config = config;
    this.stopAtOffsets =
        config.getStopOffsets().isEmpty()
            ? Optional.empty()
            : Optional.of(new StopAtOffsets(config.getStopOffsets()));
  }

  public Optional<StopAtOffsets> getStopAtOffsets() {
    return stopAtOffsets;
  }

  public static void main(String[] args)
      throws IOException, InvalidConfigurations, InvalidMatchConfiguration {
    // Setting up the metrics registry
    MetricRegistryConfig prometheusRegistry = new MetricRegistryConfig();
    prometheusRegistry.bindJvm();

    logger.info("Loading configurations");
    Config conf = ConfigFactory.load();
    var appConf = JsonKStreamApplicationConfig.fromConfig(conf);
    var app = new CandyflossKStreamsApplication(appConf);
    var topology = app.buildTopology();
    System.out.println(topology.describe());
    logger.info("Topology configured, now starting it");
    var kafkaStreams =
        app.getStopAtOffsets()
            .map(
                stopAtOffsets ->
                    new KafkaStreams(
                        topology,
                        appConf.getKafkaProperties(),
                        new StopAtOffsetClientSupplier(stopAtOffsets)))
            .orElseGet(() -> new KafkaStreams(topology, appConf.getKafkaProperties()));

    final CountDownLatch latch = new CountDownLatch(1);
    app.getStopAtOffsets()
        .ifPresent(
            stopAtOffsets ->
                stopAtOffsets
                    .completion()
                    .thenRun(
                        () ->
                            logger.info(
                                "All partitions assigned to this instance reached their stop offset,"
                                    + " waiting for the other partitions of the group")));
    // attach shutdown handler to catch control-c
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread("streams-shutdown-hook") {
              @Override
              public void run() {
                logger.info("Received shutdown signal, terminating Candyfloss");
                prometheusRegistry.close();
                kafkaStreams.close();
                latch.countDown();
              }
            });

    try {
      prometheusRegistry.start();

      StateLogger.setListener(kafkaStreams, new StateLogger(kafkaStreams));
      RestoreLogger.setListener(kafkaStreams, new RestoreLogger());

      kafkaStreams.start();
      try (var groupMonitor = startGroupMonitor(app, appConf, kafkaStreams, latch)) {
        latch.await();
      }
      logger.info("Cosmos Candyfloss gracefully shutdown");
    } catch (Throwable e) {
      System.exit(1);
    }
    System.exit(0);
  }

  /**
   * Terminates the instance only if the whole consumer group reached the configured stop offsets.
   */
  private static AutoCloseable startGroupMonitor(
      CandyflossKStreamsApplication app,
      JsonKStreamApplicationConfig appConf,
      KafkaStreams kafkaStreams,
      CountDownLatch latch) {
    if (app.getStopAtOffsets().isEmpty()) {
      return () -> {};
    }
    var properties = appConf.getKafkaProperties();
    var groupOffsets =
        new AdminGroupOffsets(
            Admin.create(
                new StreamsConfig(properties).getAdminConfigs("candyfloss-stop-at-offsets")),
            properties.getProperty(StreamsConfig.APPLICATION_ID_CONFIG));
    var monitor =
        new StopAtOffsetsGroupMonitor(appConf.getStopOffsets(), groupOffsets, GROUP_CHECK_INTERVAL);
    monitor
        .completion()
        .thenRun(
            () -> {
              logger.info(
                  "All partitions of the group reached their stop offset, terminating Candyfloss");
              kafkaStreams.close();
              latch.countDown();
            });
    monitor.start();
    return () -> {
      monitor.close();
      groupOffsets.close();
    };
  }

  private String serializeAvroToJsonString(GenericRecord value) throws IOException {
    assert value.getSchema() != null;
    DatumWriter<GenericRecord> writer = new GenericDatumWriter<>(value.getSchema());
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    Encoder jsonEncoder = EncoderFactory.get().jsonEncoder(value.getSchema(), stream);
    writer.write(value, jsonEncoder);
    jsonEncoder.flush();
    return stream.toString();
  }

  private KStream<String, String> getAvroInput(StreamsBuilder builder) {
    String url =
        config
            .getKafkaProperties()
            .getProperty(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG);
    final Serde<GenericRecord> genericAvroSerde = new GenericAvroSerde();
    genericAvroSerde.configure(
        Collections.singletonMap(AbstractKafkaSchemaSerDeConfig.SCHEMA_REGISTRY_URL_CONFIG, url),
        false);
    var consumed = Consumed.with(Serdes.String(), genericAvroSerde);
    KStream<String, GenericRecord> avroStream =
        config
            .getInputTopicPattern()
            .map(pattern -> builder.stream(pattern, consumed))
            .orElseGet(() -> builder.stream(config.getInputTopicName(), consumed));
    return avroStream.mapValues(
        value -> {
          try {
            return serializeAvroToJsonString(value);
          } catch (Exception ex) {
            logger.error("Error converting AVRO message to JSON: {}", ex.getMessage());
            ex.printStackTrace();
            throw new RuntimeException(ex);
          }
        });
  }

  public Topology buildTopology() {
    Serde<String> stringSerde = Serdes.String();

    StreamsBuilder builder = new StreamsBuilder();

    // Persistent TimestampedStore to hold the counter values for the counter normalization step.
    // We are using timestamped, so we can clean up the old unused keys.
    var storeBuilder =
        Stores.timestampedKeyValueStoreBuilder(
            Stores.inMemoryKeyValueStore(config.getStateStoreName()),
            Serdes.Bytes(),
            Serdes.Bytes());
    builder.addStateStore(storeBuilder);

    KStream<String, String> inputStream;
    if (config.getInputType().equals(JsonKStreamApplicationConfig.InputType.JSON)) {
      var consumed = Consumed.with(stringSerde, stringSerde);
      inputStream =
          config
              .getInputTopicPattern()
              .map(pattern -> builder.stream(pattern, consumed))
              .orElseGet(() -> builder.stream(config.getInputTopicName(), consumed));
    } else {
      inputStream = getAvroInput(builder);
    }
    if (stopAtOffsets.isPresent()) {
      inputStream =
          inputStream.process(
              () -> new ProcessedOffsetTracker<>(stopAtOffsets.get()), Named.as("offsetTracker"));
    }

    var jsonStream =
        inputStream
            .process(FromJsonProcessor::new, Named.as("deserialize"))
            .split(Named.as("deserializeBranchError"))
            .branch(
                (k, v) -> v.isError(),
                Branched.withConsumer(
                    ks ->
                        ks.to(
                            config.getDlqTopicName(),
                            Produced.with(stringSerde, new ValueErrorSerde<>()))))
            .defaultBranch()
            .get("deserializeBranchError0")
            .mapValues(ValueErrorMessage::getValue);

    final Transformer preProcessor;
    if (config.getPreTransform().isEmpty()) {
      preProcessor = null;
    } else {
      preProcessor = new Transformer(config.getPreTransform());
    }

    var preTransformedStream =
        jsonStream
            .process(() -> new PreProcessor(preProcessor), Named.as("preTransformer"))
            .split(Named.as("preTransformerBranchError"))
            .branch(
                (k, v) -> v.isError(),
                Branched.withConsumer(
                    ks ->
                        ks.to(
                            config.getDlqTopicName(),
                            Produced.with(stringSerde, new ValueErrorSerde<>()))))
            .defaultBranch()
            .get("preTransformerBranchError0")
            .mapValues(ValueErrorMessage::getValue)
            // Pre-Transform can produce nulls if it's configured to skip some messages
            // We don't want to propagate those messages down in the pipeline
            .filter((k, v) -> v != null);

    var transformedStream =
        preTransformedStream
            .process(() -> new MessageProcessor(config.getPipeline()), Named.as("transform"))
            .split(Named.as("transformBranchError"))
            .branch(
                (k, v) -> v.isError(),
                Branched.withConsumer(
                    ks ->
                        ks.to(
                            config.getDlqTopicName(),
                            Produced.with(stringSerde, new ValueErrorSerde<>()))))
            .defaultBranch()
            .get("transformBranchError0")
            .mapValues(ValueErrorMessage::getValue);

    var flattenStream =
        transformedStream
            .process(FlattenProcessor::new, Named.as("flatten"))
            .split(Named.as("flattenBranchError"))
            .branch(
                (k, v) -> v.isError(),
                Branched.withConsumer(
                    ks ->
                        ks.to(
                            config.getDlqTopicName(),
                            Produced.with(stringSerde, new ValueErrorSerde<>()))))
            .defaultBranch()
            .get("flattenBranchError0")
            .mapValues(ValueErrorMessage::getValue);

    var counterNormalizedStream =
        flattenStream
            .process(
                () ->
                    new CounterNormalizationProcessor(
                        config.getPipeline(),
                        config.getStateStoreName(),
                        config.getStateStoreCutoffTime(),
                        config.getMaxCounterCacheAge(),
                        config.getIntCounterWrapAroundLimit(),
                        config.getLongCounterWrapAroundLimit(),
                        config.getCounterWrapAroundTimeMs(),
                        Duration.ofMillis(config.getMaxCounterCacheAge()),
                        config.getOldCountersScanFrequency()),
                Named.as("counterNormalization"),
                config.getStateStoreName())
            .split(Named.as("counterNormalizationBranchError"))
            .branch(
                (k, v) -> v.isError(),
                Branched.withConsumer(
                    ks ->
                        ks.to(
                            config.getDlqTopicName(),
                            Produced.with(stringSerde, new ValueErrorSerde<>()))))
            .defaultBranch()
            .get("counterNormalizationBranchError0")
            .mapValues(ValueErrorMessage::getValue);

    var stringStream =
        counterNormalizedStream.process(
            () ->
                new ToJsonProcessor(
                    config.getDlqTopicName(), config.getDiscardTopicName(), config.getPipeline()),
            Named.as("serialize"));
    stringStream.to(
        (key, value, recordContext) -> value.getOutputTopic(),
        Produced.with(stringSerde, new OutputSerde()));
    return builder.build();
  }
}

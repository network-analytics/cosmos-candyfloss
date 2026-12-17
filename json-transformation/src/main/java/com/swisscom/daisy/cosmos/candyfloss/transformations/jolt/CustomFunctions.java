package com.swisscom.daisy.cosmos.candyfloss.transformations.jolt;

import com.bazaarvoice.jolt.common.Optional;
import com.bazaarvoice.jolt.modifier.function.Function;
import com.bazaarvoice.jolt.modifier.function.Objects;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/***
 * Custom functions to be used in Jolt transformations.
 */
public class CustomFunctions {
  public static final JsonFactory factory =
      JsonFactory.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS).build();

  public static final class jsonStringToJson extends Function.SingleFunction<Object> {
    private static final Logger logger = LoggerFactory.getLogger(CustomFunctions.class);

    private static final ObjectMapper objectMapper = new ObjectMapper(factory);

    @Override
    protected Optional<Object> applySingle(Object arg) {
      if (arg == null) {
        return Optional.empty();
      }
      String jsonString = ((String) arg).trim();
      try {
        Object jsonObj = objectMapper.readerFor(Object.class).readValue(jsonString);
        return Optional.of(jsonObj);
      } catch (IOException e) {
        logger.error(
            "Couldn't extract JSON object form a JSON String: '{}' due to error: {}",
            arg,
            e.getMessage());
        throw new RuntimeException(e);
      }
    }
  }

  public static final class getSysProperty extends Function.SingleFunction<String> {
    @Override
    protected Optional<String> applySingle(Object arg) {
      String prop = (String) arg;
      return Optional.of(System.getProperty(prop));
    }
  }

  public static final class multiply extends Function.ListFunction {
    @Override
    protected Optional<Object> applyList(List<Object> argList) {
      if (argList == null || argList.size() != 2) {
        return Optional.empty();
      }
      Optional<? extends Number> numerator = Objects.toNumber(argList.get(0));
      Optional<? extends Number> denominator = Objects.toNumber(argList.get(1));
      if (numerator.isPresent() && denominator.isPresent()) {
        long drLongValue = denominator.get().longValue();
        long nrLongValue = numerator.get().longValue();
        long result = java.lang.Math.multiplyExact(nrLongValue, drLongValue);
        return Optional.of(result);
      }
      return Optional.empty();
    }
  }

  public static final class isoToEpochSecondsMicros extends Function.SingleFunction<Object> {
    @Override
    protected Optional<Object> applySingle(Object arg) {
      if (arg instanceof String) {
        try {
          Instant instant = Instant.parse((String) arg);
          long seconds = instant.getEpochSecond();
          int nanos = instant.getNano();
          // Format as seconds.microseconds (6 decimal places)
          String result = String.format("%d.%06d", seconds, nanos / 1000);
          return Optional.of(result);
        } catch (Exception e) {
          return Optional.empty();
        }
      }
      return Optional.empty();
    }
  }

  /**
   * Decodes a base64 encoded big-endian IEEE 754 binary32 value (e.g. OpenConfig
   * ieeefloat32 "Q2IAAA==") to a Double (226.0). Returns empty (value left untouched) when the
   * input is not a valid 4-byte base64 string or the decoded value is NaN/Infinite.
   */
  public static final class ieeeFloat32ToNumber extends Function.SingleFunction<Object> {
    @Override
    protected Optional<Object> applySingle(Object arg) {
      if (!(arg instanceof String)) {
        return Optional.empty();
      }
      try {
        byte[] bytes = Base64.getDecoder().decode(((String) arg).trim());
        if (bytes.length != Float.BYTES) {
          return Optional.empty();
        }
        float value = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).getFloat();
        if (Float.isNaN(value) || Float.isInfinite(value)) {
          return Optional.empty();
        }
        // Go through the shortest float representation to avoid widening noise (0.1f -> 0.1)
        return Optional.of(Double.parseDouble(Float.toString(value)));
      } catch (IllegalArgumentException e) {
        return Optional.empty();
      }
    }
  }
}

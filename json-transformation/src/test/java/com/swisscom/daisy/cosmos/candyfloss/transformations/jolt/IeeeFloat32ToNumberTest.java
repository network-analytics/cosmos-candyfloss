package com.swisscom.daisy.cosmos.candyfloss.transformations.jolt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.bazaarvoice.jolt.Chainr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IeeeFloat32ToNumberTest {

  private static final String operation =
      "com.swisscom.daisy.cosmos.candyfloss.transformations.jolt.DaisyModifier$Overwritr";

  private Object decode(Object value) {
    var chainr =
        Chainr.fromSpec(
            List.of(
                Map.of("operation", operation, "spec", Map.of("v", "=ieeeFloat32ToNumber(@(1,v))"))));
    Map<String, Object> input = new HashMap<>();
    input.put("v", value);
    return ((Map<?, ?>) chainr.transform(input)).get("v");
  }

  @Test
  void testValidValues() {
    assertEquals(226.0, decode("Q2IAAA=="));
    assertEquals(-226.0, decode("w2IAAA=="));
    assertEquals(0.0, decode("AAAAAA=="));
    assertEquals(0.1, decode("PczMzQ=="));
    assertEquals(3.14, decode("QEj1ww=="));
  }

  @Test
  void testSurroundingWhitespaceIsTrimmed() {
    assertEquals(226.0, decode("  Q2IAAA==\n"));
  }

  @Test
  void testNestedValueInArray() {
    var chainr =
        Chainr.fromSpec(
            List.of(
                Map.of(
                    "operation",
                    operation,
                    "spec",
                    Map.of("samples", Map.of("*", "=ieeeFloat32ToNumber(@(0))")))));
    Map<String, Object> input = new HashMap<>();
    input.put("samples", new ArrayList<>(List.of("Q2IAAA==", "w2IAAA==")));
    var result = (Map<?, ?>) chainr.transform(input);
    assertEquals(List.of(226.0, -226.0), result.get("samples"));
  }

  @Test
  void testInvalidValuesAreLeftUntouched() {
    assertEquals("not base64!", decode("not base64!"));
    assertEquals("Q2I=", decode("Q2I="));
    assertEquals("f4AAAA==", decode("f4AAAA=="));
    assertEquals("f8AAAA==", decode("f8AAAA=="));
    assertEquals(5, decode(5));
    assertEquals("", decode(""));
  }
}

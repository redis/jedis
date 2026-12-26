package redis.clients.jedis.resps;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.util.JedisByteHashMap;

public class StreamEntrySerializationTest {

  private final StreamEntryID id = new StreamEntryID(123, 4);

  @Test
  public void claimedEntry() throws Exception {
    StreamEntry entry = new StreamEntry(id, Collections.singletonMap("field", "value"), 500L, 2L);
    StreamEntry copy = (StreamEntry) roundTrip(entry);

    assertEquals(id, copy.getID());
    assertEquals(entry.getFields(), copy.getFields());
    assertEquals(500L, copy.getMillisElapsedFromDelivery());
    assertEquals(2L, copy.getDeliveredCount());
    assertTrue(copy.isClaimed());
  }

  @Test
  public void claimedBinaryEntry() throws Exception {
    JedisByteHashMap fields = new JedisByteHashMap();
    fields.put(new byte[] { 0 }, new byte[] { -1 });
    StreamEntryBinary copy = (StreamEntryBinary) roundTrip(
      new StreamEntryBinary(id, fields, 100L, 3L));

    assertEquals(id, copy.getID());
    assertArrayEquals(new byte[] { -1 }, copy.getFields().get(new byte[] { 0 }));
    assertEquals(100L, copy.getMillisElapsedFromDelivery());
    assertEquals(3L, copy.getDeliveredCount());
    assertTrue(copy.isClaimed());
  }

  @Test
  public void zeroDeliveriesAreDistinctFromMissingClaimData() throws Exception {
    StreamEntry fresh = (StreamEntry) roundTrip(new StreamEntry(id, null, 0L, 0L));
    assertEquals(0L, fresh.getMillisElapsedFromDelivery());
    assertEquals(0L, fresh.getDeliveredCount());
    assertFalse(fresh.isClaimed());

    StreamEntry plain = (StreamEntry) roundTrip(new StreamEntry(id, null));
    assertNull(plain.getMillisElapsedFromDelivery());
    assertNull(plain.getDeliveredCount());
    assertFalse(plain.isClaimed());
  }

  private static Object roundTrip(Object entry) throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(entry);
    }
    try (ObjectInputStream in = new ObjectInputStream(
        new ByteArrayInputStream(bytes.toByteArray()))) {
      return in.readObject();
    }
  }
}

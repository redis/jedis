package redis.clients.jedis.resps;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

public class AccessControlLogEntryTest {

  private static Map<String, Object> entry(String clientInfo) {
    Map<String, Object> map = new HashMap<>();
    map.put(AccessControlLogEntry.COUNT, 1L);
    map.put(AccessControlLogEntry.REASON, "auth");
    map.put(AccessControlLogEntry.CONTEXT, "toplevel");
    map.put(AccessControlLogEntry.OBJECT, "AUTH");
    map.put(AccessControlLogEntry.USERNAME, "someuser");
    map.put(AccessControlLogEntry.AGE_SECONDS, 0.5);
    map.put(AccessControlLogEntry.CLIENT_INFO, clientInfo);
    return map;
  }

  @Test
  public void clientInfoParsesEmptyValues() {
    AccessControlLogEntry entry = new AccessControlLogEntry(
        entry("id=3 addr=127.0.0.1:53662 name= flags=N cmd=auth"));

    Map<String, String> clientInfo = entry.getClientInfo();
    assertEquals("3", clientInfo.get("id"));
    assertEquals("127.0.0.1:53662", clientInfo.get("addr"));
    assertEquals("", clientInfo.get("name"));
    assertEquals("N", clientInfo.get("flags"));
    assertEquals("auth", clientInfo.get("cmd"));
  }

  @Test
  public void clientInfoKeepsValuesContainingEqualsSign() {
    // CLIENT SETNAME, CLIENT SETINFO and ACL usernames accept '=' in their values
    AccessControlLogEntry entry = new AccessControlLogEntry(
        entry("id=3 name=app=1 lib-name=jedis(a=b) user=x=y cmd=auth"));

    Map<String, String> clientInfo = entry.getClientInfo();
    assertEquals("app=1", clientInfo.get("name"));
    assertEquals("jedis(a=b)", clientInfo.get("lib-name"));
    assertEquals("x=y", clientInfo.get("user"));
    assertEquals("auth", clientInfo.get("cmd"));
  }
}

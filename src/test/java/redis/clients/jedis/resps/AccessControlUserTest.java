package redis.clients.jedis.resps;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.Protocol;
import redis.clients.jedis.util.RedisInputStream;
import redis.clients.jedis.util.SafeEncoder;

public class AccessControlUserTest {

  // ACL GETUSER replies for: ACL SETUSER selector-user on nopass ~k* +get (~x* &ch* +set)
  private static final String RESP2_REPLY = "*12\r\n"
      + "$5\r\nflags\r\n*3\r\n$2\r\non\r\n$6\r\nnopass\r\n$16\r\nsanitize-payload\r\n"
      + "$9\r\npasswords\r\n*0\r\n" + "$8\r\ncommands\r\n$10\r\n-@all +get\r\n"
      + "$4\r\nkeys\r\n$3\r\n~k*\r\n" + "$8\r\nchannels\r\n$0\r\n\r\n" + "$9\r\nselectors\r\n*1\r\n"
      + "*6\r\n$8\r\ncommands\r\n$10\r\n-@all +set\r\n$4\r\nkeys\r\n$3\r\n~x*\r\n"
      + "$8\r\nchannels\r\n$4\r\n&ch*\r\n";

  private static final String RESP3_REPLY = "%6\r\n"
      + "$5\r\nflags\r\n~3\r\n$2\r\non\r\n$6\r\nnopass\r\n$16\r\nsanitize-payload\r\n"
      + "$9\r\npasswords\r\n*0\r\n" + "$8\r\ncommands\r\n$10\r\n-@all +get\r\n"
      + "$4\r\nkeys\r\n$3\r\n~k*\r\n" + "$8\r\nchannels\r\n$0\r\n\r\n" + "$9\r\nselectors\r\n*1\r\n"
      + "%3\r\n$8\r\ncommands\r\n$10\r\n-@all +set\r\n$4\r\nkeys\r\n$3\r\n~x*\r\n"
      + "$8\r\nchannels\r\n$4\r\n&ch*\r\n";

  // ACL GETUSER replies for:
  // ACL SETUSER selector-user on nopass ~k* +get (~x* +set) (&ch* +publish) (+ping)
  // Redis sends every field of a selector and leaves the rules it does not have empty.
  private static final String RESP2_MULTI_SELECTOR_REPLY = "*12\r\n"
      + "$5\r\nflags\r\n*3\r\n$2\r\non\r\n$6\r\nnopass\r\n$16\r\nsanitize-payload\r\n"
      + "$9\r\npasswords\r\n*0\r\n" + "$8\r\ncommands\r\n$10\r\n-@all +get\r\n"
      + "$4\r\nkeys\r\n$3\r\n~k*\r\n" + "$8\r\nchannels\r\n$0\r\n\r\n" + "$9\r\nselectors\r\n*3\r\n"
      + "*6\r\n$8\r\ncommands\r\n$10\r\n-@all +set\r\n$4\r\nkeys\r\n$3\r\n~x*\r\n"
      + "$8\r\nchannels\r\n$0\r\n\r\n"
      + "*6\r\n$8\r\ncommands\r\n$14\r\n-@all +publish\r\n$4\r\nkeys\r\n$0\r\n\r\n"
      + "$8\r\nchannels\r\n$4\r\n&ch*\r\n"
      + "*6\r\n$8\r\ncommands\r\n$11\r\n-@all +ping\r\n$4\r\nkeys\r\n$0\r\n\r\n"
      + "$8\r\nchannels\r\n$0\r\n\r\n";

  private static final String RESP3_MULTI_SELECTOR_REPLY = "%6\r\n"
      + "$5\r\nflags\r\n~3\r\n$2\r\non\r\n$6\r\nnopass\r\n$16\r\nsanitize-payload\r\n"
      + "$9\r\npasswords\r\n*0\r\n" + "$8\r\ncommands\r\n$10\r\n-@all +get\r\n"
      + "$4\r\nkeys\r\n$3\r\n~k*\r\n" + "$8\r\nchannels\r\n$0\r\n\r\n" + "$9\r\nselectors\r\n*3\r\n"
      + "%3\r\n$8\r\ncommands\r\n$10\r\n-@all +set\r\n$4\r\nkeys\r\n$3\r\n~x*\r\n"
      + "$8\r\nchannels\r\n$0\r\n\r\n"
      + "%3\r\n$8\r\ncommands\r\n$14\r\n-@all +publish\r\n$4\r\nkeys\r\n$0\r\n\r\n"
      + "$8\r\nchannels\r\n$4\r\n&ch*\r\n"
      + "%3\r\n$8\r\ncommands\r\n$11\r\n-@all +ping\r\n$4\r\nkeys\r\n$0\r\n\r\n"
      + "$8\r\nchannels\r\n$0\r\n\r\n";

  private static AccessControlUser parse(String reply) {
    Object data = Protocol
        .read(new RedisInputStream(new ByteArrayInputStream(SafeEncoder.encode(reply))));
    return BuilderFactory.ACCESS_CONTROL_USER.build(data);
  }

  @Test
  public void selectorsFromResp2Reply() {
    assertSelector(parse(RESP2_REPLY).getSelectorsList());
  }

  @Test
  public void selectorsFromResp3Reply() {
    assertSelector(parse(RESP3_REPLY).getSelectorsList());
  }

  @Test
  public void selectorsWithEmptyRulesFromResp2Reply() {
    assertSelectorsWithEmptyRules(parse(RESP2_MULTI_SELECTOR_REPLY).getSelectorsList());
  }

  @Test
  public void selectorsWithEmptyRulesFromResp3Reply() {
    assertSelectorsWithEmptyRules(parse(RESP3_MULTI_SELECTOR_REPLY).getSelectorsList());
  }

  private static void assertSelector(List<Map<String, String>> selectors) {
    assertEquals(1, selectors.size());
    assertSelector(selectors.get(0), "-@all +set", "~x*", "&ch*");
  }

  private static void assertSelectorsWithEmptyRules(List<Map<String, String>> selectors) {
    assertEquals(3, selectors.size());
    assertSelector(selectors.get(0), "-@all +set", "~x*", "");
    assertSelector(selectors.get(1), "-@all +publish", "", "&ch*");
    assertSelector(selectors.get(2), "-@all +ping", "", "");
  }

  private static void assertSelector(Map<String, String> selector, String commands, String keys,
      String channels) {
    assertEquals(3, selector.size());
    assertEquals(commands, selector.get("commands"));
    assertEquals(keys, selector.get("keys"));
    assertEquals(channels, selector.get("channels"));
  }
}

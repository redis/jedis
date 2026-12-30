package redis.clients.jedis.resps;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

import redis.clients.jedis.util.KeyValue;

// TODO: remove
public class AccessControlUser {

  private final Map<String, Object> userInfo;
  private final List<String> flags;
  private final List<String> passwords;
  private final String commands;
  private final List<String> keysList;
  private final String keys;
  private final List<String> channelsList;
  private final String channels;
  private final List<String> selectors;
  private final List<Map<String, String>> selectorsList;

  public AccessControlUser(Map<String, Object> map) {
    this.userInfo = map;

    this.flags = (List<String>) map.get("flags");

    this.passwords = (List<String>) map.get("passwords");

    this.commands = (String) map.get("commands");

    Object localKeys = map.get("keys");
    if (localKeys == null) {
      this.keys = null;
      this.keysList = null;
    } else if (localKeys instanceof List) {
      this.keysList = (List<String>) localKeys;
      this.keys = joinStrings(this.keysList);
    } else {
      this.keys = (String) localKeys;
      this.keysList = Arrays.asList(this.keys.split(" "));
    }

    Object localChannels = map.get("channels");
    if (localChannels == null) {
      this.channels = null;
      this.channelsList = null;
    } else if (localChannels instanceof List) {
      this.channelsList = (List<String>) localChannels;
      this.channels = joinStrings(this.channelsList);
    } else {
      this.channels = (String) localChannels;
      this.channelsList = Arrays.asList(this.channels.split(" "));
    }

    this.selectors = (List<String>) map.get("selectors");
    this.selectorsList = toSelectors(map.get("selectors"));
  }

  // a selector is a flat field/value list with RESP2 and a list of KeyValue pairs with RESP3
  private static List<Map<String, String>> toSelectors(Object reply) {
    if (reply == null) {
      return null;
    }
    List<Map<String, String>> list = new ArrayList<>();
    for (Object selector : (List<Object>) reply) {
      Map<String, String> fields = new LinkedHashMap<>();
      Iterator<Object> iterator = ((List<Object>) selector).iterator();
      while (iterator.hasNext()) {
        Object next = iterator.next();
        if (next instanceof KeyValue) {
          KeyValue<String, String> kv = (KeyValue<String, String>) next;
          fields.put(kv.getKey(), kv.getValue());
        } else {
          fields.put((String) next, (String) iterator.next());
        }
      }
      list.add(fields);
    }
    return list;
  }

  private static String joinStrings(List<String> list) {
    StringJoiner joiner = new StringJoiner(" ");
    list.forEach(s -> joiner.add(s));
    return joiner.toString();
  }

  public List<String> getFlags() {
    return flags;
  }

  /**
   * @deprecated Use {@link AccessControlUser#getPasswords()}.
   */
  @Deprecated
  public List<String> getPassword() {
    return passwords;
  }

  public List<String> getPasswords() {
    return passwords;
  }

  public String getCommands() {
    return commands;
  }

  /**
   * @return Generic map containing all key-value pairs returned by the server
   */
  public Map<String, Object> getUserInfo() {
    return userInfo;
  }

  public String getKeys() {
    return keys;
  }

  public List<String> getKeysList() {
    return keysList;
  }

  public List<String> getChannelsList() {
    return channelsList;
  }

  public String getChannels() {
    return channels;
  }

  /**
   * @deprecated Since 8.2. The elements are the raw selector replies, not strings; use
   *             {@link #getSelectorsList()} instead.
   */
  @Deprecated
  public List<String> getSelectors() {
    return selectors;
  }

  /**
   * @return the user's selectors, one map per selector with its {@code commands}, {@code keys} and
   *         {@code channels} rules
   * @since 8.2
   */
  public List<Map<String, String>> getSelectorsList() {
    return selectorsList;
  }

  @Override
  public String toString() {
    return "AccessControlUser{" + "flags=" + flags + ", passwords=" + passwords
        + ", commands='" + commands + "', keys='" + keys + "', channels='" + channels
        + "', selectors=" + selectors + "}";
  }
}

package redis.clients.jedis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import redis.clients.jedis.args.Rawable;

/**
 * Reads a command-metadata file with the {@code CommandMetadata.json} layout (produced by
 * {@code CommandMetadataUtil}) into the normalized {@link CommandMetadata} shape. The commands are
 * mapped against their names; the subcommands of a container command are nested in its record, as
 * they are in the file. Names are converted to upper case whatever their spelling in the file.
 */
final class MetadataReader {

  private MetadataReader() {
  }

  /**
   * Fails fast on a missing or malformed file: an explicitly configured metadata source must not be
   * silently ignored.
   */
  static Map<Rawable, CommandMetadata> read(Path path) {
    try {
      String json = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
      JSONObject commands = new JSONObject(json).getJSONObject("commands");
      Map<Rawable, CommandMetadata> tree = new HashMap<>(Math.max(16, commands.length() * 2));
      for (String key : commands.keySet()) {
        CommandMetadata metadata = parse(key, commands.getJSONObject(key));
        tree.put(metadata.getName(), metadata);
      }
      return tree;
    } catch (IOException | JSONException e) {
      throw new IllegalStateException("Failed to read command metadata from " + path, e);
    }
  }

  /** Parses one command entry together with the subcommands nested under it. */
  private static CommandMetadata parse(String key, JSONObject command) {
    // upper-cased, then converted
    Rawable name = CommandName.of(key);
    CommandMetadata metadata = new CommandMetadata(name, toSet(command, "flags"),
        toSet(command, "tips"), command.getLong("firstKey"), command.getLong("lastKey"),
        command.getLong("step"), hasKeyNameSpec(command.optJSONArray("keySpecs")));
    JSONObject subcommands = command.optJSONObject("subcommands");
    if (subcommands != null) {
      for (String subKey : subcommands.keySet()) {
        metadata.addSubcommand(parse(subKey, subcommands.getJSONObject(subKey)));
      }
    }
    return metadata;
  }

  private static Set<String> toSet(JSONObject command, String key) {
    JSONArray values = command.optJSONArray(key);
    if (values == null || values.length() == 0) {
      return Collections.emptySet();
    }
    Set<String> set = new HashSet<>(Math.max(4, values.length() * 2));
    for (int i = 0; i < values.length(); i++) {
      set.add(values.getString(i).toLowerCase(Locale.ENGLISH));
    }
    return set;
  }

  /** Same rule as the generator: a key spec without the {@code not_key} flag names a key. */
  private static boolean hasKeyNameSpec(JSONArray keySpecs) {
    if (keySpecs == null) {
      return false;
    }
    for (int i = 0; i < keySpecs.length(); i++) {
      JSONObject spec = keySpecs.optJSONObject(i);
      if (spec == null) {
        continue;
      }
      JSONArray flags = spec.optJSONArray("flags");
      boolean notKey = false;
      for (int j = 0; flags != null && j < flags.length(); j++) {
        if ("not_key".equals(flags.optString(j))) {
          notKey = true;
          break;
        }
      }
      if (!notKey) {
        return true;
      }
    }
    return false;
  }
}

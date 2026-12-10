package redis.clients.jedis.codegen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import redis.clients.jedis.CommandMetadata;
import redis.clients.jedis.CommandMetadataHelper;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.Module;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.args.Rawable;
import redis.clients.jedis.commands.ProtocolCommand;
import redis.clients.jedis.commands.ProtocolCommands;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.util.SafeEncoder;

/**
 * Maintenance tool (not a test) that regenerates the shared command metadata from live Redis
 * {@code COMMAND INFO} output. It needs a reachable server and fails without one.
 * <p>
 * It performs three steps:
 * <ol>
 * <li>Fetches {@code COMMAND INFO} for every command and applies the {@link #MANUAL_OVERRIDES} to
 * it, so everything written afterwards carries them.</li>
 * <li>Writes the normalized metadata to {@code CommandMetadata.json} in the repository root, the
 * subcommands of a container command nested under it. The file carries metadata only; cacheability
 * is not part of it.</li>
 * <li>Reads that file back and generates {@code BuiltInMetadata.java} from it, written as a whole:
 * one entry per command, with the subcommands of a container command attached to its entry. The
 * class is built from the file, never from the server reply, so the two cannot differ.</li>
 * </ol>
 * Consumers such as cacheability resolution and the command-flags registry build on the generated
 * metadata; apart from the manual overrides, this tool carries no consumer logic itself. Mismatches
 * between the Jedis command set and the server metadata are reported as warnings:
 * {@link ProtocolCommand} constants without server metadata, and server commands without a constant
 * in Jedis.
 * <p>
 * Usage (run from the repository root, paths are resolved relative to the working directory):
 *
 * <pre>
 * mvn -q test-compile exec:java -Dexec.classpathScope=test \
 *     -Dexec.mainClass=redis.clients.jedis.codegen.CommandMetadataUtil \
 *     -Dexec.args="-remote:localhost:6379 -user:default -auth:secret"
 * </pre>
 *
 * All arguments are optional: {@code -remote:host:port} defaults to {@code localhost:6379}, and
 * {@code -auth:password} / {@code -user:username} authenticate the connection when given.
 */
public class CommandMetadataUtil {

  private static final Path COMMAND_INFO_JSON = Paths.get("CommandMetadata.json");
  private static final String BUILT_IN_METADATA_CLASS = "BuiltInMetadata";
  private static final Path BUILT_IN_METADATA_JAVA = Paths.get("src", "main", "java", "redis",
    "clients", "jedis", BUILT_IN_METADATA_CLASS + ".java");

  /** Entries per generated init method, keeping each method well under the JVM bytecode limit. */
  private static final int CHUNK_SIZE = 250;

  private static final Set<String> NESTED_SPEC_KEYS = new HashSet<>(
      Arrays.asList("begin_search", "find_keys", "spec"));

  /**
   * Manual overrides, applied to the server metadata before it is written out, so the JSON file and
   * the generated class both carry them. An override removes tips the server reports but the
   * library cannot honor yet: it encodes a library limitation, not a metadata truth. Corrections of
   * metadata the server gets wrong belong in {@code MetadataResolver} instead, where they also
   * reach metadata this tool did not write.
   * <p>
   * Key: the command name, or the container command and its subcommand separated by a space. Value:
   * the tips to remove. Remove an entry once the limitation behind it is gone.
   */
  private static final Map<String, String[]> MANUAL_OVERRIDES = new LinkedHashMap<>();
  static {
    // INFO: the request policy changes from ALL_SHARDS to DEFAULT.
    // Reason: the SPECIAL response policy is not supported by the library yet, which returns a
    // single reply for it. INFO has to run on a single node, not on all shards.
    MANUAL_OVERRIDES.put("INFO", new String[] { "request_policy:all_shards" });
    // FUNCTION STATS: the same change, for the same reason
    MANUAL_OVERRIDES.put("FUNCTION STATS", new String[] { "request_policy:all_shards" });
  }

  /** Normalized command metadata; a subcommand is named by the subcommand alone. */
  private static final class CommandMeta {
    String name;
    TreeSet<String> flags;
    TreeSet<String> tips;
    long firstKey;
    long lastKey;
    long step;
    List<Object> keySpecs;
    boolean hasKeyNameSpec;
    final List<CommandMeta> subcommands = new ArrayList<>(0);
  }

  public static void main(String[] args) throws IOException {
    Arguments arguments = parseArguments(args);
    requireDirectory(BUILT_IN_METADATA_JAVA.getParent());
    String generatedAt = ZonedDateTime.now()
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z"));

    String source;
    try (Jedis jedis = new Jedis(arguments.target, arguments.clientConfig())) {
      System.out.println("Step 1: Fetching COMMAND INFO from " + arguments.target + "...");
      TreeMap<String, CommandMeta> received = fetchCommandMetadata(jedis);
      ServerIdentity server = serverIdentity(jedis);
      source = "COMMAND INFO from Redis " + server.version + " (" + server.mode + "; modules: "
          + String.join(", ", server.modules) + ")";
      System.out.println("✓ Retrieved " + received.size() + " commands: " + source);
      applyManualOverrides(received);

      System.out.println("Step 2: Writing " + COMMAND_INFO_JSON + "...");
      writeCommandMetadataJson(received, server, generatedAt);
    } catch (JedisConnectionException jce) {
      // no other source: the checked-in file is this tool's output, not its input
      System.err.println("✗ Cannot connect to " + arguments.target + " (" + jce.getMessage()
          + "); nothing was written. This tool needs a live server.");
      System.exit(1);
      return;
    }

    System.out.println(
      "Step 3: Generating " + BUILT_IN_METADATA_JAVA + " from " + COMMAND_INFO_JSON + "...");
    writeBuiltInMetadata(readFromCommandMetadataJson(), source + ". Generated at " + generatedAt);
  }

  /** Parsed command-line arguments. */
  private static final class Arguments {
    HostAndPort target = new HostAndPort("localhost", 6379);
    String user;
    String password;

    JedisClientConfig clientConfig() {
      DefaultJedisClientConfig.Builder builder = DefaultJedisClientConfig.builder();
      if (password != null) {
        builder.password(password);
      }
      if (user != null) {
        builder.user(user);
      }
      return builder.build();
    }
  }

  private static Arguments parseArguments(String[] args) {

    Arguments arguments = new Arguments();
    for (String arg : args) {
      // credentials must not reach the console or CI logs: only their option name is printed
      boolean secret = arg.startsWith("-auth:") || arg.startsWith("-user:");
      System.out.println("Parsing argument: " + (secret ? optionName(arg) : arg));
      if (arg.startsWith("-remote:")) {
        String rest = arg.substring("-remote:".length());
        int sep = rest.lastIndexOf(':');
        if (sep <= 0 || sep == rest.length() - 1) {
          usage(arg);
        }
        try {
          arguments.target = new HostAndPort(rest.substring(0, sep),
              Integer.parseInt(rest.substring(sep + 1)));
        } catch (NumberFormatException nfe) {
          usage(arg);
        }
      } else if (arg.startsWith("-auth:")) {
        arguments.password = arg.substring("-auth:".length());
      } else if (arg.startsWith("-user:")) {
        arguments.user = arg.substring("-user:".length());
      } else {
        usage(arg);
      }
    }
    return arguments;
  }

  private static String optionName(String arg) {
    int sep = arg.indexOf(':');
    return sep < 0 ? arg : arg.substring(0, sep);
  }

  private static void usage(String offending) {
    // option name only: a mistyped -auth:/-user: option would otherwise print its value
    System.err.println("Unrecognized argument: " + optionName(offending));
    System.err.println(
      "Usage: CommandMetadataUtil [-remote:host:port] [-auth:password] [-user:username]");
    System.exit(2);
  }

  private static void requireDirectory(Path path) {
    if (!Files.isDirectory(path)) {
      throw new IllegalStateException("Cannot find " + path
          + "; run this tool from the repository root so relative paths resolve.");
    }
  }

  // -------------------------------------------------------- manual overrides

  /** Removes the tips the {@link #MANUAL_OVERRIDES} name from the given metadata. */
  private static void applyManualOverrides(TreeMap<String, CommandMeta> metas) {
    for (Map.Entry<String, String[]> override : MANUAL_OVERRIDES.entrySet()) {
      String name = override.getKey();
      String tips = String.join(" ", override.getValue());
      CommandMeta m = find(metas, name);
      if (m == null) {
        System.out.println("WARNING: manual override for " + name
            + " targets a command the metadata does not hold; remove it from this tool.");
      } else if (m.tips.removeAll(Arrays.asList(override.getValue()))) {
        System.out.println("  Applied manual override for " + name + ": removed " + tips);
      } else {
        System.out.println(
          "WARNING: manual override for " + name + " is obsolete (the server no longer reports: "
              + tips + "); remove it from this tool.");
      }
    }
  }

  /** The command of the given name, or the subcommand when the name is {@code CONTAINER CHILD}. */
  private static CommandMeta find(TreeMap<String, CommandMeta> metas, String name) {
    int separator = name.indexOf(' ');
    CommandMeta m = metas.get(separator < 0 ? name : name.substring(0, separator));
    if (m == null || separator < 0) {
      return m;
    }
    for (CommandMeta subcommand : m.subcommands) {
      if (subcommand.name.equals(name.substring(separator + 1))) {
        return subcommand;
      }
    }
    return null;
  }

  // ---------------------------------------------------------- metadata fetch

  private static TreeMap<String, CommandMeta> fetchCommandMetadata(Jedis jedis) {
    Object reply = jedis.sendCommand(Command.COMMAND, "INFO");
    TreeMap<String, CommandMeta> out = new TreeMap<>();
    for (Object entry : (List<?>) reply) {
      if (entry instanceof List) {
        CommandMeta m = collect((List<?>) entry, null);
        out.put(m.name, m);
      }
    }
    return out;
  }

  private static CommandMeta collect(List<?> entry, CommandMeta parent) {
    CommandMeta m = new CommandMeta();
    String name = str(entry.get(0)).toUpperCase(Locale.ENGLISH);
    // the server reports a subcommand as CHILD or as parent|child depending on its version
    m.name = parent != null ? name.substring(name.indexOf('|') + 1) : name;
    if (parent != null) {
      parent.subcommands.add(m);
    }
    m.flags = lowerSet(at(entry, 2));
    m.firstKey = num(at(entry, 3));
    m.lastKey = num(at(entry, 4));
    m.step = num(at(entry, 5));
    m.tips = lowerSet(at(entry, 7));
    m.keySpecs = normalizeKeySpecs(at(entry, 8));
    m.hasKeyNameSpec = hasKeyNameSpec(m.keySpecs);
    Object subs = at(entry, 9);
    if (subs instanceof List) {
      for (Object sub : (List<?>) subs) {
        if (sub instanceof List) {
          collect((List<?>) sub, m);
        }
      }
    }
    return m;
  }

  /** Server identity captured for provenance: version, mode, and loaded modules. */
  private static final class ServerIdentity {
    final String version;
    final String mode;
    final List<String> modules;

    ServerIdentity(String version, String mode, List<String> modules) {
      this.version = version;
      this.mode = mode;
      this.modules = modules;
    }
  }

  private static ServerIdentity serverIdentity(Jedis jedis) {
    String version = "unknown";
    String mode = "unknown";
    for (String line : jedis.info("server").split("\r?\n")) {
      if (line.startsWith("redis_version:")) {
        version = line.substring("redis_version:".length()).trim();
      } else if (line.startsWith("redis_mode:")) {
        mode = line.substring("redis_mode:".length()).trim();
      }
    }
    List<String> modules = new ArrayList<>();
    try {
      for (Module module : jedis.moduleList()) {
        modules.add(module.getName());
      }
    } catch (Exception e) {
      System.out.println("  Note: could not retrieve module list: " + e.getMessage());
    }
    return new ServerIdentity(version, mode, modules);
  }

  /** The metadata file this tool just wrote, read back with the reader the resolver uses. */
  private static TreeMap<String, CommandMeta> readFromCommandMetadataJson() {
    TreeMap<String, CommandMeta> out = new TreeMap<>();
    for (CommandMetadata metadata : CommandMetadataHelper.readMetadataFile(COMMAND_INFO_JSON)
        .values()) {
      out.put(text(metadata.getName()), fromMetadata(metadata));
    }
    return out;
  }

  private static CommandMeta fromMetadata(CommandMetadata metadata) {
    CommandMeta m = new CommandMeta();
    m.name = text(metadata.getName());
    m.flags = new TreeSet<>(metadata.getFlags());
    m.tips = new TreeSet<>(metadata.getTips());
    m.firstKey = metadata.getFirstKey();
    m.lastKey = metadata.getLastKey();
    m.step = metadata.getStep();
    m.keySpecs = new ArrayList<>();
    m.hasKeyNameSpec = metadata.hasKeyNameSpec();
    for (CommandMetadata subcommand : metadata.getSubcommands()) {
      m.subcommands.add(fromMetadata(subcommand));
    }
    return m;
  }

  /** A metadata name as the text this tool sorts by and writes out. */
  private static String text(Rawable name) {
    return SafeEncoder.encode(name.getRaw());
  }

  private static int subcommandCount(TreeMap<String, CommandMeta> metas) {
    int count = 0;
    for (CommandMeta m : metas.values()) {
      count += m.subcommands.size();
    }
    return count;
  }

  // ------------------------------------------------- RESP reply normalization

  private static List<Object> normalizeKeySpecs(Object specs) {
    List<Object> out = new ArrayList<>();
    if (specs instanceof List) {
      for (Object spec : (List<?>) specs) {
        out.add(normalizeKeySpec(spec));
      }
    }
    return out;
  }

  private static Object normalizeKeySpec(Object specObj) {
    Map<String, Object> raw = pairsToMap(specObj);
    if (raw == null) {
      return scalarTree(specObj); // unexpected shape: keep verbatim rather than fail
    }
    LinkedHashMap<String, Object> out = new LinkedHashMap<>();
    List<String> flags = new ArrayList<>();
    Object rawFlags = raw.get("flags");
    if (rawFlags instanceof List) {
      for (Object f : (List<?>) rawFlags) {
        flags.add(String.valueOf(f).toLowerCase(Locale.ENGLISH));
      }
    }
    out.put("flags", flags);
    if (raw.containsKey("notes")) {
      out.put("notes", raw.get("notes"));
    }
    if (raw.containsKey("begin_search")) {
      out.put("beginSearch", raw.get("begin_search"));
    }
    if (raw.containsKey("find_keys")) {
      out.put("findKeys", raw.get("find_keys"));
    }
    return out;
  }

  /** RESP2 key specs are flat alternating key/value lists; convert to a map, recursing on specs. */
  private static Map<String, Object> pairsToMap(Object o) {
    if (!(o instanceof List)) {
      return null;
    }
    List<?> list = (List<?>) o;
    if (list.size() % 2 != 0) {
      return null;
    }
    LinkedHashMap<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < list.size(); i += 2) {
      Object k = list.get(i);
      if (!(k instanceof byte[]) && !(k instanceof String)) {
        return null;
      }
      String key = str(k);
      Object value = list.get(i + 1);
      if (NESTED_SPEC_KEYS.contains(key) && value instanceof List) {
        Map<String, Object> nested = pairsToMap(value);
        out.put(key, nested != null ? nested : scalarTree(value));
      } else {
        out.put(key, scalarTree(value));
      }
    }
    return out;
  }

  private static Object scalarTree(Object v) {
    if (v instanceof byte[]) {
      return SafeEncoder.encode((byte[]) v);
    }
    if (v instanceof List) {
      List<Object> out = new ArrayList<>();
      for (Object e : (List<?>) v) {
        out.add(scalarTree(e));
      }
      return out;
    }
    return v;
  }

  private static Object at(List<?> list, int index) {
    return index < list.size() ? list.get(index) : null;
  }

  private static String str(Object o) {
    return o instanceof byte[] ? SafeEncoder.encode((byte[]) o) : String.valueOf(o);
  }

  private static long num(Object o) {
    return o instanceof Number ? ((Number) o).longValue() : 0L;
  }

  private static TreeSet<String> lowerSet(Object o) {
    TreeSet<String> out = new TreeSet<>();
    if (o instanceof List) {
      for (Object v : (List<?>) o) {
        out.add(str(v).toLowerCase(Locale.ENGLISH));
      }
    }
    return out;
  }

  // ---------------------------------------------------------- CommandMetadata.json

  private static void writeCommandMetadataJson(TreeMap<String, CommandMeta> metas,
      ServerIdentity server, String generatedAt) throws IOException {
    int subcommands = subcommandCount(metas);
    TreeMap<String, Object> commands = new TreeMap<>();
    for (CommandMeta m : metas.values()) {
      commands.put(m.name, jsonEntry(m));
    }

    LinkedHashMap<String, Object> counts = new LinkedHashMap<>();
    counts.put("commands", (long) metas.size());
    counts.put("subcommands", (long) subcommands);
    counts.put("total", (long) (metas.size() + subcommands));

    LinkedHashMap<String, Object> doc = new LinkedHashMap<>();
    doc.put("redisVersion", server.version);
    doc.put("redisMode", server.mode);
    doc.put("modules", server.modules);
    doc.put("generatedAt", generatedAt);
    // no host or port: this file is checked in and must not publish where it was generated
    doc.put("source", "COMMAND INFO");
    doc.put("counts", counts);
    doc.put("commands", commands);

    StringBuilder sb = new StringBuilder(1 << 20);
    appendJson(doc, 0, sb);
    sb.append('\n');
    Files.write(COMMAND_INFO_JSON, sb.toString().getBytes(StandardCharsets.UTF_8));
    System.out.println("Wrote " + COMMAND_INFO_JSON + " (" + metas.size() + " commands, "
        + subcommands + " subcommands)");
  }

  /** One command as a JSON object; its subcommands nested under it, keyed by their own names. */
  private static LinkedHashMap<String, Object> jsonEntry(CommandMeta m) {
    LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
    entry.put("name", m.name);
    entry.put("flags", new ArrayList<Object>(m.flags));
    entry.put("tips", new ArrayList<Object>(m.tips));
    entry.put("firstKey", m.firstKey);
    entry.put("lastKey", m.lastKey);
    entry.put("step", m.step);
    entry.put("keySpecs", m.keySpecs);
    if (!m.subcommands.isEmpty()) {
      TreeMap<String, Object> subcommands = new TreeMap<>();
      for (CommandMeta subcommand : m.subcommands) {
        subcommands.put(subcommand.name, jsonEntry(subcommand));
      }
      entry.put("subcommands", subcommands);
    }
    return entry;
  }

  // hand-rolled writer: keeps deterministic key order and stable formatting for reviewable
  // diffs, which org.json (unordered maps) cannot guarantee
  private static void appendJson(Object value, int indent, StringBuilder out) {
    if (value instanceof Map) {
      Map<?, ?> map = (Map<?, ?>) value;
      if (map.isEmpty()) {
        out.append("{}");
        return;
      }
      out.append("{\n");
      int i = 0;
      for (Map.Entry<?, ?> e : map.entrySet()) {
        pad(indent + 2, out);
        appendJsonString(String.valueOf(e.getKey()), out);
        out.append(": ");
        appendJson(e.getValue(), indent + 2, out);
        if (++i < map.size()) {
          out.append(',');
        }
        out.append('\n');
      }
      pad(indent, out);
      out.append('}');
    } else if (value instanceof List) {
      List<?> list = (List<?>) value;
      if (list.isEmpty()) {
        out.append("[]");
        return;
      }
      out.append("[\n");
      for (int i = 0; i < list.size(); i++) {
        pad(indent + 2, out);
        appendJson(list.get(i), indent + 2, out);
        if (i < list.size() - 1) {
          out.append(',');
        }
        out.append('\n');
      }
      pad(indent, out);
      out.append(']');
    } else if (value instanceof String) {
      appendJsonString((String) value, out);
    } else if (value instanceof Boolean || value instanceof Number) {
      out.append(value);
    } else if (value == null) {
      out.append("null");
    } else {
      appendJsonString(String.valueOf(value), out);
    }
  }

  private static void appendJsonString(String s, StringBuilder out) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          out.append("\\\"");
          break;
        case '\\':
          out.append("\\\\");
          break;
        case '\n':
          out.append("\\n");
          break;
        case '\r':
          out.append("\\r");
          break;
        case '\t':
          out.append("\\t");
          break;
        case '\b':
          out.append("\\b");
          break;
        case '\f':
          out.append("\\f");
          break;
        default:
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
      }
    }
    out.append('"');
  }

  private static void pad(int n, StringBuilder out) {
    for (int i = 0; i < n; i++) {
      out.append(' ');
    }
  }

  // ------------------------------------------------------- BuiltInMetadata.java

  // the whole class is generated: the tree of built-in records, built by initialize()
  private static void writeBuiltInMetadata(TreeMap<String, CommandMeta> metas, String source)
      throws IOException {
    List<String> inits = new ArrayList<>();
    int chunks = 0;
    int inChunk = 0;
    for (CommandMeta m : metas.values()) {
      // a container and its subcommands stay in the same chunk
      if (inChunk == 0 || inChunk + 1 + m.subcommands.size() > CHUNK_SIZE) {
        if (inChunk > 0) {
          inits.add("  }");
          inits.add("");
          chunks++;
        }
        inits.add("  private static void init" + chunks + "(Map<Rawable, CommandMetadata> tree) {");
        inChunk = 0;
      }
      if (m.subcommands.isEmpty()) {
        inits.add("    " + addCall(m) + ";");
      } else {
        String variable = variableName(m.name);
        inits.add("    CommandMetadata " + variable + " = " + addCall(m) + ";");
        List<CommandMeta> ordered = new ArrayList<>(m.subcommands);
        ordered.sort((a, b) -> a.name.compareTo(b.name)); // deterministic, reproducible output
        for (CommandMeta subcommand : ordered) {
          inits.add("    " + variable + ".addSubcommand(" + newCall(subcommand) + ");");
        }
      }
      inChunk += 1 + m.subcommands.size();
    }
    if (inChunk > 0) {
      inits.add("  }");
      chunks++;
    }

    List<String> lines = new ArrayList<>();
    lines.add("package redis.clients.jedis;");
    lines.add("");
    lines.add("import java.util.Arrays;");
    lines.add("import java.util.Collections;");
    lines.add("import java.util.HashMap;");
    lines.add("import java.util.HashSet;");
    lines.add("import java.util.Map;");
    lines.add("import java.util.Set;");
    lines.add("");
    lines.add("import redis.clients.jedis.args.Rawable;");
    lines.add("");
    lines.add("// Generated by CommandMetadataUtil (test sources), do not edit.");
    lines.add("// Source: " + source + ".");
    lines.add("final class " + BUILT_IN_METADATA_CLASS + " {");
    lines.add("");
    lines.add("  private " + BUILT_IN_METADATA_CLASS + "() {");
    lines.add("  }");
    lines.add("");
    lines.add("  static Map<Rawable, CommandMetadata> initialize() {");
    lines
        .add("    Map<Rawable, CommandMetadata> tree = new HashMap<>(" + (metas.size() * 2) + ");");
    for (int i = 0; i < chunks; i++) {
      lines.add("    init" + i + "(tree);");
    }
    lines.add("    return tree;");
    lines.add("  }");
    lines.add("");
    lines.add(
      "  private static CommandMetadata add(Map<Rawable, CommandMetadata> tree, String name,");
    lines.add("      Set<String> flags, Set<String> tips, long firstKey, long lastKey, long step,");
    lines.add("      boolean hasKeyNameSpec) {");
    lines.add(
      "    CommandMetadata metadata = new CommandMetadata(name, flags, tips, firstKey, lastKey,");
    lines.add("        step, hasKeyNameSpec);");
    lines.add("    tree.put(metadata.getName(), metadata);");
    lines.add("    return metadata;");
    lines.add("  }");
    lines.add("");
    lines.addAll(inits);
    lines.add("}");

    Files.write(BUILT_IN_METADATA_JAVA,
      (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    System.out.println("Wrote " + BUILT_IN_METADATA_JAVA + " ("
        + (metas.size() + subcommandCount(metas)) + " metadata entries in " + chunks
        + " chunks); run the code formatter on it before building");

    reportMismatches(metas);
  }

  /** A command entry, added to the table. */
  private static String addCall(CommandMeta m) {
    return "add(tree, " + constructorArguments(m) + ")";
  }

  /** A subcommand entry, attached to its container instead of being added to the table. */
  private static String newCall(CommandMeta m) {
    return "new CommandMetadata(" + constructorArguments(m) + ")";
  }

  private static String constructorArguments(CommandMeta m) {
    return "\"" + m.name + "\", " + setExpression(m.flags) + ", " + setExpression(m.tips) + ", "
        + m.firstKey + ", " + m.lastKey + ", " + m.step + ", " + m.hasKeyNameSpec;
  }

  private static String setExpression(TreeSet<String> values) {
    if (values.isEmpty()) {
      return "Collections.emptySet()";
    }
    StringBuilder sb = new StringBuilder("new HashSet<>(Arrays.asList(");
    boolean first = true;
    for (String value : values) {
      if (!first) {
        sb.append(", ");
      }
      sb.append('"').append(value).append('"');
      first = false;
    }
    return sb.append("))").toString();
  }

  /** Local variable name for a container command, e.g. {@code FT.CONFIG -> ftConfigMetadata}. */
  private static String variableName(String commandName) {
    StringBuilder sb = new StringBuilder();
    if (commandName.startsWith("_")) {
      sb.append('_');
    }
    boolean upper = false;
    for (char c : commandName.toCharArray()) {
      if (Character.isLetterOrDigit(c)) {
        sb.append(upper ? Character.toUpperCase(c) : Character.toLowerCase(c));
        upper = false;
      } else {
        upper = sb.length() > (commandName.startsWith("_") ? 1 : 0);
      }
    }
    return sb.append("Metadata").toString();
  }

  private static boolean hasKeyNameSpec(List<Object> keySpecs) {
    for (Object specObj : keySpecs) {
      if (specObj instanceof Map) {
        Object flags = ((Map<?, ?>) specObj).get("flags");
        boolean notKey = flags instanceof List && ((List<?>) flags).contains("not_key");
        if (!notKey) {
          return true;
        }
      }
    }
    return false;
  }

  /** Mismatches between the Jedis command set and the server metadata. */
  private static void reportMismatches(TreeMap<String, CommandMeta> metas) {
    Set<String> jedisWires = new HashSet<>();
    for (ProtocolCommand[] values : ProtocolCommands.allCommands()) {
      for (ProtocolCommand value : values) {
        Enum<?> constant = (Enum<?>) value;
        String wire = SafeEncoder.encode(value.getRaw()).toUpperCase(Locale.ENGLISH);
        if (jedisWires.add(wire) && !metas.containsKey(wire)) {
          System.out.println("WARNING: no COMMAND metadata for "
              + constant.getDeclaringClass().getSimpleName() + '.' + constant.name() + " (" + wire
              + "); metadata consumers will treat it as unknown.");
        }
      }
    }
    for (CommandMeta m : metas.values()) {
      if (!jedisWires.contains(m.name)) {
        System.out.println("WARNING: no ProtocolCommand constant in Jedis for " + m.name + ".");
      }
    }
    // a metadata fix is obsolete once the server reports the fixed tips natively; the fixes
    // themselves live in MetadataResolver, so this is a pure metadata comparison
    for (Map.Entry<Rawable, String[]> fix : CommandMetadataHelper.knownServerMetadataFixes()
        .entrySet()) {
      String name = text(fix.getKey());
      CommandMeta m = metas.get(name);
      if (m == null) {
        System.out.println("WARNING: metadata fix for " + name
            + " targets a command the server no longer reports; remove it from MetadataResolver.");
      } else if (m.tips.containsAll(Arrays.asList(fix.getValue()))) {
        System.out.println(
          "WARNING: metadata fix for " + name + " is obsolete (the server already reports: "
              + String.join(" ", fix.getValue()) + "); remove it from MetadataResolver.");
      }
    }
  }
}

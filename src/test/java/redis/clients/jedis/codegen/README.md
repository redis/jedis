# Code Generators

This package contains code generation tools for the Jedis project. These are **not tests** and are
excluded from the test run (`**/codegen/**` in the Surefire configuration).

## CommandMetadataUtil

Regenerates the command metadata bundled with Jedis from the `COMMAND INFO` output of a running
Redis server.

### Purpose

Jedis ships a table describing every Redis command: its flags, its tips, its key positions, and
its subcommands. Two parts of the library are answered from that table:

- client-side caching, which decides from it whether a command's reply may be cached;
- the command flags registry (`CommandFlagsRegistry`), which serves command flags and the cluster
  request and response policies from it.

The table exists in two checked-in files, and this tool writes both:

| File | Role |
| --- | --- |
| `CommandMetadata.json` (repository root) | The normalized metadata, kept for review and as the layout of an external metadata file. |
| `src/main/java/redis/clients/jedis/BuiltInMetadata.java` | The generated class the library loads at run time. |

### How It Works

1. **Connects** to a Redis server (default: `localhost:6379`).
2. **Retrieves** the metadata of every command with `COMMAND INFO`.
3. **Normalizes** commands and subcommands: flags, tips, key positions, and key specs. A
   subcommand is nested under its container command.
4. **Applies** the manual overrides (see below), so both files carry them.
5. **Writes** `CommandMetadata.json`, with the server version, mode, and loaded modules as
   provenance. The host and port are left out, because the file is checked in.
6. **Reads** that file back with the reader the library itself uses.
7. **Generates** `BuiltInMetadata.java` as a whole from what it read. The class is built from the
   file, never from the server reply, so the two files cannot differ.
8. **Reports** mismatches between the Jedis command set and the server metadata as warnings.

### Prerequisites

- A running Redis server of the release you are targeting.
- All modules loaded on that server (search, JSON, time series, Bloom, vector sets). The table
  holds only the commands the server reports, so a missing module drops its commands.
- The repository root as the working directory. Paths are resolved relative to it, and the tool
  stops if it cannot find the target directory.

### Usage

```sh
mvn -q test-compile exec:java -Dexec.classpathScope=test \
    -Dexec.mainClass=redis.clients.jedis.codegen.CommandMetadataUtil \
    -Dexec.args="-remote:localhost:6379 -user:default -auth:secret"
```

All arguments are optional:

| Argument | Meaning | Default |
| --- | --- | --- |
| `-remote:host:port` | The server to read from | `localhost:6379` |
| `-user:username` | User name to authenticate with | none |
| `-auth:password` | Password to authenticate with | none |

The values of `-user:` and `-auth:` are never printed.

After the run:

1. Run the code formatter (`mvn formatter:format`). The build rejects the generated class until it
   is formatted.
2. Review the diff of both files and act on the warnings the tool printed.
3. Commit `CommandMetadata.json` and `BuiltInMetadata.java` together.

### When to Run

Run this generator whenever:

- Jedis targets a new Redis release
- A module adds or changes commands
- Command flags, tips, or key specs change in Redis
- A manual override is added to or removed from the tool

### No Fallback Mode

The tool needs a live server. If it cannot connect, it exits with status 1 and writes nothing. The
checked-in `CommandMetadata.json` is the tool's output, not its input, so it is never used as a
substitute for the server.

### Manual Overrides

`MANUAL_OVERRIDES` in the tool removes tips that the server reports but the library cannot honor
yet. Each one encodes a library limitation, not a correction of the metadata:

| Command | Tip removed | Reason |
| --- | --- | --- |
| `INFO` | `request_policy:all_shards` | The `SPECIAL` response policy is not supported yet, so the command has to run on a single node. |
| `FUNCTION STATS` | `request_policy:all_shards` | Same as `INFO`. |

Remove an override once the limitation behind it is gone. The tool warns when an override no longer
matches what the server reports.

Corrections of metadata that the server gets wrong do not belong here. They live in
`MetadataResolver` (`KNOWN_SERVER_METADATA_FIXES`), where they also reach metadata loaded from an
external file.

### Warnings

The tool prints a warning for each of these:

- a `ProtocolCommand` constant in Jedis with no server metadata — consumers treat that command as
  unknown;
- a server command with no `ProtocolCommand` constant in Jedis;
- a manual override that targets a command or tip the server no longer reports;
- a metadata fix in `MetadataResolver` that is obsolete, because the server now reports the tips
  the fix adds, or that targets a command the server no longer reports.

### Output

The generator will:

- ✓ Connect to Redis and retrieve the command metadata
- ✓ Normalize commands and subcommands
- ✓ Apply the manual overrides
- ✓ Write `CommandMetadata.json` in the repository root
- ✓ Rewrite `src/main/java/redis/clients/jedis/BuiltInMetadata.java` as a whole
- ✓ Print the mismatch warnings

### Access to Library Internals

The metadata reader and the list of known metadata fixes are package-private in
`redis.clients.jedis`. The tool reaches them through `CommandMetadataHelper`, a test-source
class in that package, so the library does not have to make them public for a maintenance tool.

### See Also

[`docs/csc-command-cacheability.md`](../../../../../../../docs/csc-command-cacheability.md)
describes how the metadata is used and how to supply an external metadata file.

# chdb-java

A JDBC driver for [chDB](https://github.com/chdb-io/chdb-core), the embedded build of
ClickHouse. It runs the engine in your JVM's process — no server, no network — and gives you
streaming, forward-only result sets over ClickHouse SQL.

> **Status: release candidate.** The current Maven release candidate is `v1.1.0-rc.1`, built
> with stable chDB Core `26.11.1` and including the optional `chdb-arrow` module. It is
> available from the public chDB Maven repository; the public API is not frozen. The stable
> `v1.1.0` release remains gated. See the
> [Arrow Java getting-started guide](chdb-arrow/README.md#getting-started) for examples
> and [What works today](#what-works-today) for the JDBC release status.

The [1.1.0 release notes and Central installation guide](docs/releases/1.1.0.md) describe the
planned stable coordinates. They do not mean Portal publication has completed; the RC
instructions below remain available while the stable release is being prepared.

```java
try (Connection connection = DriverManager.getConnection("jdbc:chdb::memory:");
        PreparedStatement statement = connection.prepareStatement(
                "SELECT count() FROM url(?, 'JSONEachRow') WHERE status = 200")) {
    statement.setString(1, "https://example.com/logs.jsonl");
    try (ResultSet rs = statement.executeQuery()) {
        rs.next();
        System.out.println(rs.getLong(1));
    }
}
```

## Support matrix

The JDBC and Arrow suites pass on these five platforms in CI, with Java 11, 17, 21 and 25
covered by the branch build matrix. The tagged RC also built and tested the four Linux and macOS
native pairs; the published macOS arm64 artifact was independently consumed from
`maven.chdb.io`. The Windows package starts with `1.2.0`:

| | Linux glibc | macOS | Windows |
|---|---|---|---|
| x86_64 | ✅ `chdb-native-linux-x86_64-gnu` | ✅ `chdb-native-macos-x86_64` | ✅ `chdb-native-windows-x86_64` |
| aarch64 / arm64 | ✅ `chdb-native-linux-aarch64-gnu` | ✅ `chdb-native-macos-aarch64` | ❌ |

- **Java 11 or later.** 11, 17, 21 and 25 each run the full suite on all five platforms. Java 26
  is tested for forward compatibility only. HotSpot; OpenJ9 is untested.
- **macOS 11 or later** on arm64, **10.15 or later** on x86_64 — matching what the engine
  supports, pinned at build time and checked against the engine's own minimum.
- **glibc 2.25 or later** on Linux — RHEL 8, Amazon Linux 2, Ubuntu 20.04 and everything
  newer. No libstdc++ requirement at all: the shim links its C++ runtime statically, as the
  engine does. Each package records the figure it was built against in its
  `manifest.properties`, and CI runs the whole test suite on AlmaLinux 8 to demonstrate the
  floor rather than infer it from symbol versions.
- **Windows 10 version 1607, Windows Server 2016 or later**, and a CPU with AVX2. Some engine
  features are [not available on Windows](docs/unsupported.md#windows).
- **Engine in this source branch:** chDB Core **26.11.2-rc.3**, pinned. It is a chdb-core
  *pre-release*, pinned for its scalar function ABI. Java `1.1.0-rc.1` and `1.1.0` use stable
  core `26.11.1`; the older `1.0.0-rc.2` uses `26.11.0-rc.2`. The C ABI is version-locked, so
  the driver refuses to run against a different engine build rather than risking a
  struct-layout mismatch. A binding on an engine RC is itself an RC, so only `1.2.0-rc.<n>`
  versions can be cut from this branch until a stable core is pinned
  ([work plan §4.3](CHDB_JAVA_V1_WORK_PLAN.md)).
- **Not supported:** Windows on ARM64, musl (Alpine), 32-bit, GraalVM Native Image, Android.

## Installing

Two artifacts: the driver, which is pure Java, and one native package for the platform you run
on. The native package pulls in the driver, so declaring it alone is enough.

```xml
<dependency>
  <groupId>com.clickhouse.chdb</groupId>
  <artifactId>chdb-native-linux-x86_64-gnu</artifactId>
  <version>1.1.0-rc.1</version>
</dependency>
```

Add the public RC repository to the consuming project. It does not require a username or token:

```xml
<repository>
  <id>chdb-rc</id>
  <url>https://maven.chdb.io</url>
</repository>
```

Building for several platforms — a CI matrix, or a distribution your users install on either
architecture — declare the driver plus each native package you need:

```xml
<properties>
  <chdb.version>1.1.0-rc.1</chdb.version>
</properties>

<dependencies>
  <dependency>
    <groupId>com.clickhouse.chdb</groupId>
    <artifactId>chdb-jdbc</artifactId>
    <version>${chdb.version}</version>
  </dependency>
  <dependency>
    <groupId>com.clickhouse.chdb</groupId>
    <artifactId>chdb-native-linux-x86_64-gnu</artifactId>
    <version>${chdb.version}</version>
  </dependency>
  <dependency>
    <groupId>com.clickhouse.chdb</groupId>
    <artifactId>chdb-native-macos-aarch64</artifactId>
    <version>${chdb.version}</version>
  </dependency>
</dependencies>
```

Use the same `chdb.version` for the driver, optional Arrow module and all native packages.
The Central publishing configuration selects seven library modules with standalone consumer POMs; the internal
parent and BOM are not published. Existing RC coordinates remain available from the RC repository.

**A native package is large**, because it contains the whole engine: about 110 MiB for macOS
arm64, 127 MiB for macOS x86_64, 157 MiB for Linux aarch64 and 176 MiB for Linux x86_64
in `1.1.0-rc.1`. There is no all-platforms package, on purpose: it would be the sum of those four.

### Versioning

SemVer, on the binding alone: `1.1.0` is the first stable release and a major bump means a breaking
change to the Java API. The engine version is not part of it — it is in each package's
`manifest.properties`, pinned in [`scripts/engine.properties`](scripts/engine.properties) and
named in the release notes (`26.11.1` for Java `1.1.0`, `26.11.2-rc.3` in this development
branch), and the driver refuses to load any other build.

The first test versions were `1.0.0-rc.1` and `1.0.0-rc.2`; `1.0.0` GA is intentionally skipped.
The first stable Maven release is planned as `1.1.0`. RCs use the permanent `com.clickhouse.chdb` groupId,
so publishing stable releases to Maven Central will not change dependency coordinates.

## Connecting

```
jdbc:chdb:                         in-memory
jdbc:chdb::memory:                 in-memory, explicit
jdbc:chdb:/var/lib/myapp/chdb      on-disk storage
jdbc:chdb:./data?max_threads=4     relative path, plus engine settings
jdbc:chdb:C:/myapp/chdb            on-disk storage on Windows; C:\myapp\chdb works as well
```

Properties after `?` that the driver does not recognize are passed to the engine as ClickHouse
settings, so any `SET`-able setting works in the URL. Properties passed to
`DriverManager.getConnection(url, properties)` win over the URL's.

### One storage path per JVM

The engine binds a storage path when the first connection opens and keeps it until the last one
closes. Any number of connections may share that path — a pool of ten is fine, and they see
each other's committed writes. A connection asking for a *different* path is refused, with the
bound path, the requested path and the connections holding it in the message.

That is an engine property, not a driver limitation. If you need two storage paths at once, use
two JVMs.

`:memory:` counts as a bound path, and is shared: two in-memory connections in a JVM see each
other's tables, and the data lives until the last of them closes.

### One statement at a time per connection

A `Connection` runs one statement at a time, including the fetches its `ResultSet` makes. A
second statement — from any thread — waits for the first `ResultSet` to be closed.

So this is fine:

```java
try (Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery("SELECT ...")) {
    while (rs.next()) { ... }
}
// closed, so the next statement can run
```

and this raises a `SQLException` rather than deadlocking, because the same thread cannot wait
for itself:

```java
ResultSet outer = statementA.executeQuery("SELECT ...");
ResultSet inner = statementB.executeQuery("SELECT ...");   // SQLException: 25000
```

Use a second `Connection` — they can share the storage path — or close the first result set.

### A native crash takes the JVM with it

The engine runs in your process. There is no crash isolation: if it segfaults, your JVM dies
with it, and no Java `catch` can intervene. That is the price of an in-process binding, and it
is the reason not to embed chDB in a service where that is unacceptable. Subprocess isolation
is not supported.

The related trade is that the driver switches off chDB's own crash handlers, because they
overwrite the ones HotSpot needs to function. You keep a working JVM and lose ClickHouse-format
native stack traces; you get the JVM's `hs_err_pid*.log` instead. See
[docs/signal-handlers.md](docs/signal-handlers.md).

### `-Xmx` does not bound the engine

The engine allocates outside the Java heap, so `-Xmx` limits the heap and nothing else. In a
container, budget for roughly 350 MB of mapped engine plus whatever your queries need, and cap
the queries with `max_memory_usage` — which turns an OOM kill into a catchable `SQLException`.
See [docs/memory.md](docs/memory.md).

### One engine per JVM, owned by one ClassLoader

A JVM holds one copy of the native runtime and it belongs to whichever ClassLoader loaded it.
Several child ClassLoaders can share one through a common parent; two isolated ones cannot each
have their own, and the driver refuses with a diagnosis rather than mapping a second 350 MB
engine. In Tomcat, Spark or Flink this decides where the driver goes. See
[docs/classloaders.md](docs/classloaders.md).

## Scalar functions written in Java

Java code can be called from SQL as a scalar function. The API follows duckdb-java's:

```java
ChdbFunctions.scalarFunction()
        .withName("plus_one")
        .withParameter("Int64")
        .withReturnType("Int64")
        .withFunction((Long x) -> x + 1)
        .register(connection);
// SELECT plus_one(toInt64(number)) FROM numbers(3)  ->  1, 2, 3
```

Types are ClickHouse type names, and values reach the function as the Java types `getObject`
gives, with `java.time` for dates and timestamps. Three things differ from what you might expect:

- **One registry per JVM.** A function belongs to the engine, not to the connection that
  registered it: every connection sees it, and it stays until it is dropped, with
  `ChdbFunctions.dropScalarFunction(name)` or by closing what `register` returned.
- **NULLs are skipped by default.** A row with a NULL argument yields NULL without a call, the
  opposite of duckdb-java's default; `withSpecialNullHandling()` passes them.
- **It runs on the engine's threads**, several at once, so it must be thread-safe, and it must
  not use chDB: a statement started from inside it is refused rather than left to deadlock.

`withVolatile()` stops chDB folding a call into one value, and `withBinaryStrings()` passes
`String` arguments as `byte[]`. The optional `chdb-arrow` module adds `ArrowFunctions`, the same
declaration computed a batch at a time with Arrow vectors. It needs chdb-core **v26.11.2-rc.3**
or later; against an older engine everything else works and registering a function fails with a
message saying so. [docs/scalar-functions.md](docs/scalar-functions.md) has the whole type mapping
and the rules.

## What works today

| | |
|---|---|
| ✅ | `Driver`, `Connection`, `Statement`, `PreparedStatement`, streaming `ResultSet` |
| ✅ | Auto-discovery through `DriverManager` and `META-INF/services/java.sql.Driver` |
| ✅ | Server-side parameter binding — no SQL string interpolation anywhere |
| ✅ | Scalar type matrix, `NULL` and `wasNull()` — see [type mapping](docs/type-mapping.md) |
| ✅ | `ResultSetMetaData`, and the `DatabaseMetaData` frameworks read |
| ✅ | `Statement.cancel()`, `setQueryTimeout()`, early `ResultSet` close |
| ✅ | Bounded memory on results far larger than the heap |
| ✅ | Host JVM signal handlers preserved — see [signal handlers](docs/signal-handlers.md) |
| ✅ | Native loading from the platform JAR, or a directory you point at |
| ✅ | Scalar functions written in Java, row at a time or with Arrow batches — see [scalar functions](docs/scalar-functions.md) |
| 🚧 | Framework smoke tests — HikariCP, MyBatis and jOOQ pass, and nothing on the full `DatabaseMetaData` surface throws; Spring `JdbcTemplate` is not yet verified, and ShardingSphere cannot parse a `jdbc:chdb:` URL at all — see [under a framework](docs/unsupported.md#under-a-framework) |
| 🚧 | Soak tests; full-process ASan, which needs an upstream sanitizer build of chdb-core |
| ❌ | Transactions, batch updates, scrollable/updatable result sets, `CallableStatement` |
| ❌ | Stored procedures, generated keys, `Blob`/`Clob`/`Array`/`SQLXML` |
| ❌ | `Array`, `Map`, `Tuple`, `Nested`, `Variant`, `JSON`, `Dynamic` columns |

Nothing in the ❌ rows returns a fake `null`, `0` or success: each throws
`SQLFeatureNotSupportedException`, and `DatabaseMetaData` agrees with the behaviour. A column
the driver cannot decode is a typed error naming the column and the SQL cast that reads it,
never a wrong value. The full list, with what to do instead, is in
[docs/unsupported.md](docs/unsupported.md).

## What has been tested

354 tests, run on **all five platforms × Java 11, 17, 21 and 25** — twenty combinations — plus
a native sanitizer harness. Every one is green in CI on the current commit.

**178 tests need no engine**, so they run anywhere: the SQL parameter lexer (which `?` is a
placeholder and which is data, across quotes, comments and dollar-quoting); the ClickHouse type
name parser, including the enum labels that make the grammar non-regular; the RowBinary decoder
against byte vectors captured from the engine; the `ResultSetMetaData` answers against a table
captured from clickhouse-jdbc; JDBC URL parsing; statement classification; platform and libc
detection.

**176 integration tests drive a real engine:**

| | |
|---|---|
| Type matrix | every scalar type end to end, `NULL` and `wasNull()`, unsigned widening, `UInt64` beyond `Long.MAX_VALUE`, `Decimal128`/`Decimal256` past double precision, pre-epoch sub-second timestamps, NaN and both infinities, timezone-tagged `DateTime64`, and that an unreadable type is a typed error rather than a wrong value; and that 28 declared types read identically from a table column and from the expression that produced the value |
| Parameters | injection attempts round-trip as data; quotes, backslashes, newlines, embedded NUL and astral characters survive; unbound and out-of-range parameters refused |
| Streaming | 20 million rows in a 512 MB heap grew live heap by 79 KB (RSS by 202 MB, which is transient); slow consumer, early close, `setMaxRows`, and 1000 queries reaching a plateau rather than climbing |
| Lifetime | every native handle asserted back to zero after every test, including after 150 deliberate query failures; cascading close; use-after-close refused |
| Cancellation | `cancel()` from another thread and `setQueryTimeout` both stop the engine, not just the Java-side wait |
| Signal handlers | on Linux and macOS, dispositions identical across load, connect, query and close — and a real `NullPointerException` after connecting, which would kill the JVM if the guard regressed |
| Storage path | many connections on one path; a second path refused with a usable diagnosis; rebinding after the last close; a failed connect leaving nothing pinned |
| Loader | five failure paths: no platform package, a bad override, a missing shim, a corrupted cache and a tampered checksum |
| Packaging | each platform JAR is built, then the engine is loaded back out of it and a query run, on every platform |
| Version floors | the full suite again on AlmaLinux 8 — glibc 2.28, RHEL 8's base — against the packaged artifacts; and the build fails if a platform's measured floor rises above its ceiling |

**Sanitizers**, on both a Linux and a macOS toolchain: UBSan over the whole integration suite in
a real JVM against the real engine, and ASan plus UBSan over a 107-check harness for the shim's
own logic. ASan cannot cover the full suite — the released engine is not ASan-clean — which is
[written up with the evidence](docs/upstream-findings.md).

**Not yet tested:** OpenJ9, a multi-hour soak, cgroup memory limits, `noexec` temporary
directories, and the JDBC frameworks. The macOS floors are pinned and checked at build time
but not exercised on an old macOS, because no such runner exists.

## Documentation

| | |
|---|---|
| [Type mapping](docs/type-mapping.md) | ClickHouse ↔ JDBC ↔ Java, and how timezones are decided |
| [Scalar functions](docs/scalar-functions.md) | Java functions called from SQL: the API, the type mapping, NULLs, threads and the JVM-wide registry |
| [Unsupported JDBC](docs/unsupported.md) | What throws `SQLFeatureNotSupportedException`, and what to do instead |
| [Native loading](docs/native-loading.md) | Where libraries come from, cache layout, system properties, error messages |
| [Signal handlers](docs/signal-handlers.md) | What chDB does to your JVM's handlers, what the driver does about it, what you lose |
| [Memory](docs/memory.md) | Why `-Xmx` does not bound chDB, and what does |
| [ClassLoaders](docs/classloaders.md) | Tomcat, Spark, Flink: where to put the driver |
| [Upstream findings](docs/upstream-findings.md) | Engine behaviours this binding works around, with reproductions |

## Building from source

Needs a JDK 11+, Maven 3.9+, CMake 3.16+ and a C++17 compiler.

```bash
# 1. Compile the Java side. This also generates the JNI header the shim compiles against.
mvn -pl chdb-jdbc compile

# 2. Download the pinned engine, build the shim, stage the native package.
#    Downloads ~100 MB the first time and caches it under target/engine/download.
scripts/build-native.sh macos-aarch64        # or your platform id

# 3. Everything, including the integration tests.
mvn verify

# 4. Optionally, under sanitizers.
scripts/run-sanitizer-tests.sh macos-aarch64 address,undefined   # shim logic, no JVM
scripts/run-sanitizer-tests.sh macos-aarch64 undefined           # the whole JDBC suite
```

The two sanitizer passes cover different halves: ASan cannot run against the released engine,
which is not ASan-clean, so it is pointed at a JVM-free harness while UBSan covers the real
suite. `scripts/run-sanitizer-tests.sh` explains the split in its header, and
[docs/upstream-findings.md](docs/upstream-findings.md) has the evidence.

`scripts/build-native.sh` refuses a platform id that does not match the machine it runs on: a
shim linked for another architecture fails at `System.load()` in a user's JVM rather than at
build time. Each platform package is built on its own platform in CI.

On Windows, run the scripts in Git Bash. They need Visual Studio with its C++ tools, and
`objdump`, which comes with MinGW, on `PATH`.

To build against an engine you compiled yourself:

```bash
scripts/build-native.sh macos-aarch64 --local-engine /path/to/chdb-core/libchdb.so
```

The resulting package is stamped `engine.source=local` and must not be published.

### Repository layout

```
chdb-jdbc/                      pure-Java driver, loader and type mapping
chdb-jni/                       the JNI shim (C++17, ~3300 lines)
chdb-native-<platform>/         one Maven package per platform
chdb-bom/                       legacy RC BOM (not published to Central)
chdb-integration-tests/         tests that need a real engine
chdb-examples/                  runnable examples
scripts/engine.properties       the pinned engine version and its checksums
scripts/fetch-libchdb.sh        downloads and verifies the pinned engine
scripts/build-native.sh         builds the shim and stages a platform package
scripts/verify-consumer.sh      resolves the driver from a repository, outside this checkout
```

## Reporting a problem

Native crashes and wrong results need the loaded runtime's identity, which the driver can
print:

```java
System.out.println(org.chdb.internal.NativeLibraryLoader.loadedRuntime());
System.out.println(org.chdb.internal.ChdbNative.shimBuildInfo());
System.out.println(org.chdb.internal.ChdbNative.signalDispositions());
```

Include that, plus `java -version`, your OS and architecture, the JDBC URL (with any secrets
removed) and the query.

## Licence

Apache-2.0. The native packages redistribute the chDB engine, also Apache-2.0; their
`META-INF/licenses/` directory carries the details.

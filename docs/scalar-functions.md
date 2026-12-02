# Scalar functions written in Java

A scalar user-defined function is Java code that SQL calls like a built-in: one value in per
argument, one value out, for every row. Register it once and any query in the JVM can call it.

```java
try (Connection connection = DriverManager.getConnection("jdbc:chdb::memory:")) {
    ChdbFunctions.scalarFunction()
            .withName("plus_one")
            .withParameter("Int64")
            .withReturnType("Int64")
            .withFunction((Long x) -> x + 1)
            .register(connection);

    try (Statement statement = connection.createStatement();
            ResultSet rs = statement.executeQuery(
                    "SELECT plus_one(toInt64(number)) FROM numbers(3)")) {
        while (rs.next()) {
            System.out.println(rs.getLong(1));   // 1, 2, 3
        }
    }
    ChdbFunctions.dropScalarFunction("plus_one");
}
```

`ChdbFunctions` and its builder are in `chdb-jdbc` (`org.chdb.jdbc`); the API follows
duckdb-java's `DuckDBFunctions.scalarFunction()`. Functions computed a batch at a time with Arrow
vectors are in the optional `chdb-arrow` module, as [`ArrowFunctions`](#a-batch-at-a-time-with-arrow).

**Needs chdb-core v26.11.2-rc.3 or later**, the first release with the scalar function C ABI
(`chdb_create_scalar_function` and `chdb_drop_scalar_function`). The driver resolves those two
entry points when the engine loads rather than linking them, so it still loads and runs against
an older `libchdb`, and only registering or dropping a function fails there, with an
`SQLFeatureNotSupportedException` that names the release you need.
`ChdbFunctions.isScalarFunctionSupported()` asks without trying.

## Declaring a function

| Builder method | What it declares |
|---|---|
| `withName(String)` | the name SQL calls it by, case-sensitive; required |
| `withParameter(String)`, `withParameters(String...)` | each parameter's ClickHouse type, in order |
| `withReturnType(String)` | the result's ClickHouse type; required |
| `withFunction(Supplier)` | the function, for no parameters |
| `withFunction(Function)` | the function, for one parameter |
| `withFunction(BiFunction)` | the function, for two parameters |
| `withRowFunction(ChdbRowFunction)` | the function, for any number of parameters, as `Object apply(Object[] arguments) throws Exception` |
| `withVolatile()` | see [Volatile functions](#volatile-functions) |
| `withSpecialNullHandling()` | see [NULL arguments](#null-arguments) |
| `withBinaryStrings()` | see [Binary strings](#binary-strings) |
| `register(Connection)` | registers it, through any chDB `Connection` or one that wraps it, such as a pool's proxy |

Types are ClickHouse type names, exactly as you would write them in SQL: `"Int64"`,
`"Nullable(String)"`, `"Array(Float64)"`, `"DateTime64(3, 'UTC')"`. That is what the engine checks
a call against. An argument of another type is accepted when it converts to the declared one
without loss -- an `Int32` column for an `Int64` parameter -- and reaches the function converted;
one that does not, such as a `UInt64` for an `Int64`, fails the query, so cast it in SQL
(`toInt64(...)`). Note that `numbers(n)` produces `UInt64`. `Nullable(...)` and
`LowCardinality(...)` on a parameter mean the same as the type inside them.

`register` refuses a name that is already taken -- by a built-in function (in any case, for the
built-ins SQL matches case-insensitively), an aggregate function, a SQL or executable UDF, or
another registration -- and a type name the engine does not know or cannot pass through Arrow,
with an `SQLException` carrying the engine's message.

## The type mapping

Each argument reaches Java as the type `ResultSet.getObject` gives for that ClickHouse type, with
the exact `java.time` types in place of the `java.sql` ones JDBC prescribes, and `List` and
`Object[]` for arrays and tuples. Every value is a copy, so a function may keep what it is given.

What a function returns is sent to chDB in the Arrow form that converts to the declared type
exactly, and chDB converts it the way `CAST` does: a value that does not fit -- 300 for a
`UInt8` -- fails the query with an error naming the function, and a value of a Java type the
declared type does not take -- a `Double` for an integer type -- fails it with a message saying
what it does take.

| ClickHouse | Argument | Results accepted |
|---|---|---|
| `Bool` | `Boolean` | `Boolean` |
| `Int8`, `Int16`, `Int32`, `Int64` | `Byte`, `Short`, `Integer`, `Long` | `Byte`, `Short`, `Integer`, `Long`, `BigInteger` |
| `UInt8`, `UInt16`, `UInt32` | `Short`, `Integer`, `Long` | as for `Int64` |
| `UInt64`, `Int128`, `UInt128`, `Int256`, `UInt256` | `BigInteger` | as for `Int64` |
| `Float32`, `BFloat16`, `Float64` | `Float`, `Float`, `Double` | any `Number` |
| `Decimal(P, S)` | `BigDecimal` | any `Number`, or a `String` |
| `String`, `FixedString(N)` | `String`, or `byte[]` with binary strings | `String` (any `CharSequence`) or `byte[]` |
| `Enum8`, `Enum16` | `String`, the label | `String`, the label |
| `Date`, `Date32` | `LocalDate` | `LocalDate` |
| `DateTime`, `DateTime64(p)` | `Instant` | `Instant`, `OffsetDateTime`, `ZonedDateTime` |
| `UUID` | `UUID` | `UUID` or a `String` |
| `IPv4`, `IPv6` | `InetAddress` | `InetAddress` or a `String` |
| `Interval*` | `Long` | as for `Int64` |
| `Array(T)` | `List`, of T's argument type | a `Collection` or an array, primitive arrays included |
| `Tuple(...)` | `Object[]` | `Object[]` or a `List`, one element per field |
| `Map(K, V)` | `Map` (insertion-ordered) | `Map`, with no null key |
| `JSON`, `Dynamic` | `String`, the JSON text | `String` |
| `Nullable(T)` | T's type, or `null` | T's types, or `null` |
| any other type | -- | a `String`, which chDB parses as the type |

Some details the table cannot hold:

- A `FixedString` keeps its zero padding: `toFixedString('ab', 4)` arrives as `"ab\0\0"`.
- A timestamp is an instant, so it arrives as an `Instant` whatever the column's zone, and a
  result is shown in the declared type's zone. A `LocalDateTime` result is refused: it names no
  instant, and any zone the driver chose for it would be a guess. A result is cut to the
  declared precision toward the past, as a cast to a coarser `DateTime64` is.
- An integer result is sent as a 64-bit integer, or as its decimal text when a `BigInteger`
  needs more bits; either way chDB's range check is the one that applies.
- A `Decimal`, `UUID`, `IPv4` or `IPv6` result is sent as its text, which is why a `String`
  works there too. A `Decimal` result with more fractional digits than the type has is cut, as
  `CAST` cuts it.
- `Time`, `Time64` and `Variant` parameters have no Java value here and are refused when the
  function is registered: declare a `String` parameter and pass `toString(...)`, or use the
  Arrow API, which receives the Arrow arrays as they are.
- A `null` result is a NULL. chDB accepts one only where the declared return type is
  `Nullable(...)`; otherwise the query fails with *Cannot convert NULL value to non-Nullable
  type*.

The `Function` and `BiFunction` overloads cast each argument to the lambda's parameter type, so a
lambda declared with the wrong type fails the query with a `ClassCastException`: `(Integer x) ->`
for an `Int64` parameter is the usual one.

## NULL arguments

By default chDB keeps NULLs away from the function: a row with a NULL in any argument yields
NULL without the function being called, and the result type becomes `Nullable` whenever an
argument can be NULL. A batch of nothing but NULLs is not evaluated at all.

`withSpecialNullHandling()` passes them instead, as Java `null`, and keeps the return type
exactly as declared, so the function decides what a NULL means:

```java
ChdbFunctions.scalarFunction()
        .withName("is_missing")
        .withParameter("String")
        .withReturnType("Bool")
        .withSpecialNullHandling()
        .withFunction((String s) -> s == null || s.isEmpty())
        .register(connection);
```

With it, an argument that can be NULL needs a declared type that can hold one: an `Array`
parameter, which cannot be `Nullable`, then refuses a NULL argument at query time.

This is the opposite default from duckdb-java, whose Java functions see NULLs unless
`withNullInNullOut()` is called.

## Volatile functions

Without `withVolatile()` a function is taken to return the same result for the same arguments
within a query, so chDB may evaluate a call with constant arguments -- or with none -- once and
use the value for every row. `withVolatile()` marks a function like `rand()`, which is called for
every row:

```java
AtomicLong counter = new AtomicLong();
ChdbFunctions.scalarFunction()
        .withName("next_id")
        .withReturnType("Int64")
        .withVolatile()
        .withFunction(counter::incrementAndGet)
        .register(connection);
// SELECT next_id() FROM numbers(3)  ->  1, 2, 3; without withVolatile() the call is folded: 1, 1, 1
```

chDB never reuses a result across queries, since a function can be dropped and registered
again under its name.

## Binary strings

A `String` or `FixedString` argument arrives as a Java `String`, so text that is not valid UTF-8
fails the query. `withBinaryStrings()` passes `String` and `FixedString` arguments as `byte[]`
instead, nested ones included, for binary data:

```java
ChdbFunctions.scalarFunction()
        .withName("byte_length")
        .withParameter("String")
        .withReturnType("UInt64")
        .withBinaryStrings()
        .withFunction((byte[] bytes) -> (long) bytes.length)
        .register(connection);
// SELECT byte_length(unhex('FF00FF'))  ->  3
```

A result can be a `byte[]` for a `String` or `FixedString` return type with or without it. A
`Map(String, ...)` argument then has `byte[]` keys, which a Java `Map` compares by identity:
iterate over its entries rather than looking a key up.

## Errors

An exception from the function fails the query, and the query's `SQLException` carries the
exception's class and message, then its causes':

```
Code: 754. DB::Exception: Scalar function 'no_zero' failed on a batch of 2 rows:
java.lang.IllegalArgumentException: zero is not allowed: while executing ... (UDF_EXECUTION_FAILED)
```

`withRowFunction` may throw checked exceptions; the `java.util.function` overloads cannot. An
`Error` -- a `StackOverflowError`, say -- is reported the same way. Nothing a function throws
reaches the engine's own threads, and the connection carries on. chDB evaluates a function only
for the rows it needs, so with the default short-circuit evaluation `if(x > 0, f(x), 0)` does
not call `f` for a row where `x <= 0`.

## Threads

chDB calls a function once per block of rows -- the row-at-a-time API then loops over the block
in Java -- on its own threads, and from several at once when several queries, or parallel parts
of one, use it. Each engine thread is attached to the JVM the first time it runs Java, as a
daemon so it never holds the JVM open, named after its engine thread (`QueryPipelineEx`,
`QueryPullPipeEx`, ...) in a thread dump, and detached when the engine thread exits. So:

- **The function must be thread-safe.** Shared state needs synchronization or atomics.
- **It must not use chDB.** It runs in the middle of a query, and a statement, a new connection,
  a registration or a drop started from inside it would wait for that query to finish -- on the
  same connection for its statement slot, on any other inside the engine. The driver refuses all
  of them with an `SQLFeatureNotSupportedException` saying so, which fails the query rather than
  hanging it. Work out what the function needs before the query, or pass it in as an argument.
  Handing the work to another thread and waiting for it is the one way round the check, and
  deadlocks.
- Do not rely on which thread runs it. It is usually not the thread that issued the query, but
  can be.

## One registry for the whole JVM

A function is registered with the engine, not with the connection it was registered through.
Every connection in the JVM can call it, including connections opened later, and it stays
registered after all of them close -- even across the engine shutting down and starting again --
until it is dropped. That is the main difference from duckdb-java, where a function belongs to
the database of the connection that registered it. Registering the same name twice therefore
fails, wherever the first registration came from.

Two ways to drop one, neither needing an open connection:

- `ChdbFunctions.dropScalarFunction(name)` drops the function of that name, whoever registered
  it, and fails if there is none.
- `register(...)` returns a `ChdbFunctions.RegisteredFunction`, which is `AutoCloseable`. Closing
  it drops the function if it is still this registration under its name, and does nothing if
  the name was dropped, or dropped and registered again, in the meantime; closing twice is fine.

A query already using a function when it is dropped finishes with it. chDB releases the Java
object -- the global reference the driver holds for it, and anything a chdb-arrow function
allocated -- once nothing uses it any more, usually inside the drop call and otherwise on the
engine thread that finishes the last query using it. The engine does not release registered
functions at JVM exit, which costs nothing: the process is ending.

## A batch at a time, with Arrow

With the optional `chdb-arrow` module, `ArrowFunctions.scalarFunction()` declares the same thing
with an `ArrowScalarFunction` in place of a function of Java values: it receives the batch's
arguments as a `VectorSchemaRoot`, one vector per parameter in order, and returns one
`FieldVector` with as many values as the batch has rows.

```java
ArrowFunctions.scalarFunction()
        .withName("weighted")
        .withParameters("Float64", "Float64")
        .withReturnType("Float64")
        .withVectorizedFunction((arguments, allocator) -> {
            Float8Vector values = (Float8Vector) arguments.getVector(0);
            Float8Vector weights = (Float8Vector) arguments.getVector(1);
            Float8Vector out = new Float8Vector("weighted", allocator);
            out.allocateNew(arguments.getRowCount());
            for (int i = 0; i < arguments.getRowCount(); i++) {
                out.set(i, values.get(i) * weights.get(i));
            }
            out.setValueCount(arguments.getRowCount());
            return out;
        })
        .register(connection);
```

Use it for types the table above leaves out, for nested results built column by column, or to
avoid a Java call and a boxed value per row. The arguments are imported through Arrow's C Data
Interface without a copy, and the result exported the same way. The vectors chDB sends are the
Arrow types its `chdb_query_arrow` produces, except that a `DateTime` is a
`TimeStampSecTZVector`, and an `Enum` or a 128- or 256-bit integer is text; with binary strings
a `String` is a `VarBinaryVector`. The result may be any Arrow type chDB converts to the
declared one, including one of the argument vectors.

`allocator` belongs to the registration, which closes it once chDB has released the function, so
the function need not manage one. The argument root is closed when the call returns: transfer
anything you keep. Volatility, NULL handling, binary strings, errors, threads and the registry
are as above, and the `RegisteredFunction` it returns, or `ChdbFunctions.dropScalarFunction`,
drops it.

## What is not supported

- Aggregate and table functions: the engine's C ABI registers scalar functions only.
- Overloading a name by argument types, and variadic functions: a name has one signature.
- A Java function registered for an older engine: v26.11.2-rc.3 is the first with the ABI.

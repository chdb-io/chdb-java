# Engine findings from building the V1 binding

Facts about `chdb-core` that this binding had to work around, each one first observed on macOS
arm64 while implementing work-plan phases 0–8 against what was then the pinned baseline,
**v26.7.0**. They are recorded here because every one of them is a decision the driver's code
depends on, and because several belong upstream rather than in a Java driver.

The baseline has since moved eight times. First to **v26.7.2-rc.2** (issue #8, for
`chdb_shutdown()`), and four of these entries changed with it rather than being carried over:

- **§2 was wrong about who was at fault** and is rewritten. The released header was always
  correct; the stale version constant came from this repository vendoring the source tree's
  copy instead of the tarball's.
- **§5 is now half fixed upstream.** An invalid *value* for a known setting fails the connect,
  as documented. An unrecognized setting *name* is still accepted and ignored.
- **§6 no longer applies to the baseline**: both optional symbols are exported now.
- **§9 is new**, from measuring what `chdb_shutdown()` does and does not do.
- **§10 and §11 are new**, from measuring which statements the streaming entry points accept,
  and what a query timeout can actually interrupt. Re-measured after this driver moved off
  Arrow: `chdb_stream_query` refuses `SHOW` and `DESCRIBE` exactly as
  `chdb_stream_query_arrow` does, so §10 is about streaming and not about Arrow.

Then to **v26.7.3**, the first stable release pinned since the RC baseline — v26.7.0 was
stable too — which closed the oldest entry here:

- **§1 and §1a are fixed upstream.** chdb-core #224 stopped chDB resetting handlers it did not
  install, which closes both the original complaint and the concurrency window reported as
  chdb-core #221 and tracked here as issue #14. The shim's guard now reports nothing to
  repair, and `measure` reports zero. §2's table also gained a third column, because the
  release re-demonstrated the vendoring rule it records.

Then to **v26.11.0-rc.1**, a chdb-core pre-release on the ClickHouse 26.11 baseline, pinned to
validate it ahead of the stable v26.11.1. Nothing here changed status with it, but two entries
gained a row:

- **§2's table gained a fourth column**: the in-tree constant at the tag says `26.11.0-dev`.
- **§9 gained a note** on `chdb_shutdown()` after `MergeTree` use, which this engine now
  reports on stderr where v26.7.3 refused silently.

Then to **v26.11.0-rc.2**, the same baseline plus chdb-core #312:

- **§2's table gained a fifth column**, and the in-tree constant still says `26.11.0-dev`.
- **§9's `MergeTree` note is fixed upstream**: `chdb_shutdown()` returns 0 after `MergeTree`
  use once every connection is closed, and it now stops jemalloc's background threads too.

Then, by way of v26.11.0-rc.3 and the stable v26.11.1, to **v26.11.2-rc.3**, a pre-release
pinned for the scalar function ABI (chdb-core #352):

- **§2's table gained a sixth column**: at the tag the in-tree constant reads `26.11.1`, one
  release behind the tarball again.
- **§6 gained two symbols**: `chdb_create_scalar_function` and `chdb_drop_scalar_function` are
  optional the same way, for Java scalar functions.

Then to **v26.12.1-rc.1**, a pre-release on the ClickHouse 26.12 baseline and the first one with an
asset for Windows (chdb-core #396):

- **§2's table gained a seventh column**: at the tag the in-tree constant reads `26.12.0`.
- **v26.12.0 was skipped.** It sent no header for a streamed query without rows, so the driver
  could not read an empty result. chdb-core #398 fixes that in v26.12.1-rc.1.

The rest still hold on the new engine, and the tests named against each are what demonstrates
that — they run in `mvn verify` against whichever engine is pinned.

Reproduce any of them with `mvn verify` — each has a test named below.

---

## 1. Opting out of chDB's signal handlers resets the JVM's

**Severity: would crash any embedding JVM. Was worked around here; fixed upstream in v26.7.3
by chdb-core #224.**

**Resolved on the current baseline.** The code and measurements below describe v26.7.2-rc.2 and
earlier, and are kept because they are what made the case. On v26.7.3 the reset is no longer
unconditional: `chdb_reset_signal_handlers()` touches only signals chDB installed a handler
for, which the v26.7.3 header now states as the contract. The observable change is that the
shim's guard has nothing left to repair —
`SignalHandlerIT.protectHostSignalHandlers()` reports the list of signals chDB reset and the
shim put back as **empty** on v26.7.3, where on v26.7.2-rc.2 it reported `SIGSEGV, SIGILL,
SIGBUS, SIGFPE, SIGTSTP`. The `SignalGuard` stays anyway: it is what keeps the driver correct
if the loader is pointed at an older `libchdb`, and an empty report is only meaningful because
something is still watching.

`chdb_set_signal_handlers_enabled(0)` does two things, and the second is not implied by its
name:

```cpp
// programs/local/chdb.cpp
void chdb_set_signal_handlers_enabled(int enabled)
{
    HandledSignals::disable_signal_handlers.store(!enabled, std::memory_order_relaxed);
    if (!enabled)
        chdb_reset_signal_handlers();          // <-- resets to SIG_DFL
}

void chdb_reset_signal_handlers(void)
{
    static constexpr int deadly_signals[] = {SIGABRT, SIGSEGV, SIGILL, SIGBUS,
                                             SIGSYS, SIGFPE, SIGTSTP, SIGTRAP};
    ...
    for (int sig : deadly_signals)
        sigaction(sig, &sa, nullptr);          // sa.sa_handler = SIG_DFL
}
```

The reset is unconditional: it does not ask whether chDB installed the incumbent handler.
HotSpot's SIGSEGV, SIGBUS, SIGILL and SIGFPE handlers are load-bearing — implicit null checks,
stack banging and safepoint polling all run through them — so a JVM that opts out of chDB's
handlers loses the ability to service its own null dereference. The crash that follows names
neither chDB nor the opt-out.

Measured on v26.7.2-rc.2, `protectHostSignalHandlers()` reported the shim restoring:

```
SIGSEGV, SIGILL, SIGBUS, SIGFPE, SIGTSTP
```

SIGABRT, SIGSYS and SIGTRAP are absent only because HotSpot leaves them at `SIG_DFL`, so the
reset does not change them. Running the same JVM under a sanitizer confirms it: the sanitizer
runtime installs handlers for those three, and the guard then reports all seven.

Two further details that shape the workaround:

- `chdb_connect()` re-runs the reset whenever the opt-out flag is set — twice, on the inner and
  outer connect paths (`chdb.cpp` lines 237 and 550). So the connect path needs the same
  protection as the opt-out call.
- The reset runs on *every* `chdb_set_signal_handlers_enabled(0)` call. The already-set flag
  does not short-circuit it, so the guard is load-bearing on every call rather than only the
  first.

**Workaround:** `chdb-jni/src/chdb_jni_signals.cpp` brackets both call sites with a
`SignalGuard` that snapshots every guarded signal's `sigaction`, makes the call, and restores
whatever changed, under a process-wide lock.

### 1a. The workaround cannot be made correct under concurrency

**Severity: was killing the JVM, intermittently, with no crash report, and could not be worked
around from outside the engine. Fixed upstream in v26.7.3 by chdb-core #224.** This is issue
#14, reported upstream as chdb-core #221.

**Resolved on the current baseline.** Everything below describes v26.7.2-rc.2 and earlier and
is kept because it is the measurement that made the case upstream. On v26.7.3 the window is
gone: `scripts/run-signal-window-test.sh measure` reports `hostHandlersAtSigDfl=0` on every
run, against 688, 613 and 724 on v26.7.2-rc.2, and `stress` — which killed the JVM in 8 of 8
runs before — survives 6 of 6. The fix is the second of the two options this entry proposed:
`chdb_connect()` no longer resets a handler the embedding process owns, so its two reset
branches cannot disturb HotSpot's. The shim's `SignalGuard` stays, because it is what keeps the
driver correct on any older engine a user might point it at, and because the guard is what
proves the window is closed rather than merely unobserved.

Signal dispositions are process-wide, so "snapshot, call, restore" is not atomic with respect
to the *other* threads in the JVM. The lock `SignalGuard` holds serialises guard against guard;
it does nothing about the eight application threads a connection pool has running Java code.
Between `chdb_reset_signal_handlers()` inside `chdb_connect()` and the shim's restore, the
whole process has `SIGSEGV` at `SIG_DFL` — and any thread that takes one of HotSpot's
recoverable SIGSEGVs in that window is killed by the kernel.

Worse, it is killed **silently**: HotSpot writes `hs_err_pid*.log` from its own SIGSEGV
handler, which is the handler that was just removed. So the failure mode is a bare exit 139
with no crash report, no matter what `-XX:ErrorFile` is set to. That is precisely what #14
observed, and why waiting for a stack there was never going to work.

Measured with an observer thread sampling `signalDispositions()` while another thread opens and
closes 200 connections (`scripts/run-signal-window-test.sh measure`):

| platform | JVM | observations of a host handler at `SIG_DFL` | samples |
|---|---|---|---|
| macOS arm64 | HotSpot 11.0.25 | 648–803 | ~365,000 |
| linux-aarch64 | Red Hat 11.0.25 | 1,116–1,161 | ~490,000 |

About 0.2% of wall clock, a few microseconds per connect. Small, but it is hit: eight threads
opening connections alongside eight threads generating stack-guard SIGSEGVs
(`scripts/run-signal-window-test.sh stress`) killed the JVM in **8 of 8 runs on macOS arm64
(exit 138, SIGBUS) and 4 of 4 on linux-aarch64 (exit 139, SIGSEGV)**, with no `hs_err` file in
any of them.

Leaving the opt-out unset is not an escape. With the flag clear, the engine installs its own
deadly-signal handlers during connect instead, and the same observer sees them in place for
331,296 of 557,194 samples — roughly 60% of every connect, three orders of magnitude more
exposure — where they turn a SIGSEGV HotSpot would have recovered from into a fatal engine
crash. The opt-out is the lesser hazard, which is why the driver keeps it.

All the driver can do is reduce the number of windows, and it has: the opt-out is now made once
per process rather than once per `Connection.open()`, which took the macOS figure from 233–260
down to 179–184 over the same 200 connects. The window inside `chdb_connect()` is upstream's.

**What removed it:** this entry proposed two fixes — an API to set the opt-out flag without
resetting the incumbent handlers, or `chdb_connect()` no longer resetting handlers even when
the flag is set, on the grounds that the flag's documented purpose is to suppress *future
installs* and re-resetting on every connect is not needed for that. chdb-core #224 took the
second, and the v26.7.3 header now documents the contract to match: while the opt-out is in
force "no chDB entry point changes the disposition of any signal", and
`chdb_reset_signal_handlers()` touches "only signals chDB installed a handler for".

**Tests:** `SignalHandlerIT` — including `jvmStillOwnsSegv`, which triggers a real
NullPointerException after connecting, and would terminate the JVM if the guard regressed, and
`concurrentConnectsNeverExposeAChdbHandler`, which is the only case that watches the
dispositions from a *different* thread than the one making the call. `scripts/run-signal-window-test.sh`
is the standalone reproducer; its `measure` count reaching zero is how the upstream fix was
verified, and re-running it on a new baseline is how a regression would be caught.

---

### What #224 left behind, and why it does not reach this driver

`chdb_reset_signal_handlers()` now walks `HandledSignals::handled_signals` rather than a fixed
list of eight deadly signals, so it only touches signals chDB installed a handler for, and it
returns before touching anything when chDB installed none. What that record holds is signal
*numbers*, not the disposition each signal had before chDB replaced it — so the reset hands back
`SIG_DFL` rather than the host's previous handler, and it does not check whether the handler
currently installed is still chDB's. A host that lets chDB install its handlers and then installs
its own over one of them gets `SIG_DFL` back, not what it had.

That is narrower than the finding above and it cannot reach this driver: the loader calls
`chdb_set_signal_handlers_enabled(0)` before the first connect, so `handled_signals` is empty and
the loop walks nothing. Measured on v26.7.3 — `SignalHandlerIT` reports the reset set as `[]`, and
`scripts/run-signal-window-test.sh measure` reports zero exposures over ~334,000 samples per run.
Recorded because it is what remains of the gap between the contract `chdb.h` documents and what
the code can deliver, not because anything here depends on it.

## 2. `CHDB_VERSION` is stale in the source tree, correct in the release — the bug was ours

**Severity: none upstream, for anyone using a release. Was a wrong vendoring source here; now
fixed.**

This entry used to say the v26.7.0 header shipped `#define CHDB_VERSION "26.5.1-rc.3"` while
`chdb_version()` returned `26.7.0`, and blamed upstream for not bumping the constant. Moving
the baseline turned up the real cause, which is worth recording because the conclusion was
inverted.

`chdb.h` exists in two places and they do not agree:

| | v26.7.0 | v26.7.2-rc.2 | v26.7.3 | v26.11.0-rc.1 | v26.11.0-rc.2 | v26.11.2-rc.3 | v26.12.1-rc.1 |
|---|---|---|---|---|---|---|---|
| `programs/local/chdb.h` at the git tag | `26.5.1-rc.3` | `26.7.2` | `26.7.2` | `26.11.0-dev` | `26.11.0-dev` | `26.11.1` | `26.12.0` |
| `chdb.h` inside the release tarball | `26.7.0` | `26.7.2-rc.2` | `26.7.3` | `26.11.0-rc.1` | `26.11.0-rc.2` | `26.11.2-rc.3` | `26.12.1-rc.1` |
| `chdb_version()` from that tarball's library | `26.7.0` | `26.7.2-rc.2` | `26.7.3` | `26.11.0-rc.1` | `26.11.0-rc.2` | `26.11.2-rc.3` | `26.12.1-rc.1` |

Seven releases, seven disagreements, and the v26.7.3 column is the cleanest demonstration yet:
the in-tree constant did not move at all between v26.7.2-rc.2 and v26.7.3, so a header vendored
from the git tag would have declared `26.7.2` for an engine whose `chdb_version()` returns
`26.7.3` — a mismatch the loader refuses. Vendoring from the tarball is therefore not a
tidiness preference but the only source that is ever right.

The release build stamps the constant, and the released artifact has always been right. What
was wrong was this repository's vendored copy: it was byte-identical to the *source tree* at
tag v26.7.0, stale constant included, rather than to the header inside the release tarball.

**Consequence for this binding:** `chdb-jni/include/chdb.h` is now taken from the release
tarball, which is the artifact this binding is built beside and ships against, and
`shim.built.against.engine.header` reads `26.12.1-rc.1` in this development branch. The rule is recorded in
`chdb-jni/CMakeLists.txt` where the vendored header is included: copy it from the tarball, not
from the source tree, and do not edit it — its value is being byte-identical to what upstream
shipped, which is what makes the next comparison able to detect drift. This finding was made
exactly that way.

**What is left for upstream, and it is minor:** the in-tree constant is stale between releases,
so anyone building chdb-core from a checkout gets a header that misreports its own version.
Deriving it at configure time as well as at release time would close that.

**Unchanged decision:** the loader still compares `chdb_version()` against
`CHDB_JNI_EXPECTED_ENGINE_VERSION` from `scripts/engine.properties`, and still treats the
header's constant as build provenance only. A constant compiled into the shim cannot describe
the library that was actually loaded, however correct it is.

---

## 3. `--path=:memory:` creates a directory called `:memory:`

**Severity: silently turns an in-memory database into an on-disk one. Worked around.**

`chdb.h` documents `:memory:` as the default when no path is given. It is not, however,
recognized in the `--path` argument: the engine takes the string as a directory name and
creates `./:memory:/{data,metadata,store}` in the process's working directory. The "in-memory"
database is then on disk and outlives the JVM — two consecutive JVMs see each other's tables.

chdb-core's own ADBC driver has the same note:

```cpp
// programs/local/chdb-adbc.cpp:1009
/// ":memory:" is the engine default and must NOT be passed as --path:
if (db->path != ":memory:")
```

**Workaround:** `ChdbUrl.toConnectArguments()` omits `--path` entirely for `:memory:`.

**Suggested upstream fix:** recognize `:memory:` in `--path` and treat it as the default, so
that passing the documented value of a documented default is not a trap.

**Tests:** `StoragePathIT.memoryDoesNotPersist` asserts no `:memory:` directory appears;
`ChdbUrlTest.memoryOmitsPathArgument` pins the argument vector.

---

## 4. Bound parameter values are escaped text, not opaque bytes

**Severity: silent data corruption and spurious query failures. Worked around; the contract is
undocumented.**

`chdb_query_with_params_n` reads each value with `deserializeTextEscaped` and requires the
whole value to be consumed:

```cpp
// src/Interpreters/ReplaceQueryParameterVisitor.cpp
ReadBufferFromString read_buffer{value};
serialization->deserializeTextEscaped(temp_column, read_buffer, format_settings);
if (!read_buffer.eof())
    throw Exception(BAD_QUERY_PARAMETER, "Value {} cannot be parsed as {} ...");
```

That is TSV field syntax, which is not what "the engine resolves the type from the
`{name:Type}` placeholder" in the header's documentation leads a caller to expect. Three
observable consequences:

| Value bound | Arrives as | Why |
|---|---|---|
| `\'; DROP TABLE t; --` | `'; DROP TABLE t; --` | `\'` is an escape sequence; the backslash is consumed |
| `line1\nline2` (real newline) | error 457, `BAD_QUERY_PARAMETER` | a raw newline ends the TSV field, so the value "isn't parsed completely" |
| `NULL` intended as SQL NULL | the four characters `NULL` | `\N` is the NULL marker, and only under a nullable placeholder type |

None of these is an injection: the value never enters the statement text, so the worst case is
a wrong *value*, never a changed statement. But a driver that passes values through verbatim
corrupts every value containing a backslash and fails every value containing a newline or tab.

**Workaround:** `TextEscape` encodes values into escaped-text form, and `SqlParameterLexer`
renders the placeholder as `Nullable(String)` for a parameter bound to NULL so `\N` is read as
NULL rather than as the letter `N`. Because that depends on which parameters are null, the
statement text is assembled per execution rather than once at prepare time.

**Suggested upstream documentation:** state the escaping contract on
`chdb_query_with_params{,_n}`, and say that NULL requires both `\N` and a nullable placeholder
type. A length-carrying binary-safe binding API would remove the need for escaping altogether,
and would let a `String` parameter hold an arbitrary byte sequence — which the `_n` suffix
currently implies but does not deliver.

**Tests:** `PreparedStatementIT.injectionAttemptsAreData`, `.awkwardBytesSurvive`,
`.setNull`, `.setObjectNull`.

---

## 5. Invalid setting *values* now fail the connection; unknown *names* still do not

**Severity: half fixed upstream between v26.7.0 and v26.7.2-rc.2. The remaining half is a
silent typo, documented rather than worked around.**

`chdb.h` says of `chdb_connect`:

> An invalid value for a known setting fails the connection.

On v26.7.0 it did not. On v26.7.2-rc.2 it does. Measured through the driver, one connection
per URL:

| connection | v26.7.0 | v26.7.2-rc.2 |
|---|---|---|
| `?max_threads=4` | connects, `max_threads=4` | connects, `max_threads=4` |
| `?max_threads=not-a-number` | connects, setting ignored | **connect fails** |
| `?max_threads=-5` | connects, setting ignored | **connect fails** |
| `?max_memory_usage=abc` | connects, setting ignored | **connect fails** |
| `?no_such_setting_at_all=1` | connects, ignored | connects, ignored |

So an invalid value is now reported, as documented. An unrecognized setting *name* is still
accepted and silently dropped, which is the more common typo of the two: `max_thread=4` or
`max_memmory_usage=...` gives a working connection with the setting absent.

**Consequence for this binding:** the driver forwards unrecognized URL properties to the engine
as `--key=value` and cannot tell a setting name from a misspelling, so it still cannot catch
that case. Two things follow from the half that changed. The connect-failure diagnostic in
`chdb_jni.cpp` now leads with "a setting below has a value the engine rejects", because
`chdb_connect()` returns NULL with no message and the previous list named only storage-path
causes — a user passing `--max_threads=not-a-number` was told to check disk space.
`docs/unsupported.md` and `docs/native-loading.md` say which half is caught and which is not,
and recommend `SELECT value FROM system.settings WHERE name = '...'` for the half that is not.

**Suggested upstream fix:** fail, or at least warn, on a setting name the engine does not
recognize. Validating values without validating names catches the rarer mistake.

---

## 6. `chdb_classify_query_n` and `chdb_shutdown` arrived in v26.7.2-rc.2

**Severity: expected; still handled as optional symbols.**

Neither is in v26.7.0 or v26.7.1-rc.1. Both are in v26.7.2-rc.2, in v26.7.3, in v26.11.0-rc.1,
in v26.11.0-rc.2, in v26.11.2-rc.3 — exported by all four of its platform libraries, read with
`llvm-nm` from the four release tarballs — and in the pinned v26.12.1-rc.1.
Checked in the release library rather than in the source's export list, because the two are not
the same claim:

```
$ nm -gU libchdb.so | grep -E ' _chdb_(classify_query_n|shutdown)$'
0000000005a94ec0 T _chdb_classify_query_n
0000000005a94fc0 T _chdb_shutdown
```

On v26.7.0 and v26.7.1-rc.1 the same command prints nothing, and neither name appears in
`chdb/libchdb_export_macos.txt`, `chdb/libchdb_export.map` or `programs/local/chdb.h` at either
tag — which is worth stating because the driver's own comments claimed v26.7.1-rc.1 for a
while.

This is what work plan §5.1's split between required and optional symbols is for. The required
set — the 18 entry points `chdb_jni.cpp` calls directly — is checked by the linker at build time
and re-checked by the loader at startup. These two are resolved with `dlsym(RTLD_DEFAULT)` in
`chdb_optional_api.cpp`, and they stay there now that the baseline has them, because the
loader can be pointed at another `libchdb` of the same version and an absent symbol has to
degrade rather than fail the load:

- no classifier: `StatementShape` falls back to a leading-keyword scan to decide whether a
  statement has a result set to stream;
- no `chdb_shutdown`: `ChdbNative.shutdown()` returns 2, and the engine threads are reaped by
  process exit as they always were.

The scalar function ABI, `chdb_create_scalar_function` and `chdb_drop_scalar_function`, arrived
in v26.11.2-rc.3 -- v26.11.1 exports 62 `chdb_*` symbols, v26.11.2-rc.3 the same 62 and these
two, on all four platforms -- and is resolved the same way, for the same reason:

- no scalar function ABI: `ChdbFunctions.isScalarFunctionSupported()` is false, and registering
  a function throws an `SQLFeatureNotSupportedException` naming the release that has it. The
  loader still loads the engine, and everything else runs. Measured by pointing the loader at
  the v26.11.1 release library with `-Dchdb.skipEngineVersionCheck=true`.

`chdb_shutdown()` turned out to be narrower than issue #8 assumed — see §9.

---

## 7. `UUID` and `FixedString(16)` are indistinguishable in Arrow output

**Severity: cosmetic, lossless. No longer reaches this driver, but the finding stands.**

**Update.** This driver reads `RowBinaryWithNamesAndTypes` now, whose header names the type, so
it no longer has to guess. The ambiguity is still there in the engine's Arrow output and still
affects anything reading it — the ADBC driver, and any consumer of
`chdb_stream_query_arrow` — so the suggested fix below is unchanged. Worth adding that the
collision is wider than this section first described: `Int128`, `UInt128` and `IPv6` are also
exported as `w:16`, so a reader guessing UUID is right for one of five.

The engine's Arrow converter exports both as `w:16` (fixed-size binary of 16 bytes). The public
`chdb_arrow_options` struct has no knob to change that — the internal
`chdb_query_arrow_with_settings_n` used by the ADBC driver takes an
`outputUuidAsFixedByteArray` flag, but it is not on the public API.

A reader of the Arrow output has to pick one meaning for `w:16`. This driver reported UUID while
it read Arrow, because a UUID column is far more common than a 16-byte `FixedString`. That was
the best available guess and it was wrong for four of the five types that share the encoding,
which is part of why the driver stopped guessing.

**Suggested upstream fix:** expose `output_uuid_as_fixed_byte_array` on `chdb_arrow_options`,
so a caller can ask for UUIDs as text and remove the ambiguity.

**Documented in:** `docs/type-mapping.md`.

---

## 8. The released libchdb cannot run under AddressSanitizer

**Severity: blocks a release gate as written. Worked around by splitting the coverage; the
remaining half needs upstream.**

Work plan section 5.11 asks for ASan, LSan and UBSan runs. ASan replaces `malloc` for the whole
process, and a preloaded ASan in a JVM that loads the released `libchdb` crashes before the
suite finishes:

| JIT | Crash site |
|---|---|
| default | `libjvm.dylib` — `IndexSet::initialize`, inside HotSpot's C2 register allocator |
| `-Xint` | `libchdb.so+0x5801074` |

Neither the release engine nor HotSpot is ASan-clean, and `-XX:TieredStopAtLevel=1` does not
help — it only moves the crash from the JIT into the engine. There is no ASan option that
disables allocator interception, so this is not a configuration problem.

The plan already anticipates the answer: it asks for a run against "a full chDB sanitizer
build", and chdb-core does not publish one.

**What is covered instead:**

- **UBSan over the whole JDBC suite**, in a real JVM against the real engine. UBSan instruments
  arithmetic and casts rather than intercepting allocation, so it coexists with both. 90 tests,
  zero reports.
- **ASan + UBSan over `chdb_jni_test`**, a JVM-free and engine-free harness for the shim's
  standalone logic: Arrow format parsing, the handle registry, the signal guard. 197 checks,
  zero reports — and it found five real parser defects on its first run, listed below.

**What would close the gap:** a sanitizer build of chdb-core published as a release asset, or
buildable by a documented target. Then `scripts/run-sanitizer-tests.sh <platform>
address,undefined` would run the JDBC suite too rather than skipping it with an explanation.

### A related trap, for anyone running a JVM under any sanitizer

A sanitizer installs handlers for SIGSEGV, SIGBUS, SIGILL and SIGFPE, and HotSpot needs all
four. Without `handle_segv=0:handle_sigbus=0:handle_sigfpe=0:handle_sigill=0`, the JVM's
ordinary recovery from an implicit null check is reported as a fatal `DEADLYSIGNAL` — the same
conflict as finding §1, arriving from the other direction. Observed on the first UBSan run,
against `SignalHandlerIT.jvmStillOwnsSegv`.

And on macOS the preload has to be exported by the shell that execs `java`: dyld drops `DYLD_*`
from an environment handed to a hardened binary, so a surefire fork receives `LD_PRELOAD` and
`ASAN_OPTIONS` but not `DYLD_INSERT_LIBRARIES`, and ASan then loads by `dlopen` and aborts.

### What CI found in the guard itself

Worth recording because it is the shape of bug local testing structurally cannot reach.

On Linux the signal guard reported four signals -- SIGABRT, SIGSYS, SIGTSTP, SIGTRAP -- as
clobbered-and-restored on every call, and `SignalHandlerIT.optOutRestoresHostHandlers` failed
because the before/after dispositions never matched. The handler was `SIG_DFL` in both
snapshots. Only the flags differed:

```
before:  SIGABRT=SIG_DFL flags=0x0
after:   SIGABRT=SIG_DFL flags=0x4000000
```

`0x04000000` is `SA_RESTORER`, which glibc sets on every `sigaction()` it performs to name the
trampoline a handler returns through. chDB's reset sets `SIG_DFL` over `SIG_DFL` and the flag
appears; the guard's restore goes through glibc too and sets it again, so the difference could
never be removed. The disposition was behaviourally identical throughout -- with `SIG_DFL`
there is no handler and so no trampoline.

The comparison and the report now mask flags a caller cannot control. macOS has no such flag,
so the whole local suite passed; and it surfaced under the sanitizer job rather than the plain
Linux job only because the JUnit console launcher orders test methods differently from
surefire, which let this test run before anything else had already set the flag.

### A packaging defect the runner change exposed

Unrelated to the engine, but found while moving CI off the scarce `macos-13` runners and worth
recording in the same place.

The shim had no `CMAKE_OSX_DEPLOYMENT_TARGET`, so its minimum macOS followed the build
machine's SDK. Built locally it wanted **macOS 26**, sitting next to an engine that runs on
**macOS 11**:

```
shim:   minos 26.0
engine: minos 11.0
```

A package built that way loads for nobody below the builder's OS, and moving CI to a newer
runner image would have raised the bar further without anything failing. The target is now
pinned to what chdb-core's own wheel tags declare -- 11.0 for arm64, 10.15 for x86_64 -- and
`build-native.sh` fails the build if the shim ever ends up demanding a newer macOS than the
engine beside it.

### What the harness found

Five formats the shim's parser accepted and the Java parser refused: `d:9`, `d:`, `d:a,b`,
`ts`, `tsX:UTC`. The shim's parser decides how many bytes of each Arrow buffer Java may see and
the Java parser decides what the bytes mean, so the two disagreeing is a latent inconsistency
even where it happens to be harmless. The cause was `std::atoi`, which returns 0 for
non-numeric input, and an unconditional 8-byte width for anything starting `ts`. Both parsers
are now pinned to the same table, in `ArrowFieldTypeTest.unsupportedFormats` and
`chdb_jni_test.cpp`.

---

## 9. `chdb_shutdown()` cannot make an unclean exit clean

**Severity: the exit-time abort with a stream open was the driver's own, and is fixed in the
shim. Exiting with a query still running is not reachable from the driver; needs either an
upstream change or an accepted limitation.**

Issue #8 moved the baseline to v26.7.2-rc.2 to get `chdb_shutdown()`, on the expectation that
it would replace the driver's shutdown hook. It cannot, and measuring it says why. The header
is explicit about the reason:

> Close every connection and destroy every result first. While a connection is still open this
> does nothing and returns `CHDBError`, because tearing the engine down under a live connection
> would leave it dangling.

So it is not a teardown a host can call on the way out — it is a teardown a host can call once
it has already done the hard part. Measured on macOS arm64, a JVM that leaks a streaming
`ResultSet` and falls off the end of `main` with the driver's hook off:

| what the process does before exiting | `chdb_shutdown()` returns | exit |
|---|---|---|
| nothing | — | 134 |
| calls it with the connection still open | 1 (`CHDBError`) | 134 |
| closes the connection, then calls it | 0 | 0 |

The third row is what the driver's hook now does: drain the connection registry, then call it.
The second row is why the registry could not be deleted.

**The 134 in the first two rows was the shim's doing, at least on Linux x86_64**, where the
same exit is a SIGSEGV rather than the libc++ assertion. gdb puts it in `chdb_close_conn()`,
called from the shim's own `HandleRegistry` destructor inside `exit()`. The registry was a
function-local static, constructed at the first connect, so its destructor ran after the
statics the engine constructs during the first query were already destroyed — and it closed
every handle still registered, the leaked stream and its connection included. The same
sequence in plain C reproduces it: register an exit handler that destroys the stream and closes
the connection, then start a streaming query and fetch one chunk, and the process dies with
SIGSEGV on every run (v26.11.0-rc.1 and rc.2); register the handler after the query, or leave
the handles open, and it exits 0. The registry is never destroyed now, so with the hook off the
leaked handles are left to the engine's exit teardown: 20 of 20 runs exit 0 on v26.11.0-rc.2,
against 20 of 20 crashes before, and `ProcessLifecycleIT.hookCanBeDisabled` asserts the clean
exit on every platform CI runs. The hook is kept, because closing the connections is still what
lets `chdb_shutdown()` join the engine's threads.

Through v26.11.0-rc.1 the third row held only while no `MergeTree` table had been used.
Measured on Linux x86_64 through the C API alone — connect, create a `MergeTree` table, insert,
close the connection, call `chdb_shutdown()` — it returned 1 (`CHDBError`) on both v26.7.3 and
v26.11.0-rc.1, with every connection closed. v26.7.3 refused silently; v26.11.0-rc.1 said why
on stderr:

```
chDB global pool shutdown refused: active jobs now=5; live local pool workers=[MergeTreeBackgroundExecutorThreadsx5]
chDB shutdown failed: global thread pool did not become idle
```

So a JVM that used a `MergeTree` table printed those two lines when the driver's hook ran. The
exit code did not change — the hook ignores the result, as it always has — and the same
`Memory` or `numbers()` workload returned 0 on both engines.

**Fixed in v26.11.0-rc.2** by chdb-core #312, which destroys the `MergeTree` background
executors on shutdown: the same sequence returns 0 and prints nothing, and
`ProcessLifecycleIT.chdbShutdownSucceedsAfterMergeTree` asserts it. The same release stops
jemalloc's background threads in `chdb_shutdown()`, so the ordering the call is kept for below
now covers every engine thread. Measured on Linux x86_64 by listing the JVM's threads after a
successful call: v26.11.0-rc.1 left four unnamed engine threads running, v26.11.0-rc.2 leaves
none; after `MergeTree` use rc.1 refused and left all of them.

What the call buys, measured, is nothing an exit code can see: every shape tried came out
identical with and without it, six runs each. It is kept because the ordering it guarantees —
no engine thread alive when the host proceeds to its own native teardown — is real even where
no exit code reflects it, and because it is free once the connections are closed.

**A second finding fell out of the same measurement.** Closing a connection whose query is
still executing can itself trigger the abort. Four threads each running one long aggregate,
`main` returning while they are in flight:

| engine | driver hook | exit, over runs |
|---|---|---|
| 26.7.0 | on | 134, 134, 0 |
| 26.7.0 | off | 0, 0, 0 |
| 26.7.2-rc.2 | on (with or without `chdb_shutdown()`) | 134 × 12 |
| 26.7.2-rc.2 | off | 0 × 6 |

Both engines behave the same way, so this is not something the baseline move introduced, and
the `chdb_shutdown()` call makes no difference to it.

**And a third, from re-measuring the second for issue #22.** `chdb_close_conn()` on a
connection whose query is executing does not fail — it *blocks* until the query finishes. That
turns out to be the mechanism behind the second finding, and it also explains why the second
finding's rates looked absolute: this is a race, not a certainty.

Two threads on a two-billion-row aggregate, `main` returning while they are in flight, engine
26.7.2-rc.2 on macOS arm64:

The two abort messages are counted separately, because only the first is the driver's:

| driver | hook | `front()` on an empty vector | `mutex lock failed` |
|---|---|---|---|
| before #22 | on | **21 / 60** | 0 / 60 |
| before #22 | off | 0 / 60 | 0 / 60 |
| #22, counter only | on | 0 / 80 | 2 / 80 |
| #22, counter only | off | 0 / 80 | 3 / 80 |
| #22, with the claim | on | 0 / 80 | 1 / 80 |

**The materialized route carries the same hazard**, measured after #16 landed it. `DESC` over a
1.9 GB `JSONEachRow` file with `input_format_max_rows_to_read_for_schema_inference` raised takes
25.9 s inside `chdb_query_arrow_n`, which is long enough to still be running at exit — and it is
the only statement on that route that reads data rather than metadata (`CHECK TABLE` on a
30 M-row `MergeTree` is 87 ms, `EXPLAIN PLAN` and `EXPLAIN ESTIMATE` are 1–5 ms):

| driver | hook | `front()` on an empty vector |
|---|---|---|
| #16 merged, before #22 | on | **6 / 40** |
| #16 merged, before #22 | off | 0 / 20 |
| with #22 | on | 0 / 80 |

So the abort is a property of closing the connection, not of which entry point started the
statement. The driver's gate is taken before the route is decided, which is what covers all
three of `chdb_query_arrow_n`, the streaming open and `chdb_query_n` at once.

The first row is the hook causing the very assertion it exists to prevent. The runs that
survived it were not free either — the hook held the JVM open for the length of the query:
34.5 / 33.9 / 33.9 s for four threads on five billion rows, 79 s for a longer one, against
1.28 / 1.09 / 1.10 s of total process time once those connections are skipped. The drain's own
5 s budget cannot bound it, because the budget is checked between passes and a close already
under way is not interruptible. The worker threads also die with the shim's ownership guard —
`stream handle N does not belong to connection handle M` — their connection having been freed
underneath them, which is the state that aborts when nothing catches it.

So the driver's hook now skips a connection with a native statement-start call in flight and
closes everything else, and the `front()` abort is gone from this shape. It *claims* rather
than inspects: reading a per-connection counter and then closing would leave the same abort
reachable in the window between the two, so the hook and the application thread contend for one
compare-and-set — the hook skips the connection, or the statement is refused with SQLSTATE
`08003`. A lock would not do, because it would have to be held across the blocking
`chdb_close_conn()` and would then stall every application thread for the length of the query.

**The right-hand column is a different abort, and not the driver's.** A JVM halting with a
thread still inside the engine sometimes dies in C++ exit-time destructors instead. It appears
whether the hook runs or not, in bursts that track machine load — 40-run batches came out 2/40,
3/40 and 1/40 with several 0/40 batches in between, across configurations — so no shutdown hook
reaches it, and `-Dchdb.shutdownHook=false` does not avoid it. Nothing on the driver side can:
by the time `exit()` starts running destructors, the application's threads are beyond the reach
of a hook that has already returned.

The same load sensitivity produced one 87-minute stall of a forked test JVM, once, never
reproduced in eight further runs on the same JDK. The child had reached the end of `main` and
no query had finished, which rules out the hook having blocked on `chdb_close_conn()` — that
call returns only once the query it is waiting on completes. `ProcessLifecycleIT` now bounds
every fork it starts and says which of the two it was in the failure message.

**Suggested upstream fix:** a shutdown that does not require the caller to have closed
everything first — cancel and join whatever is running, since the process is going away
regardless — would let a host make its own exit safe without racing its own application
threads. Failing that, `chdb_close_conn()` on a connection with a query in flight should
cancel that query and return, rather than blocking on it or leaving the connection corrupt.
Either one would let the driver close everything, which is in turn what `chdb_shutdown()`
requires.

---

## 10. The streaming Arrow API refuses every non-`SELECT` read

**Severity: would have shipped a driver where `SHOW TABLES` fails. Worked around with a second
route; the parameter half still needs upstream.**

`chdb_stream_query_arrow_n` admits a statement only if it parses as an `ASTSelectWithUnionQuery`:

```cpp
// src/Client/ClientBase.cpp, ClientBase::processTextAsSingleQuery
else if (streaming_query_context->is_streaming_query && parsed_query->as<ASTSelectWithUnionQuery>())
    ...
else
    throw Exception(ErrorCodes::BAD_ARGUMENTS, "Streaming query is not supported for query: {}", full_query);
```

Every other row-returning statement is refused. First measured on v26.7.0 and re-measured
unchanged on v26.7.2-rc.2, macOS arm64: `SHOW TABLES`, `SHOW DATABASES`, `SHOW
CREATE TABLE`, `SHOW COLUMNS`, `SHOW SETTINGS`, `DESCRIBE`, `DESC`, `DESCRIBE (subquery)`,
`EXISTS TABLE`, `EXISTS DATABASE`, `CHECK TABLE` and all seven `EXPLAIN` forms — all with
`Code: 36 ... Streaming query is not supported`. So this did not move with the baseline.

`chdb_query_arrow_n` accepts all of them and exports the whole result through the same Arrow C
Data Interface, so nothing above the shim has to change. The driver therefore carries three
routes rather than two, and `StatementShape` decides which from the leading keyword; see
`NonStreamableResultsIT`.

### The classifier cannot make this decision, on this baseline or any yet

Worth stating plainly, because the obvious next step is to ask the engine instead of scanning
keywords, and it does not work. `chdb_classify_query_n` arrived in the baseline (§6) and is
authoritative about whether a statement has a result set — but it separates read from write,
not streamable from not. Measured on v26.7.2-rc.2, every statement in the list above returns
the same class as a plain `SELECT`, with no other field distinguishing them:

| statement | `chdb_query_class` | streaming door |
|---|---|---|
| `SELECT 1` | `READ_ONLY` | accepted |
| `WITH x AS (…) SELECT * FROM x` | `READ_ONLY` | accepted |
| `SHOW TABLES` / `SHOW DATABASES` / `SHOW CREATE TABLE` | `READ_ONLY` | **refused** |
| `DESCRIBE` / `DESC` / `DESCRIBE (subquery)` | `READ_ONLY` | **refused** |
| `EXPLAIN` (all seven forms) | `READ_ONLY` | **refused** |
| `EXISTS TABLE` / `EXISTS DATABASE` | `READ_ONLY` | **refused** |
| `CHECK TABLE` | `READ_ONLY` | **refused** |
| `INSERT` / `CREATE` / `DROP` / `OPTIMIZE` | `MUTATING` | refused |
| `WITH q AS (…) INSERT INTO t SELECT …` | `MUTATING` | refused |
| `SET` / `SYSTEM FLUSH LOGS` / `KILL QUERY` | `CONTROL` | refused |
| `TABLE t` | `UNKNOWN` | (parses as `SELECT TABLE AS t`) |

Routing on the classifier alone would put every `SHOW` back on the streaming door, which is
this finding. The keyword scan is therefore a long-term mechanism for the stream/materialize
half rather than a stopgap for a missing classifier — and it will stay one until the ABI can
say "this statement has a result set the streaming path will accept". The classifier does close
one gap: `WITH q AS (…) INSERT …` is reported `MUTATING`, so it now routes to `chdb_query_n`
and executes correctly instead of hitting the streaming refusal.

### An abandoned stream poisons the next materialized query

Also new, and load-bearing for the second route. Opening a streaming query and closing it
without cancelling leaves the engine in streaming mode for that connection, and the next
`chdb_query_arrow_n` on it fails with the *streaming* refusal even though it went through the
materialized entry point. Measured on v26.7.2-rc.2, driving the shim directly:

| what happened to the stream first | next `chdb_query_arrow_n("SHOW DATABASES")` |
|---|---|
| opened, closed with 0 batches read | `Code: 36 … Streaming query is not supported for query: SHOW DATABASES` |
| opened, 1 batch of many read, closed | same refusal |
| drained to the end, then closed | ok, 4 rows |
| cancelled, then closed | ok, 4 rows |

A following *streaming* query is unaffected, so the state is specific to the materialized
entry point. The driver does not hit this because `ChdbResultSet.close()` already cancels an
unexhausted stream — for the unrelated reason of not making the engine finish a query nobody
is reading — but the new route now depends on that cancel for correctness, which is not
obvious from either side. `NonStreamableResultsIT.materializedStatementAfterAnAbandonedStream`
is what pins it.

**Suggested upstream fix:** `chdb_query_arrow_n` should not inherit a previous query's
streaming mode; a materialized call is a new query and should reset it.

Three more things are worth noting for upstream:

- **The refusal is raised before execution**, in `processTextAsSingleQuery` and ahead of
  `processParsedSingleQuery`. Confirmed by measurement on v26.7.0, where that statement still
  reached the streaming door: `WITH q AS (SELECT 2 AS v) INSERT INTO t SELECT v FROM q` is
  accepted by the parser, refused by the streaming door, and leaves the table untouched. That ordering is what would make a retry safe — but it is only observable
  through an error-message prefix, and this driver will not key a re-execution decision on
  one. A `chdb_state` or error code distinguishing "not streamable, nothing ran" from every
  other failure would let a client retry without guessing.
- **`chdb_query_arrow_n` still has no `_with_params_n` variant on the baseline.**
  `chdb_query_arrow_with_settings_n` takes a `NameToNameMap` of parameters but lives in
  `namespace CHDB` and is absent from `chdb/libchdb_export_macos.txt` and
  `chdb/libchdb_export.map`. Re-checked in the v26.7.2-rc.2 release library, where
  `nm -gU libchdb.so | grep _chdb_query_arrow` prints only `_chdb_query_arrow` and
  `_chdb_query_arrow_n`. So a non-streamable statement with server-side bindings has no entry
  point at all, and the driver reports that rather than interpolating the values into the SQL.
- **`chdb_query_arrow_n` executes a statement that has no result header, then reports an
  error.** Measured on v26.7.2-rc.2: handed `INSERT INTO w VALUES (42)` it returns
  `Missing result header for Arrow output` — and the row is in the table afterwards.
  `runMaterializedArrowQuery` calls `executeMaterializedQuery` before it checks
  `chunk_result->header`. Harmless for this driver, which never routes a write there, but it
  is the concrete reason a "retry the refused statement on the materialized door" fallback
  would have been unsafe rather than merely unprovable: the retry would both write the row and
  report a failure.

**Suggested upstream fix:** export a `chdb_query_arrow_with_params_n`, and give the streaming
initialisation a machine-readable "this statement is not streamable" state so a client can
route on it instead of on a keyword scan.

### The materialized route's peak is entirely engine-side

Worth recording separately, because it decides what a client can and cannot do about it.
`chdb_query_arrow_n` has already allocated the whole result by the time it returns: measured
RSS after the open, with not one row read, is +234 MB for a 108 MB result and +896 MB for an
864 MB one, and it does not move while the caller iterates. The streaming route grows by
48 KB–6.5 MB for the same queries. `chdb-arrow-output.cpp` shows why: `runMaterializedArrowQuery`
collects every chunk, converts all of them into one `arrow::Table`, and exports a
`TableBatchReader` over that — so the ClickHouse chunks and their Arrow copy are both live
before the function returns.

The consequence for any client is that a row cap applied on its side of the ABI is too late by
construction. What does work is the engine's own per-query accounting, which does cover this
path: under `SET max_memory_usage`, an oversized materialization fails in milliseconds with
`Code: 241` and leaves no handles behind (15/15 clean refusals under a 100 MB cap).

Two smaller observations from measuring it:

- **Settings passed in the connect argument vector were swallowed until v26.7.2-rc.2. Resolved
  by the baseline bump; nothing outstanding.** Given as `--max_memory_usage=…`,
  `--max_threads=…`, `--max_result_rows=…` or `--max_block_size=…`, `getSetting()` reported the
  default in every case on v26.7.0, while the same values via `SET` all took effect. Not
  specific to the Arrow routes and predated them.

  The cause is upstream's, not this driver's argument vector, which has the same
  `--key=value` shape chdb-core's own Python binding builds in `LocalChdb.cpp`
  (`build_clickhouse_args`). `EmbeddedServer` is a process-wide singleton that reads argv only
  when the first connection boots it, so per-connection settings were swallowed into its config
  layer without ever reaching a session context — chdb-core issue #191. Fixed by chdb-core
  commit `3231c03afca` (2026-08-24), which added `ChdbClient::applyCmdSettings`; that is 12 days
  after the v26.7.0 tag, which is why this repository sees it and bindings built on a later
  engine do not.

  Measured through JDBC on macOS arm64, same code and URL against both engines,
  `jdbc:chdb::memory:?max_threads=7&max_result_rows=13&max_block_size=4096`:

  | setting | v26.7.0 | v26.7.2-rc.2 |
  |---|---|---|
  | `max_threads` | `auto(18)` — ignored | `7` |
  | `max_result_rows` | `0` — ignored | `13` |
  | `max_block_size` | `65409` — ignored | `4096` |

  On the baseline all three also report `changed = 1` in `system.settings`, and the value is
  enforced rather than merely readable: a 100-row `SELECT` under `max_result_rows = 13` fails
  with `Code: 396. Limit for result exceeded`. So `ChdbUrl.toConnectArguments`'s promise that
  "every ClickHouse query setting [is] reachable from a JDBC URL" holds on the baseline, and
  `docs/memory.md` recommends the URL property again rather than `SET`. Related to finding 5
  above.
- **Errors on this path arrive wrapped two or three times**: `Code: 241. DB::Exception: Code:
  241. DB::Exception: Code: 241. DB::Exception: Query memory limit exceeded: …`, with the
  nesting depth varying between runs. Cosmetic — `ChdbExceptions` still extracts 241 from the
  first occurrence — but the message a user sees is worse than the streaming path's single
  wrap.

**Documented in:** `NonStreamableResultsIT`, `StatementShape`, `docs/memory.md`, issue #12.

---

## 11. Nothing can be cancelled until a query has returned a handle

**Severity: made `setQueryTimeout` silently ineffective for a whole class of statements. Worked
around; needs an upstream API to fix properly.**

Every cancel the C ABI exports takes a result or stream handle — `chdb_stream_cancel_query`,
`chdb_streaming_cancel_query`, `chdb_stream_cancel_insert` — and there is no connection-level
cancel. Re-checked in the v26.7.2-rc.2 release library: `nm -gU libchdb.so | grep -i cancel`
prints those three and nothing else. So the call that *produces* the handle cannot be interrupted: there is nothing to pass
to a cancel function while it runs.

How long that window is depends entirely on the statement:

| statement | where the time goes |
|---|---|
| `SELECT` that emits as it scans | milliseconds in the open, the rest in the fetches |
| full aggregate, `GROUP BY`, `ORDER BY` without `LIMIT` | **the whole query is in the open** — there is no first batch until the scan finishes |
| anything on the materialized Arrow route | **the whole statement is in the open** |

Measured on v26.7.0 before the driver handled it, and the ABI has not changed since:
`setQueryTimeout(1)` on `SELECT max(sipHash64(number)) FROM
numbers(2000000000)` returned a *working result set* after 12.65 seconds. The timer fired on schedule, found no handle to cancel, and did nothing — so the
caller got a late success rather than a timeout, which is worse than either a timeout or a
hang.

The driver now treats an expired timeout as a deadline once the open returns: it closes the
result set and raises `SQLTimeoutException` (SQLSTATE `57014`) naming why nothing was
interrupted. The work is still spent — that part cannot be fixed from a client — but
`setQueryTimeout` is no longer a setting that quietly does nothing. `Statement.cancel()` from
another thread during the same window is handled the same way.

**Suggested upstream fix:** a `chdb_cancel_query(chdb_connection)` that interrupts whatever the
connection is currently executing, so a client can act before a handle exists.

**Documented in:** `ChdbStatement.checkDeadlineSurvivedTheOpen`, `QueryTimeout`,
`StreamingLifecycleIT.queryTimeoutDuringTheOpen`,
`NonStreamableResultsIT.queryTimeoutOnTheMaterializedRoute`.

---

## Things that worked exactly as documented

Worth recording, because they carried the design:

- **Arrow C Data Interface ownership.** An `ArrowArray` from `get_next` is owned
  independently of the batch stream it came from, so the stream can be released immediately
  and the array kept — which is what makes one-batch-at-a-time streaming possible. The
  schema from `get_schema` likewise outlives its stream.
- **Eager first fetch for the schema.** `chdb_stream_query_arrow` produces no schema until a
  batch exists, and fetching the first batch at open both yields the schema and lets JDBC's
  `getMetaData()` answer before `next()`. chdb-core's ADBC driver does the same thing for the
  same reason.
- **`chdb_stream_fetch_result` idempotence past end of stream** behaves as documented, which
  is what lets `next()` be safely called after it has returned false.
- **Streaming memory.** 20 million rows read in a JVM with `-Xmx512m` grew RSS by 17 MB.
- **Multiple connections to one storage path** work, and see each other's committed writes.

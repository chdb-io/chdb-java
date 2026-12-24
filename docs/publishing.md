# Publishing runbook

Everything needed to publish `com.clickhouse.chdb` artifacts. The current RC is
`1.1.0-rc.1` on `maven.chdb.io`; the first stable release targets Maven Central after the
credentials, configuration and release-readiness gates are complete.

---

## Status

**Central preparation update (2026-11-18):** the Central configuration now selects only JDBC,
Arrow and the five native platform modules. `flatten-maven-plugin` generates standalone
consumer POMs during ordinary builds as well as releases, so neither the internal parent nor
BOM is published to Central. The RC workflow below retains its historical parent/BOM layout.
`scripts/check-consumer-poms.py` rejects unflattened or incomplete consumer metadata before
Central upload. `checksums=required` avoids optional SHA-256/SHA-512 sidecars; GPG signatures
remain required. The native libraries' embedded SHA-256 verification is unchanged.

The Central plugin is pinned to `0.12.0`. A workflow dry run executes `deploy` with
`-DskipUpload=true`, exercising staging without sending releases or snapshots to Central.
It does not validate the account token or replace Sonatype's server-side validation. CI
still stores native staging files and release metadata as GitHub Actions artifacts.
Actual uploads keep `autoPublish=false`; release bundles wait for manual Portal approval.
See `docs/release-readiness.md` for the current blockers and release-owner decisions.

| | |
|---|---|
| POM metadata Central requires | **done** — `<scm>`, `<developers>`, `<licenses>`, `<organization>`, `<issueManagement>` |
| Sources and javadoc jars | **done** — real ones for `chdb-jdbc` and `chdb-arrow`, empty ones for the native packages |
| GPG signing | **done and verified** — signs jar, sources, javadoc and pom |
| Publishing plugin | **done** — `central-publishing-maven-plugin`, `autoPublish=false` |
| Third-party licence inventory | **done** — generated from the engine, shipped in the package, drift-tested |
| `com.clickhouse.chdb` namespace | **confirmed in preceding Portal review** — Central upload not yet exercised |
| A way to stage all five platforms for one release | **done** — `.github/workflows/release.yml`, issue #15 |
| Public Maven RC repository | **implemented** — `.github/workflows/rc-release.yml` stages for `maven.chdb.io` |
| Proof that the artifacts work when consumed from a repository | **done, locally** — `scripts/verify-consumer.sh`, issue #10 |
| GPG key for the project | **not started** — needs a decision about whose key |
| Position on the LGPL components | **not started** — needs chdb-io |

---

## 1. The release profile

```bash
# Once, before any of the below: the shim compiles against javac -h output, and
# build-native.sh refuses to run without it.
mvn -pl chdb-jdbc compile

# On each platform's own machine, in one shared checkout:
scripts/build-native.sh macos-aarch64                     # on an Apple Silicon Mac
scripts/build-native.sh macos-x86_64                      # on an Intel Mac

# Linux, from either host. JAVA_HOME must be a *Linux* JDK: jni.h includes jni_md.h from an
# OS-named subdirectory, so a macOS JDK has include/darwin and the helper rejects it.
JAVA_HOME=/path/to/linux-jdk scripts/build-native-in-container.sh linux-x86_64-gnu
JAVA_HOME=/path/to/linux-jdk scripts/build-native-in-container.sh linux-aarch64-gnu

# Windows, in Git Bash
scripts/build-native.sh windows-x86_64

mvn versions:set -DnewVersion=1.1.0        # a release, not the -SNAPSHOT in the POM
mvn -Prelease deploy
```

**In practice, do not do this by hand.** `.github/workflows/release.yml` does all of it, one
platform per runner, and is the only way to get macOS x86_64 without an Intel Mac. The manual
sequence above is kept because it is what the workflow runs, and because reading it is how you
understand what the workflow is for. Section 6 is the running order; `docs/release-readiness.md`
is the checklist.

**Staging is not optional and Maven does not do it.** The two shared libraries are put into
`target/native/` by `scripts/build-native.sh`, and the native modules pick them up as a resource
directory. Run `mvn -Prelease deploy` on a clean checkout and each native module packages an
empty jar — which would then be published to Central, where nothing can be unpublished. The
release profile now fails the build rather than allowing that:

```
chdb-native-macos-x86_64 has not been staged: no .../macos/x86_64/libchdb.so.
Run scripts/build-native.sh macos-x86_64 on a macos-x86_64 machine first
```

It also refuses a package staged with `--local-engine`. That path skips the pinned checksum on
purpose, so nothing knows which engine it is, and the licence inventory this repository holds
describes the pinned release rather than that binary — `build-native.sh` therefore ships no
inventory for a local engine and stamps `engine.source=local` in the manifest, which the
release profile rejects.

**And no single machine can stage all five.** `build-native.sh` refuses to cross-build, on
purpose: a shim linked for another architecture fails at `System.load()` in a user's JVM rather
than at build time. Linux is covered from either host by the container helper — given a Linux
JDK to point `JAVA_HOME` at, which a macOS machine does not have lying around — but macOS
x86_64 needs an Intel Mac and Windows needs Windows. So assembling a release means either five
machines or a release workflow, and it is a workflow: `.github/workflows/release.yml` stages each
platform on its own runner, uploads `target/native/` as an artifact, and downloads all five into
one deploy job that runs `mvn -Prelease deploy`. That was issue #15.

Three things about it that are decisions rather than mechanics, recorded at length in the
workflow's own header and summarised here:

- **The version lives in git, not in the workflow.** A release is a commit that carries the
  release version in its POMs plus a tag on that commit. `versions:set` in CI would publish
  bytes that correspond to no commit, so `git show <tag>` could not tell you what went out.
  The workflow enforces this on **both** trigger paths: before anything is staged it looks up
  `v<POM version>` and refuses unless that tag exists and points at the commit being built. So
  `workflow_dispatch` with `channel=release` needs the tag as much as a tag push does — an
  earlier version of this workflow checked only the tag name in `github.ref_name`, which is a
  branch on a manual run, and a manual release could therefore deploy an untagged commit. A
  guarantee with a manual bypass is not one.
- **The same workflow publishes snapshots**, and that is the default for a manual run. It is
  the only way to move issue #10, and running the release path for every snapshot is what makes
  it already-tested when a release depends on it. The publishing plugin routes a `-SNAPSHOT`
  deploy to Central's snapshot repository rather than building a portal bundle, so
  `autoPublish` does not apply there.
- **The builds are not bit-identical, and the gap was measured rather than left open.** Two
  clean builds of the macos-aarch64 shim from the same source on the same machine differ in
  116 bytes of the same-length file: 16 bytes of `LC_UUID`, four bytes holding the per-object
  `N_OSO` debug-map timestamps, and ~96 bytes of ad-hoc code signature covering those. `__text`,
  `__cstring`, `__const` and `__data` are byte-identical, so the shim's content reproduces and
  only build metadata does not. Since the shim is ~130 KB of a ~326 MB package and the engine
  half *is* reproducible — pinned by SHA-256 in `scripts/engine.properties` and verified by
  `fetch-libchdb.sh` — chasing the remaining bytes would buy nothing a consumer can act on.
  What the workflow does instead is record what it shipped: every staged library's SHA-256 goes
  into the job summary and into `manifest.properties` inside the JAR.

The version matters too: `deploy` on the `-SNAPSHOT` currently in the POM publishes a
snapshot, which goes to a different place and is never validated or promoted. A Central release
bundle needs a non-`SNAPSHOT` version.

Nothing in the profile runs during an ordinary build, because signing prompts for a passphrase
and the publishing plugin talks to Sonatype. What it adds:

- `maven-gpg-plugin` at `verify`, with `--pinentry-mode loopback` so the passphrase can come
  from a CI secret rather than a terminal.
- `central-publishing-maven-plugin` with `autoPublish=false`. A release here spans seven
  library modules and hundreds of megabytes; it cannot be unpublished. A human
  confirming the bundle in the portal is worth
  the extra step, at least until several releases have gone out uneventfully.
- Sources and javadoc jars. `chdb-jdbc` and `chdb-arrow` produce real ones. The five native packages produce
  empty ones — Central requires both for every non-`pom` artifact, and a package whose whole
  content is two shared libraries has no Java to document. They are empty by construction
  rather than by accident: `maven-source-plugin` would emit nothing at all and the upload would
  be rejected for a missing file.

Verified end to end with a disposable key: `mvn -Prelease verify` produced
`chdb-jdbc-*.jar.asc`, `-sources.jar.asc`, `-javadoc.jar.asc` and `.pom.asc`.

Note it is `verify`, not `package` — the signing execution is bound to `verify`, and
`mvn package` silently produces no signatures.

## 2. The GPG key — self-service, but decide whose it is

```bash
gpg --full-generate-key            # RSA 4096, long or no expiry
gpg --list-secret-keys --keyid-format=long
gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
gpg --keyserver keys.openpgp.org  --send-keys <KEY_ID>
```

Central verifies signatures against a public keyserver, so the public half must be on at least
one; propagation takes a few minutes.

**The decision that is not technical:** whose key signs chdb-io's artifacts. A personal key
means releases stop when that person is unavailable and the key leaves with them. A project key
in the CI secret store is the usual answer for an organisation, at the cost of the key being
only as protected as the secret store.

For CI, two secrets — the ASCII-armoured private key and its passphrase:

```yaml
- run: echo "$GPG_PRIVATE_KEY" | gpg --batch --import
- run: mvn -Prelease deploy -Dgpg.passphrase="$GPG_PASSPHRASE"
```

Signing the first release from a laptop is fine and is the faster way to find out whether the
rest works.

## 3. The namespace — ClickHouse Central workspace

All RC and stable artifacts use the permanent `com.clickhouse.chdb` namespace. The stable
release will be published through the ClickHouse Sonatype Central workspace, so the maintainer
needs workspace publisher/member access rather than a temporary personal namespace.

When Publisher Pro is ready, generate a Central Portal token and put it in `~/.m2/settings.xml`:

```xml
<server>
  <id>central</id>
  <username>TOKEN_USERNAME</username>
  <password>TOKEN_PASSWORD</password>
</server>
```

The `id` must be `central` — that is what `publishingServerId` in the release profile expects.

**There is no GitHub fallback for an organisation.** An earlier version of this document
offered `io.github.chdb-io`, verified by creating a repository under the `chdb-io` org. That is
not available — Sonatype's wording:

> Currently, we only support the GitHub username that you used to sign up, so
> `io.github.<github organization name>` is not available as an automatically registered
> namespace.

GitHub verification would give `io.github.<maintainer-username>`, which is a personal
coordinate and the wrong thing to publish an organisation's driver under. The remaining
requirement is publisher access to `com.clickhouse.chdb` in the ClickHouse Central workspace;
this document does not assume that access has already been granted.

## 4. Publishing limits — check before the first release

Central enforces organisation-level limits from **1 October 2026**. The measurement window is
the calendar month, and Sonatype is explicit that it is not smoothed:

> Each metric resets at the start of the month, and usage is compared directly against that
> month's threshold, not averaged across multiple months.

The published percentiles:

| Percentile | Files | Release size | Releases |
|---|---|---|---|
| 90th | 1,167 | 78 MB | 7 |
| 93rd | 1,852 | 150 MB | 9 |
| 95th | 2,805 | 247 MB | 13 |
| 96th | 3,824 | 349 MB | 15 |
| 97th | 5,188 | 522 MB | 19 |
| 98th | 8,030 | 877 MB | 27 |
| 99th | 17,724 | 1,808 MB | 50 |

Ours, measured rather than estimated:

- **Release size ≈ 670 MB** in any month we release. The five native packages are
  104 + 121 + 148 + 166 MB with chdb-core 26.12 and 126 MB for Windows — each jar tracks its
  engine tarball almost exactly — plus ~6 MB of driver javadoc and ~1 MB of everything else.
- **File count ≈ 110.** Seven artifacts × (jar, sources, javadoc, pom) × (file + `.asc` + `.sha1`
  + `.md5`). Below even the 90th percentile of 1,167.
- **Release count: 1.**

So in a release month we are between the 97th and the 98th percentile on size, and near the floor
on the other two. **Cadence does not reduce that number** — publishing every three months does not
make a release month cheaper, it makes the other two months empty. Anyone reasoning from a
three-month average will get this wrong.

What cadence does change is the thing enforcement actually looks at. Sonatype's own words:

> enforcement targets organizations that remain over the free thresholds repeatedly or on a
> sustained basis

and the exception form asks specifically "whether usage is sustained, occasional, or
event-driven". A ~670 MB release every two to three months, with nothing in between, is the
textbook occasional pattern rather than a sustained one. That is the case to make, and it is a
much better case than a smoothed average would have been.

**Do this before the first release, not after a rejection.** Once the namespace exists, read the
real numbers at <https://central.sonatype.com/publishing/usage>, then mail
`central-support@sonatype.com` with what the exception form asks for:

- organisation and namespace (`com.clickhouse.chdb`)
- what it is: five per-platform packages of an embedded analytical database engine, where the
  size is a ~326 MB prebuilt native library per platform and cannot meaningfully be reduced
- the publishing pattern: event-driven, one release every two to three months, tracking chDB
  engine releases
- what we are asking for: a release-size threshold that accommodates ~670 MB in a release month

**Confirm rather than assume:** from 1 October 2026 artifacts of a *commercial nature* require
Publisher Pro regardless of volume. Whether chDB counts is for whoever owns the relationship.

## 5. Licences

### Our code
Apache-2.0, `LICENSE` in the repository, declared in the POM. Nothing to do.

### The redistributed engine

Each platform package ships a ~326 MB `libchdb.so` verbatim from a chdb-core release. It
statically links ClickHouse and **863 third-party components** on v26.12.1-rc.1 (1038 on
v26.11.2-rc.3; 1081 on v26.11.1 and v26.11.0-rc.3; 1082 on v26.11.0-rc.1/rc.2; 968 through
v26.7.3).

That number, and the licence of each one, comes from the engine itself:

```sql
SELECT DISTINCT library_name, license_type FROM system.licenses
```

ClickHouse generates `system.licenses` at build time, so querying the binary we actually ship is
authoritative — better than scanning a source checkout, which describes a checkout rather than
an artifact, and much better than reading filenames, which calls every dual-licensed component
GPL. The result is committed at `licenses/engine-third-party-<version>.tsv`, shipped in the
package as `META-INF/licenses/engine-third-party.tsv`, and guarded by `LicenseInventoryIT`,
which fails if the file stops matching the engine. An engine bump therefore cannot quietly
change what we redistribute.

**Regenerating it** after an engine bump: run the query above against the new engine and write
`library_name<TAB>license_type`, distinct, ordered by `lower(library_name), license_type`, to
`licenses/engine-third-party-<new-version>.tsv`. `LicenseInventoryIT` will tell you if it is
wrong.

The file is generated on whichever platform the person doing the bump has, but it is asserted
on all five: `LicenseInventoryIT` runs in every platform job and queries that job's own engine,
so a component set that differs between platforms fails CI rather than shipping.

The first two times, the inventory came out **byte-identical** to its predecessor — same 968
entries, same licence strings, same SHA-256 for v26.7.0, v26.7.2-rc.2 and v26.7.3 alike. That
is the expected shape of a patch-level bump, not something to rely on: the whole point of keying
the file by version is that the next one may differ, which is why the file is regenerated and
compared rather than copied forward.

The third, for v26.11.0-rc.1 — a move to the ClickHouse 26.11 baseline — did differ: 1082
entries, 138 added and 24 removed. Every added entry is under a permissive licence (MIT,
Apache-2.0, BSD, ISC, 0BSD, or a disjunction offering one of those), so nothing joined the
copyleft set. One left it: `numactl` (LGPL), because chdb-core no longer has `contrib/numactl`
at all. The copyleft set below is therefore eleven, down from twelve.

The fourth, for v26.11.0-rc.2 — chdb-core #312 on the same ClickHouse baseline — came out
byte-identical to v26.11.0-rc.1's again: the same 1082 entries and the same SHA-256, regenerated
from the new engine rather than copied.

The fifth, for v26.11.0-rc.3, has 1081 entries: `gdeflate` (Apache) is absent.
No copyleft entry changed. Generated from the published macOS arm64 binary and checked
against that binary by `LicenseInventoryIT`; the other three platform binaries are checked in CI.

The sixth, for stable v26.11.1, was regenerated from its macOS arm64 release binary and is
byte-identical to rc.3: 1081 entries and the same inventory SHA-256. The remaining three
platform binaries still need the Java release CI inventory check.

The seventh, for the v26.11.2-rc.3 pre-release, differs again: 1038 entries, regenerated from
its Linux x86_64 release binary. 66 component names left, most of them vendored Rust crates
(`axum`, `tonic`, `objc2`, the `cap-*` family and others), and 22 arrived (`pest`, `ucd-trie`,
`serde_norway`, versioned `toml*` entries and others), with `gdeflate` back. Every arrival is
permissive, apart from two `Third-party notices` entries pointing at the
`THIRD_PARTY_NOTICES` files of `mongo-c-driver` and `zxc`, both components that were already
there under Apache and BSD. One copyleft entry left: the MPL-2.0 `webpki-roots-0.26.1` is no
longer vendored, and the `webpki-roots` 1.0.x copies that remain are CDLA-Permissive-2.0. The
copyleft set was therefore ten, down from eleven.

The eighth, for the v26.12.1-rc.1 pre-release, has 863 entries, from its Windows x86_64 release
binary. The Linux x86_64 binary of v26.12.0 gives the same file, and the other three v26.12.0
binaries hold the same licence paths. 194 component names left and 40 arrived, every arrival
under a permissive licence. ClickHouse 26.12 replaced many C and C++ libraries with its own code
(`xz`, `zlib-ng`, `librdkafka`, `mariadb-connector-c` and others) and dropped Rust crates
(`skim`, `wasmi`, the `ort` and `openvino` families and others). Seven copyleft entries left with
them, so the copyleft set below is three.

**What the inventory leaves out.** `system.licenses` lists the directories in `contrib` that have
a licence file, the vendored Rust crates, Poco, and two libraries whose code was adapted into the
engine's sources, `replxx` and `sqids-blocklist`. A search of the v26.12.1-rc.1 sources for other
notices found code and data that it does not list. New since v26.11.2-rc.3:

- the English LemmaGen model of `lemmatize()`, under **CC BY-SA 4.0**
  (`src/Interpreters/LemmatizerModels`). It is in the binaries of all five platforms;
- a port of `libdeflate` (MIT, `src/IO/Deflate`), which the previous inventory listed as a
  library;
- code derived from the `minlz` crate (Apache-2.0, `src/Compression/MinLZ*`), with a histogram by
  Harold Aptroot (MIT);
- in `libchdb.dll` only, the mingw-w64 runtime and winpthreads, which are linked statically.

There before: small pieces under `base`, such as musl, `pcg-random`, `widechar_width` and `itoa`,
and `ulid-c` and `consistent-hashing` in `contrib`, all without a copyleft licence.

The licence README in each package names the new ones. The right place for all of them is
`system.licenses` itself, or a notice file in the engine's archive: that is a request for
chdb-core and ClickHouse.

### The one open question

Reading the inventory rather than guessing at it: most components are permissive, and several
that a filename scan calls GPL are dual licensed with the permissive half in force — `zstd` is
BSD-3, `rocksdb` is Apache-2.0, `liburing` is MIT, `r-efi` is
`MIT OR Apache-2.0 OR LGPL-2.1-or-later`.

Three carry a copyleft licence with no permissive alternative, in two families:

```
libssh                          (LGPL)
cbindgen   fortanix-sgx-abi     (MPL-2.0)
```

The LemmaGen model, which the inventory does not list, is a fourth case: CC BY-SA 4.0 asks for
attribution, and for the same licence on a changed model.

LGPL carries obligations under **static** linking that it does not under dynamic, and
`libchdb.so` links everything statically — its only shared dependencies are `libc`, `libm`,
`libdl`, `librt`, `libpthread` and the loader. MPL-2.0 is weaker: file-level copyleft, with no
relinking requirement, so the obligation is to offer the source of any modified MPL file.

Both MPL components are plainly build-time Rust tooling — `cbindgen` generates
headers, `fortanix-sgx-abi` is for SGX enclaves — and are unlikely to be in a chDB build at
all. But *unlikely* is not *established*, which is the same problem as with `libssh`:
whether any of the three is actually in the binary cannot be settled from the binary. It is
stripped to 582 dynamic symbols and links statically. `nm` finds no `ssh_`, `mysql_`, `numa_`,
`lzma_` or `gsasl_` symbols, which proves nothing either way. That question belongs to the
engine build configuration.

**And it is not a new question.** The identical `libchdb.so` is already redistributed on PyPI
and npm by chdb-io. Whatever notice and offer-of-source obligations attach, attach there too.
So the task is to **inherit and verify**, not to derive an answer here:

1. Ask chdb-core maintainers for the notice bundle their PyPI and npm releases ship, and the
   position taken on `libssh` and the LemmaGen model. If there is one, mirror it.
2. If there is not, that is a finding about all three distributions, and should be raised as
   such rather than solved inside this repository.

`LicenseInventoryIT.copyleftComponentsAreTheKnownSet` pins the set to exactly those three, so a
fourth appearing in a future engine fails CI rather than shipping unnoticed — as does one
leaving, which is how the removals of `numactl` and the MPL-2.0 `webpki-roots` surfaced. It
matches a copyleft *family* pattern —
AGPL, GPL, LGPL, MPL, EPL, CDDL, CPL, OSL, SSPL, EUPL, CeCILL, QPL — and then subtracts an
explicit allowlist of dual-licensed strings, so a new component under a
licence nobody here anticipated is caught rather than ignored. An earlier version asked only for
`license_type IN ('LGPL', 'GPL')` and silently missed the six MPL-2.0 components that were
already there.

## 6. Order of operations

Each step can invalidate the next, so:

1. **Claim the namespace and read the Usage Center.** Arrange an exception if the numbers look
   tight. Enforcement starts 1 October 2026.
2. **Get the licence position on the engine** from whoever owns it.
3. **Enable SNAPSHOTs, publish a snapshot, and have somebody consume it.** Snapshot publishing
   is opt-in per namespace: select **Enable SNAPSHOTs** in the portal first, or the upload is
   rejected. The consuming project then needs the snapshot repository declared, because Central's
   snapshots are not served from the release repository:

   ```xml
   <repository>
     <id>central-snapshots</id>
     <url>https://central.sonatype.com/repository/maven-snapshots/</url>
     <snapshots><enabled>true</enabled></snapshots>
   </repository>
   ```

   This used to be described as the step that finds everything the reactor build cannot. Most
   of it can now be found locally, without publishing anything:

   ```bash
   scripts/verify-consumer.sh
   ```

   That deploys to a throwaway `file://` repository and resolves from it in a project outside
   this checkout, with its own empty local repository — so the standalone POMs (no parent/BOM), the
   transitive `chdb-jdbc` dependency, the unpack-from-JAR path and both "wrong platform
   package" error messages are all exercised against a repository rather than a reactor. What
   it cannot exercise is a network transfer: a `file://` deploy is a copy. **So the only thing
   left for a real snapshot to prove is that a 98–166 MB artifact uploads and downloads
   intact** — which is worth knowing, and is the cheapest possible way to know it. Tracked as
   issue #10.
4. Then the first real release, with `autoPublish=false` so the bundle is reviewed in the portal
   before it becomes permanent. `.github/workflows/release.yml` does the assembly; the tag has
   to be on a commit whose POMs already carry the release version, and whose `build` run was
   green.

## 7. Who can do what

| | Who | Needs approval |
|---|---|---|
| Release profile, signing config, licence inventory | done | no |
| Generate and publish a GPG key | any maintainer | no |
| Decide *whose* key signs | chdb-io | a decision, not an approval |
| `com.clickhouse.chdb` namespace permission | ClickHouse Central workspace admin | required before stable release |
| Sonatype account and portal token | any maintainer | no |
| A publishing-limit exception | Sonatype support | yes, if the numbers need it |
| **Position on the three copyleft components and the LemmaGen model** | **chdb-io / ClickHouse legal** | **yes — the only real gate** |
| Whether chDB is "commercial" for Central | whoever owns the Sonatype relationship | yes |

---

## 8. RCs on maven.chdb.io

`1.0.0-rc.1` and `1.0.0-rc.2` were earlier test versions. `v1.1.0-rc.1` was published to
`maven.chdb.io` on 2026-11-17, before the planned `v1.1.0` stable release. The development
POMs stay at `1.1.0-SNAPSHOT`; `.github/workflows/rc-release.yml` derives `1.1.0-rc.1` from the tag and
sets it in the build workspace. The Central release workflow explicitly excludes `-rc.*`
tags, so the same tag cannot start both publication routes.

The RC workflow builds on all five native runners, tests Arrow against each staged pair,
and produces a `maven-repository` artifact containing the parent POM, BOM, JDBC, optional
Arrow and all five platform packages. **A successful workflow does not publish them.** After
inspecting that artifact, use the [Vercel Maven gateway runbook](../deploy/vercel-maven/README.md)
to upload it manually. `scripts/publish-rc-repository.sh` checks all versioned paths before
upload and refuses to overwrite a previously published artifact.

The [RC build](https://github.com/chdb-io/chdb-java/actions/runs/43980175644) passed on the
four Linux and macOS platforms. Its 70 immutable Maven files were uploaded manually; the public
copies of all 14 JAR/POM files matched the staged SHA-256 values, and a fresh-cache macOS arm64 consumer
ran JDBC and Arrow against the published `1.1.0-rc.1` package.

Consumers add `https://maven.chdb.io` as a Maven repository and specify the exact RC version;
no GitHub PAT is needed. This RC remains a pre-release and does not satisfy the stable release
gates in `docs/release-readiness.md`.

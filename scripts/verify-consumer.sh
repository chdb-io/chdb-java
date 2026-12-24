#!/usr/bin/env bash
#
# Consumes the driver the way a user does -- from a Maven repository, in a project that is not
# part of this build -- and asserts the things that only fail when consumed.
#
# Issue #10 is the release gate that says nothing has ever depended on this as a published
# artifact: every test to date builds it in the same reactor, where the POMs are read from
# target/ and the native libraries are found next to them. That hides five questions. This
# script answers four and a half of them, locally, in a few minutes, without publishing
# anything:
#
#   1. do the POMs resolve from a repository rather than from target/?   -- yes, checked below
#   2. can consumers resolve without an internal parent or BOM?          -- yes, checked below
#   3. does declaring exactly one platform package yield a working
#      driver, and what is the error when someone declares none or
#      the wrong one?                                                    -- checked below
#   4. does a 98-166 MB artifact upload and download intact?             -- NOT covered here.
#      This is the half that needs a real repository. `mvn deploy` to a file:// URL is a copy,
#      not a transfer, so it cannot fail the way an upload can. The release workflow's deploy
#      job verifies sha256sums.txt after the artifact round trip, which covers the CI half of
#      it; only Central itself can cover the rest.
#   5. does the native extraction path behave when the JAR comes from a
#      local repository rather than a build directory?                   -- yes, checked below
#
# How it works, and why it is arranged this way:
#
#   `mvn deploy -DaltDeploymentRepository=...file://` writes a real repository layout --
#   POMs, maven-metadata.xml, checksums -- into a temporary directory. The consumer project
#   then resolves from that directory with its own empty local repository, so nothing it gets
#   can have come from this reactor or from the developer's ~/.m2. `-Dmaven.install.skip=true`
#   keeps the ~100 MB platform JAR out of the real ~/.m2 as well.
#
#   The consumer lives in a temporary directory outside this checkout on purpose. Put it in
#   the reactor and Maven resolves the modules from the reactor, which is the exact thing this
#   script exists to stop doing.
#
# Usage:
#   scripts/verify-consumer.sh [platform-id]
#
# Defaults to this machine's platform, which must already be staged:
#   mvn -pl chdb-jdbc compile && scripts/build-native.sh <platform>
#
# Needs network on first run: the consumer's empty local repository has to fetch Maven's own
# plugins. Everything under com.clickhouse.chdb comes from the file repository, and the script asserts it.
#
# What is isolated, and what is not:
#
#   com.clickhouse.chdb artifacts isolated. The consumer's project repositories are the throwaway file
#                        repository and a disabled `central`, and every downloaded file's
#                        recorded provenance is checked afterwards. Nothing else may serve
#                        them, because a good copy on Central masking a bad one we just
#                        deployed is the single failure this script exists to detect.
#   Maven's own plugins  not isolated, on purpose. They come from the real Central through the
#                        inherited pluginRepositories. Vendoring them would make this script
#                        unrunnable for no gain: com.clickhouse.chdb is never a plugin dependency.
#   the local repository overridden, not shared: -Dmaven.repo.local points at an empty
#                        directory, so nothing can be satisfied from a previous build.
#   settings.xml         not suppressed. A caller's mirrors and profiles still apply, and a
#                        <mirrorOf>*</mirrorOf> would intercept even the file repository -- so
#                        the provenance check fails loudly on such a machine rather than
#                        reporting a pass it cannot justify. Its message says to re-run with
#                        -s. Suppressing settings.xml outright would break the environments
#                        where that mirror is the only route to Central for the plugins above.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

die() { printf 'verify-consumer: %s\n' "$*" >&2; exit 1; }
step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
ok() { printf '   ok: %s\n' "$*"; }

MVN_FLAGS=(--batch-mode --no-transfer-progress)

# ---------------------------------------------------------------- platform

case "$(uname -s)" in
  Darwin) HOST_OS=macos ;;
  Linux)  HOST_OS=linux ;;
  MINGW*|MSYS*) HOST_OS=windows ;;
  *)      die "unsupported host OS $(uname -s)" ;;
esac
case "$(uname -m)" in
  arm64|aarch64) HOST_ARCH=aarch64 ;;
  x86_64|amd64)  HOST_ARCH=x86_64 ;;
  *)             die "unsupported host CPU $(uname -m)" ;;
esac
DEFAULT_PLATFORM="${HOST_OS}-${HOST_ARCH}"
[ "$HOST_OS" = linux ] && DEFAULT_PLATFORM="${DEFAULT_PLATFORM}-gnu"

PLATFORM="${1:-$DEFAULT_PLATFORM}"
case "$PLATFORM" in
  macos-aarch64)     OS=macos; ARCH=aarch64; JNINAME=libchdb_java_jni.dylib ;;
  macos-x86_64)      OS=macos; ARCH=x86_64;  JNINAME=libchdb_java_jni.dylib ;;
  linux-x86_64-gnu)  OS=linux; ARCH=x86_64;  JNINAME=libchdb_java_jni.so ;;
  linux-aarch64-gnu) OS=linux; ARCH=aarch64; JNINAME=libchdb_java_jni.so ;;
  windows-x86_64)    OS=windows; ARCH=x86_64; JNINAME=chdb_java_jni.dll ;;
  *) die "unknown platform '${PLATFORM}'" ;;
esac
[ "$OS" = "$HOST_OS" ] && [ "$ARCH" = "$HOST_ARCH" ] \
  || die "cannot run ${PLATFORM} on ${HOST_OS}-${HOST_ARCH}: the point of this script is to run a query."

LIBNAME=libchdb.so
PATHSEP=:
PYTHON=python3
if [ "$OS" = windows ]; then
  LIBNAME=libchdb.dll
  PATHSEP=';'
  # Python for Windows installs no python3.exe.
  PYTHON=python
  # Git Bash rewrites the arguments of Windows programs that look like POSIX paths. Every path
  # below is a Windows one already, and it would take this argument for a list of paths.
  export MSYS2_ARG_CONV_EXCL='-DaltDeploymentRepository='
fi

MODULE="chdb-native-${PLATFORM}"
STAGED="${ROOT}/${MODULE}/target/native/META-INF/chdb/native/${OS}/${ARCH}"
[ -f "${STAGED}/${LIBNAME}" ] || die "${PLATFORM} is not staged (no ${STAGED}/${LIBNAME}).
Run: mvn -pl chdb-jdbc compile && scripts/build-native.sh ${PLATFORM}"

# The other platform's coordinate, for the "declared the wrong one" case below.
case "$ARCH" in
  aarch64) OTHER_ARCH=x86_64 ;;
  *)       OTHER_ARCH=aarch64 ;;
esac
OTHER_PLATFORM="${OS}-${OTHER_ARCH}"
[ "$OS" = linux ] && OTHER_PLATFORM="${OTHER_PLATFORM}-gnu"

ENGINE_VERSION="$(sed -n 's/^engine.version=//p' "${SCRIPT_DIR}/engine.properties" | head -n1)"

# Read from Maven rather than with sed, and read it first: it is the cheapest thing here that
# can fail, and an unparseable POM should not be discovered forty seconds into a deploy.
VERSION="$(cd "$ROOT" && mvn "${MVN_FLAGS[@]}" -q -DforceStdout help:evaluate -Dexpression=project.version)" \
  || die "could not read the project version; the POMs do not parse"

# cd/pwd rather than mktemp's own answer: TMPDIR usually ends in a slash, so mktemp hands back
# a path with a doubled separator, and Maven reports the normalised form. The check below that
# every com.clickhouse.chdb artifact came from the consumer's own local repository compares paths as
# strings, and would fail on that difference alone.
WORK="$(cd "$(mktemp -d "${TMPDIR:-/tmp}/chdb-verify-consumer.XXXXXX")" && pwd)"
REPO_URL="file://${WORK}/repository"
if [ "$OS" = windows ]; then
  # C:/... without 8.3 names, which is how Maven and Java print it once "\" is turned into "/".
  WORK="$(cygpath -m -l "$WORK")"
  REPO_URL="file:///${WORK}/repository"
fi

# Kept on failure, removed on success. The interesting failures here are a Maven deploy or a
# dependency resolution that did not work, and both write their whole output to a log under
# $WORK -- which an unconditional `rm -rf` deleted a moment before the message telling you to
# go and read it. On success there is nothing in there worth 200 MB of disk.
cleanup() {
  status=$?
  if [ "$status" -eq 0 ]; then
    rm -rf "$WORK"
  else
    printf '\nverify-consumer: left %s in place for diagnosis:\n' "$WORK" >&2
    for log in deploy.log resolve.log; do
      [ -f "${WORK}/${log}" ] && printf '  %s\n' "${WORK}/${log}" >&2
    done
    printf '  remove it when you are done.\n' >&2
  fi
}
trap cleanup EXIT
REPO="${WORK}/repository"
CONSUMER="${WORK}/consumer"
CONSUMER_M2="${WORK}/consumer-m2"
CACHE="${WORK}/native-cache"
mkdir -p "$REPO" "$CONSUMER/src" "$CONSUMER_M2" "$CACHE"

printf 'platform:      %s\n' "$PLATFORM"
printf 'engine:        %s\n' "$ENGINE_VERSION"
printf 'version:       %s\n' "$VERSION"
printf 'work:          %s\n' "$WORK"

# ---------------------------------------------------------------- 1. publish to a file repo

step "Deploying to a throwaway file:// repository"

# `deploy`, not `install`: it is the phase that writes a repository layout with
# maven-metadata.xml, which is what a consumer resolving a -SNAPSHOT actually reads. Install
# is skipped so a ~100 MB platform JAR does not land in the developer's real ~/.m2.
#
# Only the published modules: chdb-integration-tests and chdb-examples set
# maven.deploy.skip, and building them here would run the reactor tests this script is not
# about.
(
  cd "$ROOT"
  mvn "${MVN_FLAGS[@]}" deploy \
    -pl ".,chdb-jdbc,chdb-arrow,${MODULE}" \
    -DskipTests \
    -Dmaven.install.skip=true \
    -DaltDeploymentRepository="chdb-verify::${REPO_URL}"
) > "${WORK}/deploy.log" 2>&1 || { tail -40 "${WORK}/deploy.log"; die "deploy to the file repository failed; see ${WORK}/deploy.log"; }

# Every artifact a consumer needs has to be in there, POM included -- a jar with no POM
# resolves for a direct dependency and then fails to bring in chdb-jdbc.
for coord in \
  "com/clickhouse/chdb/chdb-jdbc/${VERSION}" \
  "com/clickhouse/chdb/chdb-arrow/${VERSION}" \
  "com/clickhouse/chdb/${MODULE}/${VERSION}"; do
  [ -d "${REPO}/${coord}" ] || die "nothing published at ${coord}"
  # A JAR with no POM resolves for a direct dependency and then quietly brings in nothing.
  compgen -G "${REPO}/${coord}/*.pom" > /dev/null || die "no POM published at ${coord}"
done
for internal in chdb-java-parent chdb-bom; do
  [ ! -e "${REPO}/com/clickhouse/chdb/${internal}" ] \
    || die "internal ${internal} must not be published"
done
"$PYTHON" "${SCRIPT_DIR}/check-consumer-poms.py" --version "$VERSION" \
  --modules chdb-jdbc chdb-arrow "$MODULE"
ok "driver, Arrow and ${MODULE} have standalone POMs; no parent or BOM was published"

case "$VERSION" in
  *-SNAPSHOT)
    # A snapshot deploy does not write chdb-jdbc-<version>-SNAPSHOT.jar. It writes
    # chdb-jdbc-26.7.0.1-20260909.053707-1.jar and a maven-metadata.xml that maps -SNAPSHOT
    # onto that timestamp, and a consumer cannot resolve the version without it. Nothing in
    # the reactor exercises that indirection, which is the sort of thing issue #10 is about.
    [ -f "${REPO}/com/clickhouse/chdb/chdb-jdbc/${VERSION}/maven-metadata.xml" ] \
      || die "no snapshot metadata for chdb-jdbc; a consumer could not resolve ${VERSION}"
    ok "snapshot metadata maps ${VERSION} onto the timestamped filenames"
    ;;
esac

NATIVE_JAR=""
for candidate in "${REPO}/com/clickhouse/chdb/${MODULE}/${VERSION}/"*.jar; do
  case "$candidate" in *-sources.jar|*-javadoc.jar) continue ;; esac
  NATIVE_JAR="$candidate"
  break
done
[ -n "$NATIVE_JAR" ] || die "no platform JAR published for ${MODULE}"
printf 'native jar:    %s MB\n' "$(( $(wc -c < "$NATIVE_JAR") / 1024 / 1024 ))"

# ---------------------------------------------------------------- 2. the consumer project

step "Building a consumer project outside this checkout"

# Declare exactly one platform package and a shared version property, with no BOM.
cat > "${CONSUMER}/pom.xml" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>org.example</groupId>
  <artifactId>chdb-consumer</artifactId>
  <version>1</version>
  <packaging>jar</packaging>

  <repositories>
    <repository>
      <id>chdb-verify</id>
      <url>${REPO_URL}</url>
      <releases><enabled>true</enabled></releases>
      <snapshots><enabled>true</enabled><updatePolicy>always</updatePolicy></snapshots>
    </repository>
    <!-- Arrow Java requires third-party artifacts from Central. The file repository remains
         first; the provenance check below rejects any com.clickhouse.chdb artifact that Maven
         fetched from Central or a mirror. -->
    <repository>
      <id>central</id>
      <url>https://repo.maven.apache.org/maven2</url>
      <releases><enabled>true</enabled></releases>
      <snapshots><enabled>false</enabled></snapshots>
    </repository>
  </repositories>

  <!--
    pluginRepositories deliberately left inherited, so Maven's own plugins still come from the
    real Central. Isolating them would mean vendoring surefire, the dependency plugin and their
    transitive trees into \${REPO} to make this script run at all, and it would buy nothing:
    plugin repositories are consulted for plugins and their dependencies, and com.clickhouse.chdb is
    neither. The asymmetry is the point: our artifacts are isolated, Maven's are not.
  -->

  <properties>
    <chdb.version>${VERSION}</chdb.version>
  </properties>

  <dependencies>
    <dependency>
      <groupId>com.clickhouse.chdb</groupId>
      <artifactId>${MODULE}</artifactId>
      <version>\${chdb.version}</version>
    </dependency>
  </dependencies>
  <!-- The default graph proves the platform POM alone brings in JDBC. -->
  <profiles>
    <profile>
      <id>arrow</id>
      <dependencies>
        <dependency>
          <groupId>com.clickhouse.chdb</groupId>
          <artifactId>chdb-arrow</artifactId>
          <version>\${chdb.version}</version>
        </dependency>
      </dependencies>
    </profile>
  </profiles>
</project>
EOF

# A fresh, empty local repository, so nothing can be resolved from a previous build of this
# checkout. Maven's own plugins come from Central; everything under com.clickhouse.chdb must come from
# the file repository, which is asserted below.
(
  cd "$CONSUMER"
  mvn "${MVN_FLAGS[@]}" -Dmaven.repo.local="$CONSUMER_M2" \
    dependency:build-classpath -Dmdep.outputFile="${WORK}/cp.txt"
) > "${WORK}/resolve.log" 2>&1 || { tail -40 "${WORK}/resolve.log"; die "the consumer could not resolve its dependencies; see ${WORK}/resolve.log"; }

CP="$(tr '\\' / < "${WORK}/cp.txt")"
ok "resolved with one platform dependency and no parent or BOM"
for internal in chdb-java-parent chdb-bom; do
  [ ! -e "${CONSUMER_M2}/com/clickhouse/chdb/${internal}" ] \
    || die "consumer tried to resolve internal ${internal}"
done
case "$CP" in
  *"/com/clickhouse/chdb/chdb-arrow/"*.jar*)
    die "the platform-only graph unexpectedly contains chdb-arrow; it cannot prove the native POM brings JDBC" ;;
esac

# The point of the whole exercise: these bytes came out of a repository.
# Split on the classpath separator rather than piping into a loop: a `die` inside a pipeline
# runs in a subshell, so the failure would be reported and then ignored.
IFS="$PATHSEP" read -r -a CP_ENTRIES <<< "$CP"
for entry in "${CP_ENTRIES[@]}"; do
  case "$entry" in
    *com/clickhouse/chdb/*)
      case "$entry" in
        "${CONSUMER_M2}"/*) ;;
        *) die "a com.clickhouse.chdb artifact resolved from outside the consumer's local repository: ${entry}" ;;
      esac
      ;;
  esac
done

# ...and out of *our* repository, which the check above cannot tell. Every path it accepts is
# under the consumer's local repository, and an artifact served by Central or by a corporate
# mirror lands there too. So the configuration is not trusted to be right; the result is read
# back.
#
# Maven writes _remote.repositories beside each downloaded file, recording the repository that
# served it. Anything other than chdb-verify means this run did not test what it claims to:
# most likely Central served a chDB coordinate, or a <mirrorOf>*</mirrorOf> in
# the caller's settings.xml intercepted the file repository. Both are reasons to stop rather
# than to report a pass.
#
# How the repository is recorded depends on the Maven version. Up to 3.9 it is the bare id,
# `chdb-verify`. Maven 3.10 (resolver 2.0) records `<id>-<SHA-1 of the repository URL>`
# instead -- measured, with 3.10.0 on the macOS runners: `chdb-verify-` followed by exactly
# `printf '%s' "$REPO_URL" | sha1sum`. Both forms are accepted, and the second only with
# the hash of this run's own repository URL, so it is no looser than the first: a mirror has
# neither the id nor the URL.
sha1_of_string() {
  if command -v sha1sum >/dev/null 2>&1; then printf '%s' "$1" | sha1sum | cut -d' ' -f1
  else printf '%s' "$1" | shasum -a 1 | cut -d' ' -f1; fi
}
REPO_KEY_HURL="chdb-verify-$(sha1_of_string "$REPO_URL")"
verify_chdb_provenance() {
  local provenance_lines=0 record line
  while IFS= read -r record; do
    while IFS= read -r line; do
      case "$line" in
        \#*|"") continue ;;
      esac
      provenance_lines=$((provenance_lines + 1))
      case "$line" in
        *">chdb-verify="*|*">${REPO_KEY_HURL}="*) ;;
        *)
          die "a com.clickhouse.chdb artifact was served by a repository other than the throwaway one:
  ${record}
  ${line}
Only 'chdb-verify' (or, on Maven 3.10+, '${REPO_KEY_HURL}') proves the artifact under test is the
one this run deployed. If a mirror in your settings.xml claims '*', run this with -s pointing at
a settings file that does not."
          ;;
      esac
    done < "$record"
  done < <(find "${CONSUMER_M2}/com/clickhouse/chdb" -name '_remote.repositories' -type f)
  [ "$provenance_lines" -gt 0 ] \
    || die "no _remote.repositories entries under ${CONSUMER_M2}/com/clickhouse/chdb: nothing was actually
downloaded, so this run proved nothing about resolving from a repository."
  ok "all ${provenance_lines} downloaded com.clickhouse.chdb files came from the throwaway repository, not from Central"
}
verify_chdb_provenance
# Located by its repository path rather than by a file name, and this matters more than it
# looks. A snapshot exists under two names at once: the remote repository holds
# chdb-jdbc-26.7.2-rc.2.1-20260909.081309-1.jar, and Maven's local repository ends up with
# *both* that file and a chdb-jdbc-26.7.2-rc.2.1-SNAPSHOT.jar beside it -- measured, not
# assumed. Which of the two `dependency:build-classpath` emits is a resolver detail that this
# check has no business depending on, and matching "chdb-jdbc-${VERSION}.jar" quietly did:
# it happens to be the base-version name today, and a version scheme or a Maven upgrade that
# changed that would not fail this assertion, it would skip the two error paths below and
# still print "all consumer checks passed".
#
# com/clickhouse/chdb/chdb-jdbc/ is the coordinate. It cannot drift.
JDBC_ONLY=""
for entry in "${CP_ENTRIES[@]}"; do
  case "$entry" in
    */com/clickhouse/chdb/chdb-jdbc/*.jar)
      [ -z "$JDBC_ONLY" ] || die "two chdb-jdbc jars on the consumer's classpath:
  ${JDBC_ONLY}
  ${entry}"
      JDBC_ONLY="$entry"
      ;;
  esac
done
[ -n "$JDBC_ONLY" ] \
  || die "chdb-jdbc is not on the consumer's classpath; the platform package did not pull it in.
Classpath was:
$(printf '%s' "$CP" | tr "$PATHSEP" '\n' | sed 's/^/  /')"
[ -s "$JDBC_ONLY" ] || die "the resolved chdb-jdbc jar is missing or empty: ${JDBC_ONLY}"
ok "chdb-jdbc arrived transitively from ${MODULE}, from the local repository"
printf '   as: %s\n' "$(basename "$JDBC_ONLY")"

# ---------------------------------------------------------------- 3. run a query

cat > "${CONSUMER}/src/Consumer.java" <<'EOF'
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * The smallest thing a consumer does: get a connection, ask the engine its version, run a
 * query. No Class.forName -- the driver has to be found through
 * META-INF/services/java.sql.Driver in a JAR that came from a repository.
 */
public final class Consumer {
    public static void main(String[] args) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:chdb::memory:")) {
            System.out.println("engine=" + c.getMetaData().getDatabaseProductVersion());
            try (Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(
                            "SELECT count(), sum(number) FROM numbers(1000)")) {
                rs.next();
                System.out.println("rows=" + rs.getLong(1) + " sum=" + rs.getLong(2));
            }
        }
    }
}
EOF

JAVAC="${JAVA_HOME:+$JAVA_HOME/bin/}javac"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
"$JAVAC" -cp "$CP" -d "${CONSUMER}/classes" "${CONSUMER}/src/Consumer.java"

step "Running a query against the JAR from the local repository"

# No -Dchdb.library.path: the loader must find the platform package on the classpath, unpack
# it into a content-addressed cache and verify the checksums. That is the production path and
# the one the reactor tests never take, because they point at target/native instead.
set +e
OUT="$("$JAVA" -cp "${CP}${PATHSEP}${CONSUMER}/classes" \
  -Dchdb.cache.dir="$CACHE" \
  Consumer 2>&1)"
STATUS=$?
set -e
printf '%s\n' "$OUT" | sed 's/^/   | /'
[ $STATUS -eq 0 ] || die "the consumer could not run a query"

# Here-strings, not `printf | grep -q`: grep leaves at the first match, printf can then die of
# SIGPIPE, and pipefail turns the match into a failure.
grep -q "engine=${ENGINE_VERSION}" <<<"$OUT" \
  || die "the engine reported a version other than the pinned ${ENGINE_VERSION}"
grep -q 'rows=1000 sum=499500' <<<"$OUT" \
  || die "the query returned the wrong answer"
ok "query ran, engine reports the pinned ${ENGINE_VERSION}"

# The extraction half of question 5: the libraries a consumer actually loaded are the ones the
# cache holds, and they are byte-identical to what build-native.sh staged. If the JAR round
# trip or the unpack had mangled anything, the loader's own checksum gate would have failed
# first -- this asserts the gate compared against the right bytes rather than trivially.
UNPACKED_ENGINE="$(find "$CACHE" -name "$LIBNAME" -type f | head -n1)"
UNPACKED_JNI="$(find "$CACHE" -name "$JNINAME" -type f | head -n1)"
[ -n "$UNPACKED_ENGINE" ] || die "nothing was unpacked into ${CACHE}: the libraries did not come from the JAR"
sha_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | cut -d' ' -f1
  else shasum -a 256 "$1" | cut -d' ' -f1; fi
}
for pair in "${UNPACKED_ENGINE}:${LIBNAME}" "${UNPACKED_JNI}:${JNINAME}"; do
  unpacked="${pair%:*}"; name="${pair##*:}"
  expected="$(awk -v n="$name" '$2 == n {print $1}' "${STAGED}/sha256sums.txt")"
  actual="$(sha_of "$unpacked")"
  [ "$expected" = "$actual" ] || die "${name} unpacked from the JAR differs from the staged file
  staged:   ${expected}
  unpacked: ${actual}"
done
ok "both libraries were unpacked from the JAR into $(dirname "$UNPACKED_ENGINE" | sed "s|${WORK}|\$WORK|") and match the staged checksums"

# ---------------------------------------------------------------- 4. the two error cases

step "Declaring no platform package"

# chdb-jdbc alone -- $JDBC_ONLY, found by coordinate above. This is the mistake a consumer
# makes when they copy a one-line dependency snippet, so the message has to name the coordinate
# for the machine they are on.
set +e
NONE_OUT="$("$JAVA" -cp "${JDBC_ONLY}${PATHSEP}${CONSUMER}/classes" -Dchdb.cache.dir="$CACHE" Consumer 2>&1)"
NONE_STATUS=$?
set -e
[ $NONE_STATUS -ne 0 ] || die "a driver with no platform package ran a query, which it must not"
grep -q "chdb-native-${PLATFORM}" <<<"$NONE_OUT" \
  || die "the error does not name chdb-native-${PLATFORM}:
${NONE_OUT}"
grep -q '<artifactId>' <<<"$NONE_OUT" \
  || die "the error does not show the dependency to add"
ok "names chdb-native-${PLATFORM} and prints the dependency to add"
printf '%s\n' "$NONE_OUT" | grep -A12 'No chDB native runtime' | sed 's/^/   | /'

step "Declaring the wrong platform package"

# The platform package for the *other* architecture, simulated by overriding os.arch rather
# than by staging a second platform -- Platform.detect() reads that property, so the loader
# takes exactly the branch it would on a real ${OTHER_PLATFORM} machine with a
# chdb-native-${PLATFORM} JAR on its classpath.
set +e
WRONG_OUT="$("$JAVA" -cp "${CP}${PATHSEP}${CONSUMER}/classes" \
  -Dos.arch="${OTHER_ARCH}" -Dchdb.cache.dir="$CACHE" Consumer 2>&1)"
WRONG_STATUS=$?
set -e
[ $WRONG_STATUS -ne 0 ] || die "the driver loaded a package for the wrong architecture"
if [ "$OS" = windows ]; then
  # There is no package for Windows on ARM64 to name.
  grep -q 'no native package for Windows on ARM64' <<<"$WRONG_OUT" \
    || die "the error does not say that Windows on ARM64 is not supported:
${WRONG_OUT}"
  ok "says that there is no package for Windows on ARM64"
else
  grep -q "chdb-native-${OTHER_PLATFORM}" <<<"$WRONG_OUT" \
    || die "the error does not name the package this machine needs (chdb-native-${OTHER_PLATFORM}):
${WRONG_OUT}"
  # The distinguishing half. Without it this message is identical to the "declared nothing"
  # one, and a consumer looking at chdb-native-${PLATFORM} in their POM is told to add a
  # dependency they can see is already there.
  grep -q "The classpath does carry chdb-native-${PLATFORM}" <<<"$WRONG_OUT" \
    || die "the error does not mention that chdb-native-${PLATFORM} is on the classpath, so it
reads exactly like the no-package-at-all case:
${WRONG_OUT}"
  ok "names chdb-native-${OTHER_PLATFORM}, and says which package is on the classpath instead"
  printf '%s\n' "$WRONG_OUT" | grep -A6 'No chDB native runtime' | sed 's/^/   | /'
fi

# ---------------------------------------------------------------- 5. the separate Arrow dependency graph

step "Resolving Arrow as an optional dependency"
(
  cd "$CONSUMER"
  mvn "${MVN_FLAGS[@]}" -Dmaven.repo.local="$CONSUMER_M2" -Parrow \
    dependency:build-classpath -Dmdep.outputFile="${WORK}/cp-arrow.txt"
) > "${WORK}/resolve-arrow.log" 2>&1 \
  || { tail -40 "${WORK}/resolve-arrow.log"; die "the Arrow consumer could not resolve its dependencies"; }
ARROW_CP="$(tr '\\' / < "${WORK}/cp-arrow.txt")"
case "$ARROW_CP" in
  *"/com/clickhouse/chdb/chdb-arrow/"*.jar*) ;;
  *) die "chdb-arrow is not on the optional consumer classpath from the file repository" ;;
esac
verify_chdb_provenance

cat > "${CONSUMER}/src/ArrowConsumer.java" <<'EOF'
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.chdb.arrow.ArrowQuery;
import org.chdb.arrow.ArrowSession;

public final class ArrowConsumer {
    public static void main(String[] args) throws Exception {
        try (RootAllocator allocator = new RootAllocator();
                ArrowSession session = ArrowSession.openInMemory();
                ArrowQuery query = session.queryArrow("SELECT toInt64(42) AS id", allocator)) {
            if (!query.loadNextBatch()) {
                throw new IllegalStateException("No Arrow batch");
            }
            long id = ((BigIntVector) query.getVectorSchemaRoot().getVector("id")).get(0);
            if (id != 42 || query.loadNextBatch()) {
                throw new IllegalStateException("Wrong Arrow result: " + id);
            }
            System.out.println("arrow=" + id);
        }
    }
}
EOF
"$JAVAC" -cp "$ARROW_CP" -d "${CONSUMER}/classes" "${CONSUMER}/src/ArrowConsumer.java"
step "Reading Arrow from the JAR in the local repository"
ARROW_OUT="$("$JAVA" --add-opens=java.base/java.nio=ALL-UNNAMED \
  -cp "${ARROW_CP}${PATHSEP}${CONSUMER}/classes" -Dchdb.cache.dir="$CACHE" ArrowConsumer 2>&1)" \
  || die "the consumer could not read Arrow: ${ARROW_OUT}"
grep -q 'arrow=42' <<<"$ARROW_OUT" \
  || die "the Arrow consumer returned the wrong result: ${ARROW_OUT}"
ok "Arrow reader returned 42 from the packaged JNI/engine pair"

printf '\n\033[1mAll consumer checks passed for %s at %s.\033[0m\n' "$PLATFORM" "$VERSION"
printf 'Not covered here: whether a %s MB artifact survives a real upload and download.\n' \
  "$(( $(wc -c < "$NATIVE_JAR") / 1024 / 1024 ))"
printf 'Only Maven Central can answer that; see issue #10 and docs/release-readiness.md.\n'

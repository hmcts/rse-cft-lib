#!/usr/bin/env bash
# Builds the cftlib image's caches: boots a minimal consumer of this cftlib release once, with every feature, so the
# Gradle cache holds the plugin and every service's jars, ~/.cftlib holds XUI's checkout and build and the embedded
# postgres binaries, and then removes the project. A team's image copies its own build in on top and resolves only its
# own dependencies.
set -euo pipefail
: "${CFTLIB_VERSION:?build with --build-arg CFTLIB_VERSION=<the rse-cft-lib release>}"

project=/tmp/cftlib-image
cd "$project"

export RSE_LIB_DEPENDENCY_MODE=process
export RSE_LIB_AUTH_MODE=local
# The hearings features need a running Service Bus emulator, which an image build has no docker for; their services'
# jars are resolved by their manifest tasks below instead.
boot_features=camunda,localServices,wa,refData
all_features=camunda,localServices,wa,refData,servicebus,hmc

# An image build has little memory, so the compile, XUI's build and the boot each run on their own.
export CFTLIB_MAX_HEAP=1280m
export NODE_OPTIONS=--max-old-space-size=1024
gradle=(./gradlew --no-daemon --console=plain -PcftlibVersion="$CFTLIB_VERSION")

"${gradle[@]}" -Dorg.gradle.jvmargs="-Xmx1536m -XX:MaxMetaspaceSize=768m" \
  classes cftlibClasses cftlibTestClasses writeManifestRuntime

# cftlib builds XUI when it first starts it. That build, the biggest memory user, runs here in a JVM with nothing else,
# and stops once cftlib records it.
mkdir -p /tmp/xui-build
cat >/tmp/xui-build/XuiBuild.java <<'JAVA'
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

public class XuiBuild {
    public static void main(String[] args) throws Exception {
        var marker = Path.of(System.getProperty("user.home"), ".cftlib", "xui");
        var builder = new Thread(() -> {
            try {
                uk.gov.hmcts.rse.ccd.lib.Xui.manageCases().start();
            } catch (Exception e) {
                // Once built it waits for an auth server that is not running and gives up, which the marker tells apart.
                e.printStackTrace();
            }
        });
        builder.setDaemon(true);
        builder.start();
        while (true) {
            if (Files.isDirectory(marker)) {
                try (Stream<Path> files = Files.list(marker)) {
                    if (files.anyMatch(file -> file.toString().endsWith(".built") && written(file))) {
                        System.exit(0);
                    }
                }
            }
            if (!builder.isAlive()) {
                System.exit(1);
            }
            Thread.sleep(2000);
        }
    }

    // The marker is created before its contents are written, so an empty one is still being written.
    private static boolean written(Path marker) {
        try {
            return Files.size(marker) > 0;
        } catch (java.io.IOException e) {
            return false;
        }
    }
}
JAVA
xui_classpath=$(tail -n +2 build/cftlib/runtime | tr '\n' ':')
if ! RSE_LIB_LOG_FOLDER=/tmp/xui-build java -Xmx256m -cp "$xui_classpath" /tmp/xui-build/XuiBuild.java; then
  echo "XUI build failed" >&2
  tail -n 100 /tmp/xui-build/*.log >&2 || true
  exit 1
fi
rm -rf /tmp/xui-build

log=/tmp/warm-boot.log
fail() {
  echo "warm boot failed: $1" >&2
  tail -n 150 "$log" >&2
  exit 1
}

descendants() {
  local parent=$1 child
  for child in $(pgrep -P "$parent" || true); do
    echo "$child"
    descendants "$child"
  done
}

alive() {
  local state
  state=$(ps -o stat= -p "$1" 2>/dev/null) || return 1
  [[ -n $state && $state != Z* ]]
}

# The cftlib JVM stops its embedded postgres and XUI from a shutdown hook, which SIGTERM runs. The postmaster is sent
# SIGINT, a fast shutdown, as SIGTERM waits for every client session to end.
stop_boot() {
  local pids waiting pid remaining postmasters=
  pids="$boot $(descendants "$boot")"
  waiting="$pids $(pgrep -u "$(id -u)" -x postgres || true)"
  for pid in $(pgrep -u "$(id -u)" -x postgres || true); do
    [[ $(ps -o comm= -p "$(ps -o ppid= -p "$pid" | tr -d " ")") == postgres ]] || postmasters="$postmasters $pid"
  done
  for pid in $pids; do kill -TERM "$pid" 2>/dev/null || true; done
  for pid in $postmasters; do kill -INT "$pid" 2>/dev/null || true; done
  for _ in $(seq 1 60); do
    remaining=
    for pid in $waiting; do alive "$pid" && remaining="$remaining $pid"; done
    [[ -z $remaining ]] && return 0
    sleep 1
  done
  echo "warm boot processes did not exit within 60s:$remaining" >&2
  for pid in $remaining; do kill -KILL "$pid" 2>/dev/null || true; done
  exit 1
}

RSE_LIB_FEATURES=$boot_features "${gradle[@]}" -Dorg.gradle.jvmargs="-Xmx512m -XX:MaxMetaspaceSize=512m" \
  bootWithCCD >"$log" 2>&1 &
boot=$!
deadline=$((SECONDS + 2400))
until grep -q 'Cftlib application .* is ready \*\*\*\* 0 remaining' "$log" \
  && grep -q 'xui-manage-cases: listening on port' "$log"; do
  kill -0 "$boot" 2>/dev/null || fail "gradle exited before cftlib was ready"
  (( SECONDS < deadline )) || fail "timed out"
  sleep 5
done
stop_boot
wait "$boot" || true

RSE_LIB_FEATURES=$all_features "${gradle[@]}" -Dorg.gradle.jvmargs="-Xmx512m -XX:MaxMetaspaceSize=512m" \
  writeManifesthmc-cft-hearing-service writeManifesthmc-hmi-inbound-adapter writeManifesthmc-hmi-outbound-adapter

rm -rf "$HOME"/.cftlib/xui/*.pid "$HOME"/.cftlib/xui/*.lock "$project" /tmp/warm-boot.log

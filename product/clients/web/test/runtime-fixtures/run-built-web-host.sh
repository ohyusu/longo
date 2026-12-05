#!/usr/bin/env sh
set -eu

# Test-only entry for the browser smoke scripts' LONGO_HOST_LAUNCHER seam.
# The caller must build and verify this exact runtime classpath before launch.
# No source build, dependency resolution, or release fallback happens here.
: "${LONGO_TEST_JAVA:?Set LONGO_TEST_JAVA to the verified Java executable}"
: "${LONGO_TEST_CLASSPATH:?Set LONGO_TEST_CLASSPATH to the freshly built runtime}"
: "${LONGO_TEST_USER_HOME:?Set LONGO_TEST_USER_HOME to an isolated test directory}"
case "$#:${1-}:${2-}" in
    "2:--no-open:--startup-frame=json"|"2:--startup-frame=json:--no-open") ;;
    *) echo "Expected --no-open --startup-frame=json" >&2; exit 2 ;;
esac

exec "$LONGO_TEST_JAVA" \
    -Xms16m -Xmx4g -XX:+UseSerialGC -XX:TieredStopAtLevel=1 \
    -Dfile.encoding=UTF-8 -Djava.awt.headless=true \
    "-Duser.home=$LONGO_TEST_USER_HOME" \
    -Dlongo.appserver.host=io.github.ohyusu.longo.producthost.LongoCodeProductHost \
    -Dlongo.appserver.statusHost=io.github.ohyusu.longo.producthost.LongoCodeProductHost \
    -cp "$LONGO_TEST_CLASSPATH" \
    io.github.ohyusu.longo.web.LongoWebMain \
    "$@"

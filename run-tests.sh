#!/usr/bin/env bash
# Compiles everything and runs the backend tests. No Supabase needed: the tests use
# an in-memory stand-in (TestSupport.FakeDb + FakeAuth), selected by SUPABASE_DB_URL=jdbc:fake:test.
# MessageTest and UserTest still need the real database and are not run here.
#
#   ./run-tests.sh                     all JUnit tests + RideTest
#   ./run-tests.sh ChatServerTest      just one JUnit class
set -euo pipefail
cd "$(dirname "$0")"

JUNIT_VERSION=1.10.2
JUNIT_JAR="lib/junit-platform-console-standalone-$JUNIT_VERSION.jar"
if [ ! -f "$JUNIT_JAR" ]; then
  mkdir -p lib
  echo "Downloading JUnit $JUNIT_VERSION..."
  curl -sSfL -o "$JUNIT_JAR" \
    "https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/$JUNIT_VERSION/junit-platform-console-standalone-$JUNIT_VERSION.jar"
fi

# ApiServlet (and its test) need the servlet API that Tomcat 10.1 provides.
SERVLET_JAR="lib/jakarta.servlet-api-6.0.0.jar"
if [ ! -f "$SERVLET_JAR" ]; then
  mkdir -p lib
  echo "Downloading the servlet API..."
  curl -sSfL -o "$SERVLET_JAR" \
    "https://repo1.maven.org/maven2/jakarta/servlet/jakarta.servlet-api/6.0.0/jakarta.servlet-api-6.0.0.jar"
fi

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
LIBS="src/main/webapp/WEB-INF/lib"
CP="$LIBS/gson-2.11.0.jar:$LIBS/postgresql-42.7.15.jar:$LIBS/error_prone_annotations-2.27.0.jar:$SERVLET_JAR"

javac -encoding UTF-8 -cp "$CP:$JUNIT_JAR" -d "$OUT" src/main/java/*.java src/test/java/*.java

export SUPABASE_DB_URL=jdbc:fake:test
status=0
if [ $# -gt 0 ]; then
  java -jar "$JUNIT_JAR" execute -cp "$OUT:$CP" --select-class "$1" --details=tree || status=$?
else
  java -jar "$JUNIT_JAR" execute -cp "$OUT:$CP" --scan-classpath "$OUT" --details=tree || status=$?
  echo "== RideTest"
  java -cp "$OUT:$CP" RideTest | tail -1 || status=$?
fi
exit $status
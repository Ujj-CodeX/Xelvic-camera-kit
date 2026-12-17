#!/bin/sh
# Local runner: no gradle wrapper and no JDK on PATH in this environment.
set -e
export JAVA_HOME="C:/Program Files/Android/Android Studio/jbr"
GD="C:/Users/Ujju/.gradle/wrapper/dists/gradle-9.3.1-bin/23ovyewtku6u96viwx3xl3oks/gradle-9.3.1/bin"
cd "$(dirname "$0")"
exec "$GD/gradle.bat" "$@"

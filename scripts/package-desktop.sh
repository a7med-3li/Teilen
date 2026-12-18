#!/usr/bin/env bash
set -e

# Detect JAVA_HOME if not already set in environment
if [ -z "$JAVA_HOME" ]; then
    if [ -d "/home/ahmed/.jdks/temurin-25.0.4.1" ]; then
        export JAVA_HOME="/home/ahmed/.jdks/temurin-25.0.4.1"
    elif [ -d "/home/ahmed/.jdks/temurin-17" ]; then
        export JAVA_HOME="/home/ahmed/.jdks/temurin-17"
    fi
fi

if [ -n "$JAVA_HOME" ]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

# Ensure jpackage is available
if ! command -v jpackage &> /dev/null; then
    echo "Error: jpackage command not found in PATH or JAVA_HOME."
    exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="$SCRIPT_DIR/../backend"

echo "==> Building Teilen Backend JAR..."
cd "$BACKEND_DIR"
./mvnw clean package -DskipTests

echo "==> Preparing jpackage input..."
mkdir -p target/jpackage-input
rm -rf target/jpackage-input/*
# Copy the executable Spring Boot JAR (filtering out original unshaded jar if any)
if ls target/backend-*.jar 1> /dev/null 2>&1; then
    cp $(ls target/backend-*.jar | grep -v 'original') target/jpackage-input/teilen-desktop.jar
else
    cp target/*.jar target/jpackage-input/teilen-desktop.jar
fi

mkdir -p target/installers

PACKAGE_TYPE="${1:-}"

echo "==> Running JDK jpackage..."
if [ -n "$PACKAGE_TYPE" ]; then
    jpackage \
      --type "$PACKAGE_TYPE" \
      --input target/jpackage-input \
      --name "Teilen" \
      --main-jar teilen-desktop.jar \
      --java-options "-Dspring.profiles.active=desktop -Xmx256m" \
      --app-version "1.0.0" \
      --vendor "Teilen" \
      --description "Teilen - Zero-Knowledge Offline & Cloud File Sharing" \
      --dest target/installers
else
    # Try native system installer first, fallback to app-image if native packager tool is not installed
    if ! jpackage \
      --input target/jpackage-input \
      --name "Teilen" \
      --main-jar teilen-desktop.jar \
      --java-options "-Dspring.profiles.active=desktop -Xmx256m" \
      --app-version "1.0.0" \
      --vendor "Teilen" \
      --description "Teilen - Zero-Knowledge Offline & Cloud File Sharing" \
      --dest target/installers 2>/dev/null; then
        echo "Default packaging tool not present on host; falling back to standalone app-image bundle..."
        jpackage \
          --type app-image \
          --input target/jpackage-input \
          --name "Teilen" \
          --main-jar teilen-desktop.jar \
          --java-options "-Dspring.profiles.active=desktop -Xmx256m" \
          --app-version "1.0.0" \
          --vendor "Teilen" \
          --description "Teilen - Zero-Knowledge Offline & Cloud File Sharing" \
          --dest target/installers
    fi
fi

echo "==> Packaging complete! Output located at: target/installers"

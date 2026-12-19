# Source this file; do not execute it directly.
# Prefer JDK 17 because AGP 8.7 / Gradle 8.11 do not support newer JDKs reliably.
if [ -x /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home/bin/java ]; then
    export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
elif [ -z "${JAVA_HOME:-}" ]; then
    for candidate in /Library/Java/JavaVirtualMachines/*/Contents/Home; do
        if [ -x "${candidate}/bin/java" ]; then
            export JAVA_HOME="${candidate}"
            break
        fi
    done
fi

if [ -z "${ANDROID_HOME:-}" ]; then
    for candidate in \
        /opt/homebrew/share/android-commandlinetools \
        "${HOME}/Library/Android/sdk" \
        /usr/local/share/android-commandlinetools; do
        if [ -d "${candidate}" ]; then
            export ANDROID_HOME="${candidate}"
            break
        fi
    done
fi

if [ -n "${ANDROID_HOME:-}" ]; then
    export ANDROID_SDK_ROOT="${ANDROID_HOME}"
    export PATH="${ANDROID_HOME}/platform-tools:${PATH}"
fi

if [ -n "${JAVA_HOME:-}" ]; then
    export PATH="${JAVA_HOME}/bin:${PATH}"
fi

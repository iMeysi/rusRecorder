@echo off
setlocal

if "%ANDROID_NDK_HOME%"=="" (
    echo ERROR: Please set ANDROID_NDK_HOME=C:\Users\YOUR_USER\AppData\Local\Android\Sdk\ndk\27.3.13750724
    exit /b 1
)

echo ==^> [1/2] Building ultra-light Rust engine (arm64-v8a, API 28+)...
pushd rust-core
cargo ndk -t arm64-v8a --platform 28 -o ..\android-app\app\src\main\jniLibs build --release
if errorlevel 1 exit /b 1
popd

echo ==^> [2/2] Building minimal Android Release APK...
pushd android-app
gradle assembleRelease
if errorlevel 1 exit /b 1
popd

echo ==^> Done! APK ready at:
echo     android-app\app\build\outputs\apk\release\app-release.apk

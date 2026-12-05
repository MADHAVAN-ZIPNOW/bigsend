<#
  Builds libbigsend_jxl.so (libjxl + JNI wrapper) with the Android NDK and copies it into
  app\src\main\jniLibs\<abi>\.   Usage:   .\native\build-jxl.ps1 -Abis arm64-v8a,x86_64

  One-time setup (needs internet; ~300 MB):
    git config --global core.longpaths true
    git clone --depth 1 --branch v0.11.1 --recurse-submodules --shallow-submodules https://github.com/libjxl/libjxl.git D:\bigsend-native\libjxl
  Keep libjxl and the build folders in a path WITHOUT SPACES.
#>
param(
  [string[]]$Abis = @("arm64-v8a", "x86_64"),
  [string]$LibJxl = "D:\bigsend-native\libjxl",
  [string]$Sdk = "D:\androidstudios\Sdk",
  [string]$Ndk = "D:\androidstudios\Sdk\ndk\28.2.13676358",   # r28+: 16 KB page alignment by default
  [string]$Work = "D:\bigsend-native\build"
)
$ErrorActionPreference = "Stop"
$cmake = "$Sdk\cmake\3.22.1\bin\cmake.exe"
$ninja = "$Sdk\cmake\3.22.1\bin\ninja.exe"
$src = Join-Path $PSScriptRoot "jxl-jni"
$jni = Join-Path (Split-Path $PSScriptRoot) "app\src\main\jniLibs"

foreach ($abi in $Abis) {
  $b = Join-Path $Work $abi
  New-Item -ItemType Directory -Force $b | Out-Null
  & $cmake -S $src -B $b -G Ninja "-DCMAKE_MAKE_PROGRAM=$ninja" `
    "-DCMAKE_TOOLCHAIN_FILE=$Ndk\build\cmake\android.toolchain.cmake" `
    "-DANDROID_ABI=$abi" "-DANDROID_PLATFORM=android-26" "-DANDROID_STL=c++_static" `
    "-DCMAKE_BUILD_TYPE=Release" "-DLIBJXL_DIR=$LibJxl" "-DCMAKE_CXX_FLAGS=-O2"
  if ($LASTEXITCODE -ne 0) { throw "cmake configure failed for $abi" }
  & $cmake --build $b --target bigsend_jxl
  if ($LASTEXITCODE -ne 0) { throw "build failed for $abi" }
  $out = Join-Path $jni $abi
  New-Item -ItemType Directory -Force $out | Out-Null
  Copy-Item (Join-Path $b "libbigsend_jxl.so") $out -Force
  & "$Ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe" --strip-unneeded (Join-Path $out "libbigsend_jxl.so")
  "{0}: {1:N0} bytes" -f $abi, (Get-Item (Join-Path $out "libbigsend_jxl.so")).Length
}

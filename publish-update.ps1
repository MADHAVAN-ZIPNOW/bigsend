<#
  Builds a new BigSend APK and writes the two files the in-app update needs:
    dist\BigSend-<code>.apk   and   dist\version.json
  Upload BOTH to the place your updateUrl points at (see README-updates.txt), keeping the file names.

  Usage:  .\publish-update.ps1 -BaseUrl "https://example.com/bigsend" -Notes "What changed"
#>
param(
  [Parameter(Mandatory)] [string]$BaseUrl,
  [string]$Notes = ""
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
$env:JAVA_HOME = "D:\jdk17"

# 1. bump the version (Android only accepts a HIGHER versionCode)
$props = Get-Content gradle.properties
$code = [int](($props | Select-String '^appVersionCode=(\d+)').Matches[0].Groups[1].Value) + 1
$name = "0.$code.0"
$props = $props -replace '^appVersionCode=.*', "appVersionCode=$code" -replace '^appVersionName=.*', "appVersionName=$name"
Set-Content gradle.properties $props

# 2. build (debug key: updates only install over apps signed with the SAME key, i.e. built on this PC)
& .\gradlew.bat assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) { throw "build failed" }

# 3. package
New-Item -ItemType Directory -Force dist | Out-Null
$apk = "dist\BigSend-$code.apk"
Copy-Item app\build\outputs\apk\debug\app-debug.apk $apk -Force
$sha = (Get-FileHash $apk -Algorithm SHA256).Hash.ToLower()
$json = [ordered]@{
  versionCode = $code; versionName = $name
  apkUrl = "$($BaseUrl.TrimEnd('/'))/BigSend-$code.apk"
  sha256 = $sha; notes = $Notes
} | ConvertTo-Json
Set-Content dist\version.json $json -Encoding utf8
Write-Host "`nDone: version $name (code $code)`n  $apk`n  dist\version.json`nUpload both files to $BaseUrl"

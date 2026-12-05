<#
  Loopback speed benchmark (no phones needed): sends 24 MB through a TCP proxy that adds latency and a bandwidth cap,
  once with 1 chunk in flight and once with the adaptive pipeline, for three link shapes. Results -> app\build\loopback-results.txt
  Usage:  .\benchmark\run-loopback.ps1
#>
$ErrorActionPreference = "Stop"
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = "D:\jdk17" }
Set-Location (Split-Path $PSScriptRoot)
.\gradlew.bat --console=plain :app:testDebugUnitTest --tests "com.bigsend.app.net.PipelineTest.measureShapedLinkBaselineVersusAdaptive" --rerun-tasks | Out-Null
Get-Content app\build\loopback-results.txt

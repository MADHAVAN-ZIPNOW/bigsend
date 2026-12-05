<#
  Copies the phone's benchmark report (written by the in-app Speed test / Compression check) to this PC.
  Needs USB debugging and a DEBUG build of the app (run-as only works for debuggable apps). Nothing is uploaded anywhere.
  Usage:  .\benchmark\pull-report.ps1 [-Out .\benchmark\phone-report.txt]
#>
param([string]$Out = "$PSScriptRoot\phone-report.txt", [string]$Adb = "D:\androidstudios\Sdk\platform-tools\adb.exe")
& $Adb exec-out run-as com.bigsend.app cat files/benchmarks/bigsend-benchmark.txt | Out-File -Encoding utf8 $Out
"Saved $Out"; Get-Content $Out -Tail 40

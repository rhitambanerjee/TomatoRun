# Windows PowerShell: .\scripts\test.ps1   (runs all integration tests; ~1 minute)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
if (Test-Path out-test) { Remove-Item out-test -Recurse -Force }
New-Item -ItemType Directory out-test | Out-Null
$files = Get-ChildItem -Recurse src/main, src/test -Filter *.java | ForEach-Object { $_.FullName }
javac -d out-test $files
if ($LASTEXITCODE -ne 0) { exit 1 }
java -cp out-test com.tomato.TestMain

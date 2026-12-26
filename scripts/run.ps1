# Windows PowerShell: .\scripts\run.ps1   (settings come from environment variables or a .env file in the project folder)
$ErrorActionPreference = "Stop"
Set-Location (Join-Path $PSScriptRoot "..")
if (Test-Path out) { Remove-Item out -Recurse -Force }
New-Item -ItemType Directory out | Out-Null
$files = Get-ChildItem -Recurse src/main -Filter *.java | ForEach-Object { $_.FullName }
javac -d out $files
if ($LASTEXITCODE -ne 0) { exit 1 }
java -cp out com.tomato.Main

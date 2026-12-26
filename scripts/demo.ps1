# Windows PowerShell: .\scripts\demo.ps1 [--base http://localhost:8080]   (server must be running; run .\scripts\run.ps1 first)
Set-Location (Join-Path $PSScriptRoot "..")
java -cp out com.tomato.sim.Demo @args

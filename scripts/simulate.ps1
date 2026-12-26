# Windows PowerShell: .\scripts\simulate.ps1 --base http://localhost:8080 --orders 200 --riders 100 --duration 60
Set-Location (Join-Path $PSScriptRoot "..")
java -cp out com.tomato.sim.Simulator @args

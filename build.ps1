$ErrorActionPreference = "Stop"

Write-Host "Compiling TunnelFlow Java 21 engine..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path backend\out | Out-Null
$files = Get-ChildItem -Recurse -Filter *.java backend\src | ForEach-Object { $_.FullName }
javac --release 21 -d backend\out $files

Write-Host "Build complete!" -ForegroundColor Green

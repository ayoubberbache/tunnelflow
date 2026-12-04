$ErrorActionPreference = "Stop"

Write-Host "Compiling Java 21 backend..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path backend\out | Out-Null
$files = Get-ChildItem -Recurse -Filter *.java backend\src | ForEach-Object { $_.FullName }
javac --release 21 -d backend\out $files

Write-Host "Building React Inspector UI..." -ForegroundColor Cyan
Push-Location frontend
npm.cmd install
npm.cmd run build
Pop-Location

Write-Host "Build complete!" -ForegroundColor Green

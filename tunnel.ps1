param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$CliArgs
)
$ErrorActionPreference = "Stop"
if (-not (Test-Path "$PSScriptRoot\backend\out\dev\tunnel\agent\TunnelAgent.class")) {
    & "$PSScriptRoot\build.ps1"
}
java -cp "$PSScriptRoot\backend\out" dev.tunnel.agent.TunnelAgent @CliArgs

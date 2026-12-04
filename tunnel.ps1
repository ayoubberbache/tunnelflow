param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$CliArgs
)
$ErrorActionPreference = "Stop"
java -cp "$PSScriptRoot\backend\out" dev.tunnel.agent.TunnelAgent @CliArgs
